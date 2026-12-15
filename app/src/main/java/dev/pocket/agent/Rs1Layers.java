package dev.pocket.agent;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Streaming primitives for the pinned Spring graph. The pack has already passed its exact hash
 * check before any shape or coefficient is read. All activation and history buffers belong to
 * one listener. Results are borrowed until the next call; null means no output tick yet.
 */
final class Rs1Layers {
    private Rs1Layers() {}

    interface Op {
        float[] apply(float[] vector);
    }

    static float[] run(Op[] path, float[] input) {
        for (Op op : path) {
            input = op.apply(input);
            if (input == null) break;
        }
        return input;
    }

    static float logistic(float x) {
        return (float) (1.0 / (1.0 + Math.exp(-x)));
    }

    private static float[] read(ByteBuffer pack, int length) {
        float[] values = new float[length];
        pack.asFloatBuffer().get(values);
        pack.position(pack.position() + Float.BYTES * length);
        return values;
    }

    // Decode finite binary16 coefficients once, not on the audio thread's hot path.
    private static float[] weights(ByteBuffer pack, int length) {
        float[] values = new float[length];
        for (int i = 0; i < length; i++) {
            short bits = pack.getShort();
            int exponent = (bits & 0x7c00) >>> 10;
            int mantissa = bits & 1023;
            float value = Math.scalb((float) (exponent == 0 ? mantissa : mantissa + 1024),
                Math.max(exponent, 1) - 25);
            values[i] = bits < 0 ? -value : value;
        }
        return values;
    }

    private static final class Timeline {
        private final float[][] slots;
        private final int stride;
        private int index;
        private long entries;
        private int identical;

        Timeline(int count, int length, int stride) {
            slots = new float[count][length];
            this.stride = stride;
        }

        boolean ready(float[] vector) {
            // During zero-padding (and digitally muted input), long spans can be identical.
            // Reuse the previous result only when both entire receptive fields are equal.
            int previous = index == 0 ? slots.length - 1 : index - 1;
            identical = entries > 0 && Arrays.equals(vector, slots[previous])
                ? Math.min(identical + 1, slots.length + stride) : 1;
            System.arraycopy(vector, 0, slots[index], 0, vector.length);
            index = (index + 1) % slots.length;
            long age = ++entries - slots.length;
            return age >= 0 && age % stride == 0;
        }

        boolean unchanged() { return identical >= slots.length + stride; }

        float[] fromOldest(int offset) {
            return slots[(index + offset) % slots.length];
        }
    }

    enum Activation { LINEAR, RELU, SILU, NORM_SILU }

    /** Temporal filter. Byte kernels use per-output scales, dense kernels use half floats. */
    static final class Temporal implements Op {
        private final Timeline frames;
        private final Activation activation;
        private final boolean skip;
        private final int taps, spacing;
        private final float[] coefficients, output, offset, gain;

        static Temporal quantized(ByteBuffer pack) {
            int inputs = pack.getInt(), outputs = pack.getInt();
            int taps = pack.getInt(), stride = pack.getInt(), spacing = pack.getInt();
            boolean skip = pack.getInt() != 0;
            return new Temporal(pack, inputs, outputs, taps, stride, spacing, skip, Activation.RELU);
        }

        Temporal(ByteBuffer pack, int inputs, int outputs, int taps, int stride,
                 int spacing, boolean skip, Activation activation) {
            this.activation = activation;
            this.skip = skip;
            this.taps = taps;
            this.spacing = spacing;
            frames = new Timeline(1 + (taps - 1) * spacing, inputs, stride);
            output = new float[outputs];
            int count = inputs * taps * outputs;
            if (activation == Activation.RELU) {
                float[] scale = read(pack, outputs);
                offset = read(pack, outputs);
                gain = null;
                coefficients = new float[count];
                for (int i = 0; i < count; i++) coefficients[i] = pack.get() * scale[i / (inputs * taps)];
            } else {
                coefficients = weights(pack, count);
                gain = activation == Activation.NORM_SILU ? read(pack, outputs) : null;
                offset = read(pack, outputs);
            }
        }

        @Override public float[] apply(float[] vector) {
            if (!frames.ready(vector)) return null;
            if (frames.unchanged()) return output;
            int weight = 0;
            for (int i = 0; i < output.length; i++) {
                float dot = gain == null ? offset[i] : 0f;
                for (int tap = 0; tap < taps; tap++) {
                    float[] frame = frames.fromOldest(tap * spacing);
                    for (int j = 0; j < frame.length; j++) dot += frame[j] * coefficients[weight++];
                }
                output[i] = dot;
            }
            if (gain != null) normalize(output, output, gain, offset);
            if (skip) for (int i = 0; i < output.length; i++) output[i] += vector[i];
            if (activation == Activation.RELU && output.length > 1) {
                for (int i = 0; i < output.length; i++) output[i] = Math.max(0f, output[i]);
            } else if (activation == Activation.SILU || activation == Activation.NORM_SILU) {
                for (int i = 0; i < output.length; i++) output[i] *= logistic(output[i]);
            }
            return output;
        }
    }

    static void normalize(float[] source, float[] dest, float[] scale, float[] offset) {
        double center = 0, squares = 0;
        for (float x : source) center += x;
        center /= source.length;
        for (float x : source) squares += (x - center) * (x - center);
        double inverse = 1 / Math.sqrt(1e-5 + squares / source.length);
        for (int i = 0; i < source.length; i++) {
            double z = (source[i] - center) * inverse;
            dest[i] = scale == null ? (float) z : (float) (z * scale[i] + offset[i]);
        }
    }

    enum Stage { FIRST, HIDDEN, LAST, HEAD }

    /** Causal time, centered frequency, channels last. No im2col scratch or future frames. */
    static final class Spectral implements Op {
        private final Stage stage;
        private final int inputChannels, outputChannels, bins, height, width, stride;
        private final Timeline frames;
        private final float[] coefficients, output, scale, bias;

        Spectral(ByteBuffer pack, int in, int out, int bins, int time, int frequency,
                 int timeStride, int frequencyStride, Stage stage) {
            this.stage = stage;
            this.bins = bins;
            inputChannels = in;
            outputChannels = out;
            height = time;
            width = frequency;
            stride = frequencyStride;
            frames = new Timeline(height, bins * in, timeStride);
            output = new float[((bins + stride - 1) / stride) * out];
            coefficients = weights(pack, in * out * time * frequency);
            int count = stage == Stage.LAST ? 0 : stage == Stage.HEAD ? output.length : out;
            scale = read(pack, count);
            bias = read(pack, count);
            if (stage == Stage.HIDDEN) {
                for (int i = 0; i < coefficients.length; i++) coefficients[i] *= scale[i % out];
            }
        }

        @Override public float[] apply(float[] input) {
            if (!frames.ready(input)) return null;
            if (frames.unchanged()) return output;
            Arrays.fill(output, 0);
            for (int t = 0; t < height; t++) {
                float[] frame = frames.fromOldest(t);
                for (int k = 0; k < width; k++) {
                    int base = (t * width + k) * inputChannels * outputChannels;
                    int bin = k - width / 2;
                    for (int pos = 0; pos < output.length; pos += outputChannels, bin += stride) {
                        if (bin < 0 || bin >= bins) continue;
                        int w = base;
                        for (int channel = 0; channel < inputChannels; channel++) {
                            float sample = frame[bin * inputChannels + channel];
                            for (int c = 0; c < outputChannels; c++) {
                                output[pos + c] += sample * coefficients[w++];
                            }
                        }
                    }
                }
            }
            if (stage == Stage.HEAD) {
                normalize(output, output, null, null);
                for (int i = 0; i < output.length; i++) {
                    float z = output[i] * scale[i] + bias[i];
                    output[i] = z * logistic(z);
                }
            } else if (stage != Stage.LAST) {
                for (int i = 0; i < output.length; i++) {
                    int c = i % outputChannels;
                    float x = output[i];
                    if (stage == Stage.FIRST) x = Math.max(x, 0f) * scale[c];
                    x += bias[c];
                    output[i] = x < 0 ? Math.max(-0.4f, 0.2f * x) : x;
                }
            }
            return output;
        }
    }

    static final class MaxPool implements Op {
        private final int channels;
        private final boolean poolTime;
        private final float[] pooled;
        private boolean pair;

        MaxPool(int channels, int bins, boolean poolTime) {
            this.channels = channels;
            this.poolTime = poolTime;
            pooled = new float[channels * (bins / 2)];
        }

        @Override public float[] apply(float[] input) {
            for (int i = 0; i < pooled.length; i++) {
                int at = (i / channels) * 2 * channels + i % channels;
                float peak = Math.max(input[at], input[at + channels]);
                pooled[i] = pair ? Math.max(pooled[i], peak) : peak;
            }
            pair = poolTime && !pair;
            return pair ? null : pooled;
        }
    }
}
