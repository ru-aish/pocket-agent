package dev.pocket.agent;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** A shared 512-point FFT workspace, two different spectra and two frame clocks. */
final class Rs1Frontend {
    static final int FRAME = 400;
    static final int HOP = 160;
    private static final int FFT = 512, BINS = FFT / 2 + 1;
    private static final int MEMORY = 15;
    private final double[] real = new double[FFT], imaginary = new double[FFT];
    private final double[] cosine = new double[FFT / 2], sine = new double[FFT / 2];
    private final int[] reversed = new int[FFT];
    private final double[] hann = new double[FRAME], window = new double[FRAME];
    private final float[][] powerFilters = new float[40][BINS], magnitudeFilters = new float[32][BINS];
    private final float[][] history = new float[MEMORY][40];
    private final double[] sum = new double[40];
    private int position, available;
    final float[] embeddingInput = new float[32], acousticInput = new float[80];

    Rs1Frontend(ByteBuffer pack) {
        for (float[] filter : powerFilters) {
            for (int i = 0; i < BINS; i++) filter[i] = pack.getFloat();
        }
        for (int i = 0; i < FRAME; i++) hann[i] = (1 - Math.cos(2 * Math.PI * i / (FRAME - 1))) / 65536;
        for (int i = 0; i < FFT; i++) reversed[i] = Integer.reverse(i) >>> 23;
        for (int i = 0; i < FFT / 2; i++) {
            double angle = -2 * Math.PI * i / FFT;
            cosine[i] = Math.cos(angle);
            sine[i] = Math.sin(angle);
        }
    }

    void readEmbeddingFilters(ByteBuffer pack) {
        for (int i = 0; i < FRAME; i++) window[i] = pack.getFloat() / 32768.0;
        for (float[] filter : magnitudeFilters) {
            for (int i = 0; i < BINS; i++) filter[i] = pack.getFloat();
        }
        Arrays.fill(embeddingInput, (float) Math.log(0.001));
    }

    boolean extract(short[] pcm) {
        boolean zero = true;
        for (short sample : pcm) if (sample != 0) { zero = false; break; }
        if (zero) {
            // Exact zero only: keep every frame, history update and vote on its native clock.
            Arrays.fill(embeddingInput, (float) Math.log(0.001));
        } else {
            transform(pcm, false);
            for (int i = 0; i < embeddingInput.length; i++) {
                embeddingInput[i] = (float) Math.log(energy(magnitudeFilters[i]) + 0.001);
            }
            transform(pcm, true);
        }
        float[] frame = history[position];
        double total = 0;
        for (int i = 0; i < frame.length; i++) {
            double power = zero ? 0 : energy(powerFilters[i]);
            total += power;
            float value = (float) Math.log(power + 1e-9);
            sum[i] += value - frame[i];
            frame[i] = value;
        }
        position = (position + 1) % MEMORY;
        if (available < MEMORY && ++available < MEMORY) return false;

        double level = Math.log(total / frame.length + 1e-9);
        for (int i = 0; i < frame.length; i++) {
            acousticInput[i] = clamp((frame[i] - level + 2) * 0.30);
            acousticInput[i + frame.length] = clamp((frame[i] - sum[i] / MEMORY) * 0.33);
        }
        return true;
    }

    private static float clamp(double value) {
        return (float) Math.max(-5, Math.min(5, value));
    }

    private double energy(float[] filter) {
        double result = 0;
        for (int i = 0; i < BINS; i++) result += real[i] * filter[i];
        return result;
    }

    private void transform(short[] pcm, boolean power) {
        Arrays.fill(real, 0);
        Arrays.fill(imaginary, 0);
        if (power) {
            // Match the pinned frontend: 399 pre-emphasized samples, then zero padding.
            // This branch uses power only; a circular shift would only rotate the phase.
            for (int i = 1; i < FRAME; i++) real[reversed[i - 1]] = (pcm[i] - 0.97 * pcm[i - 1]) * hann[i];
        } else {
            for (int i = 0; i < FRAME; i++) real[reversed[i]] = pcm[i] * window[i];
        }
        for (int distance = 1; distance < FFT; distance *= 2) {
            int phaseStep = FFT / (distance * 2);
            for (int block = 0; block < FFT; block += distance * 2) {
                for (int offset = 0; offset < distance; offset++) {
                    int left = block + offset, right = left + distance, phase = offset * phaseStep;
                    double x = real[right] * cosine[phase] - imaginary[right] * sine[phase];
                    double y = real[right] * sine[phase] + imaginary[right] * cosine[phase];
                    real[right] = real[left] - x;
                    imaginary[right] = imaginary[left] - y;
                    real[left] += x;
                    imaginary[left] += y;
                }
            }
        }
        for (int i = 0; i < BINS; i++) {
            double squared = real[i] * real[i] + imaginary[i] * imaginary[i];
            real[i] = power ? squared : Math.sqrt(squared);
        }
    }
}
