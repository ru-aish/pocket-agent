package dev.pocket.agent;

import static dev.pocket.agent.Rs1Layers.*;
import static dev.pocket.agent.Rs1Layers.Activation.*;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/**
 * Frozen Spring Phase 115 / JCH1 streaming inference engine. Single-use, single-thread streaming detector.
 * No Android, filesystem, network or recorder dependencies; the only output is a local event.
 */
final class SpringDetector implements WakeDetector {
    static final int PACK_SIZE = 1_847_204;
    private static final String SHA256 = "845f48f7fb2fc642a69c272123485da8cf5034c111bd5d1dbed643ab04cfef58";
    private final Rs1Frontend frontend;
    private final Rs1Gate gate = new Rs1Gate();
    private final Op[] flow, relay, router, verifier, clippedVerifier, encoder, image, context, bridge, head;
    private final float shift;
    private final float[] embedding = new float[96], combined = new float[96];
    private final float[] stereo = new float[80], channelsFirst = new float[160];
    private final float[][] levels = new float[76][18];
    private final float[] summary = new float[72];
    // Saturation flags only, never a replay buffer.
    private final byte[] clipped = new byte[12_800];
    private final short[] frame = new short[Rs1Frontend.FRAME];
    private int clippedCount, clippedNext, levelNext, filled;
    private long samples, acousticFrames, embeddingFrames, fusionFrames;
    private boolean closed;

    static ByteBuffer verified(InputStream input) throws IOException {
        byte[] bytes = new byte[PACK_SIZE];
        new DataInputStream(input).readFully(bytes);
        if (input.read() != -1) throw new IOException("Oversize Spring pack");
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            for (int i = 0; i < digest.length; i++) {
                int expected = Integer.parseInt(SHA256.substring(i * 2, i * 2 + 2), 16);
                if ((digest[i] & 255) != expected) throw new IOException("Wrong Spring pack");
            }
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IOException(unavailable);
        }
        // The pin covers the complete pack, including its 32-byte internal checksum.
        return ByteBuffer.wrap(bytes, 0, PACK_SIZE - 32).order(ByteOrder.LITTLE_ENDIAN);
    }

    SpringDetector(InputStream input) throws IOException {
        ByteBuffer pack = verified(input);
        if (pack.getInt() != 0x3148434a || pack.getInt() != 1 || pack.getInt() != 2
                || pack.getFloat() != Rs1Gate.CUTOFF) throw new IOException("Unsupported Spring policy");
        shift = pack.getFloat();
        frontend = new Rs1Frontend(pack);
        flow = quantizedPath(pack);
        relay = quantizedPath(pack);
        router = new Op[] {
            new Temporal(pack, 72, 48, 1, 1, 1, false, SILU),
            new Temporal(pack, 48, 48, 3, 1, 1, false, SILU),
            new Temporal(pack, 48, 32, 3, 1, 3, false, SILU),
            new Temporal(pack, 32, 3, 1, 1, 1, false, LINEAR)
        };
        verifier = verificationPath(pack);
        clippedVerifier = verificationPath(pack);
        if (pack.getInt() != 0x454d4948) throw new IOException("Missing Spring head");
        frontend.readEmbeddingFilters(pack);
        encoder = speechEncoder(pack);
        image = new Op[] {
            new Spectral(pack, 2, 12, 40, 5, 5, 2, 2, Stage.HEAD),
            new Spectral(pack, 12, 24, 20, 3, 3, 2, 2, Stage.HEAD),
            new Spectral(pack, 24, 32, 10, 1, 3, 1, 2, Stage.HEAD)
        };
        context = new Op[] {
            new Temporal(pack, 160, 96, 1, 1, 1, false, NORM_SILU),
            residual(pack, 96, 1), residual(pack, 96, 2), residual(pack, 96, 4)
        };
        Op late = residual(pack, 96, 8);
        bridge = new Op[] {
            new Temporal(pack, 96, 80, 1, 1, 1, false, SILU),
            new Temporal(pack, 80, 96, 1, 1, 1, false, LINEAR)
        };
        head = new Op[] {late, new Temporal(pack, 96, 4, 1, 1, 1, false, LINEAR)};
        if (pack.hasRemaining()) throw new IOException("Unexpected Spring graph size");

        // Align the 80 ms speech embedding to the 40 ms classifier before opening the mic.
        for (int i = 0; i < 77; i++) encode();
        short[] silence = new short[BLOCK_SAMPLES];
        for (int i = 0; i < 40; i++) accept(silence, BLOCK_SAMPLES);
        samples = 0;
    }

    private static Op[] quantizedPath(ByteBuffer pack) {
        Op[] path = new Op[8];
        for (int i = 0; i < path.length; i++) path[i] = Temporal.quantized(pack);
        return path;
    }

    private static Op residual(ByteBuffer pack, int channels, int dilation) {
        return new Temporal(pack, channels, channels, 3, 1, dilation, true, NORM_SILU);
    }

    private static Op[] verificationPath(ByteBuffer pack) {
        return new Op[] {
            new Temporal(pack, 80, 64, 5, 2, 1, false, NORM_SILU),
            new Temporal(pack, 64, 80, 3, 2, 1, false, NORM_SILU),
            residual(pack, 80, 1), residual(pack, 80, 2),
            residual(pack, 80, 4), residual(pack, 80, 8),
            new Temporal(pack, 80, 4, 1, 1, 1, false, LINEAR)
        };
    }

    private static Op[] speechEncoder(ByteBuffer pack) {
        Op[] path = new Op[25];
        int next = 0, channels = 1, bins = 32;
        for (int i = 0; i < 20; i++) {
            int out = Math.min(96, 24 * (1 + (i + 1) / 4));
            int time = i % 2 == 0 || i == 19 ? 3 : 1;
            int frequency = i == 0 || (i % 2 == 1 && i != 19) ? 3 : 1;
            Stage stage = i == 0 ? Stage.FIRST : i == 19 ? Stage.LAST : Stage.HIDDEN;
            path[next++] = new Spectral(pack, channels, out, bins, time, frequency, 1, 1, stage);
            channels = out;
            if (i % 4 == 2) {
                path[next++] = new MaxPool(out, bins, i % 8 == 2);
                bins /= 2;
            }
        }
        return path;
    }

    /** Accept any partial mono PCM16 read. The caller owns and clears the input array. */
    @Override public boolean accept(short[] pcm, int count) {
        if (closed) throw new IllegalStateException("Detector closed");
        if (count < 0 || count > pcm.length) throw new IllegalArgumentException("Invalid PCM length");
        boolean fired = false;
        for (int i = 0; i < count; i++) {
            short x = pcm[i];
            frame[filled++] = x;
            samples++;
            byte rail = (byte) (x == Short.MIN_VALUE || x == Short.MAX_VALUE ? 1 : 0);
            clippedCount += rail - clipped[clippedNext];
            clipped[clippedNext] = rail;
            if (++clippedNext == clipped.length) clippedNext = 0;
            if (filled == frame.length) {
                fired |= tick();
                filled -= Rs1Frontend.HOP;
                System.arraycopy(frame, Rs1Frontend.HOP, frame, 0, filled);
            }
        }
        return fired;
    }

    private void encode() {
        float[] next = run(encoder, frontend.embeddingInput);
        if (next != null) {
            normalize(next, embedding, null, null);
            embeddingFrames++;
        }
    }

    private boolean tick() {
        boolean ready = frontend.extract(frame);
        encode();
        if (!ready) return false;
        long index = acousticFrames++;
        float[] features = frontend.acousticInput;
        collectLevels(features);
        float[] mixture = index >= 112 && index % 4 == 0 ? route() : null;
        float[] detail = index >= 16 ? fuse(features) : null;
        float[] base = run(flow, features), noisy = run(relay, features);
        float[] verify = index >= 16 ? run(verifier, features) : null;
        float[] overload = index >= 16 ? run(clippedVerifier, features) : null;
        if (base == null) return false;
        if (mixture == null || detail == null || noisy == null || verify == null || overload == null)
            throw new IllegalStateException("Spring stream alignment lost");

        float prior = base[0] + (noisy[0] - 0.7f - base[0]) * (0.035f + 0.93f * logistic(mixture[0]));
        float score = prior + 3.8f * (float) Math.tanh(verify[0] / 3.8f);
        if (clippedCount > 16) {
            float ratio = Math.min(1f, (clippedCount - 16) / 112f);
            float alternate = 3.1f * (float) Math.tanh(prior / 6f)
                + 7.5f * (float) Math.tanh(overload[0] / 5.5f);
            score += ratio * ratio * (3 - 2 * ratio) * (alternate + shift - score);
        }
        float headScore = 0.75f * detail[0] + 0.17f * (detail[1] - detail[2]) + 0.11f * detail[3];
        float probability = logistic(0.62f * Math.max(-7f, Math.min(8f, score)) + 0.55f * headScore);
        return gate.accept(samples, probability);
    }

    private float[] fuse(float[] features) {
        for (int i = 0; i < 40; i++) {
            stereo[2 * i] = features[i];
            stereo[2 * i + 1] = features[i + 40];
        }
        float[] grid = run(image, stereo);
        if (grid == null) return null;
        for (int i = 0; i < grid.length; i++) channelsFirst[(i % 32) * 5 + i / 32] = grid[i];
        float[] local = run(context, channelsFirst);
        if (local == null) return null;
        if (embeddingFrames != 13 + fusionFrames / 2) throw new IllegalStateException("Spring clock mismatch");
        fusionFrames++;
        float[] semantic = run(bridge, embedding);
        for (int i = 0; i < local.length; i++) combined[i] = local[i] + semantic[i];
        return run(head, combined);
    }

    private void collectLevels(float[] features) {
        float[] row = levels[levelNext];
        levelNext = (levelNext + 1) % levels.length;
        for (int i = 0; i < 16; i++) {
            float band = 0;
            for (int k = 0; k < 5; k++) band += features[i * 5 + k];
            row[i] = band * 0.2f;
        }
        double energy = 0;
        for (short sample : frame) energy += (double) sample * sample;
        double logPower = Math.log(Math.max(1e-10, energy / (frame.length * 32768.0 * 32768.0)));
        row[16] = (float) Math.min(2, Math.max(-2, logPower * 0.18 + 2.2));
        row[17] = row[16] * row[16];
    }

    private float[] route() {
        for (int band = 0; band < 18; band++) {
            float total = 0;
            for (int age = 1; age <= levels.length; age++) {
                total += levels[(levelNext + levels.length - age) % levels.length][band];
                if (age == 4) summary[band] = total / 4;
                if (age == 24) summary[band + 18] = total / 24;
            }
            summary[band + 36] = summary[band + 18] - total / levels.length;
            summary[band + 54] = summary[band] - summary[band + 18];
        }
        return run(router, summary);
    }

    @Override public void close() {
        closed = true;
        Arrays.fill(frame, (short) 0);
        Arrays.fill(clipped, (byte) 0);
    }
}
