package dev.pocket.agent;

/** An isolated local detector session; reads are arbitrary chunks of mono PCM16. */
interface WakeDetector extends AutoCloseable {
    int SAMPLE_RATE = 16_000;
    int BLOCK_SAMPLES = 640;

    boolean accept(short[] pcm, int count) throws Exception;
    @Override void close() throws Exception;
}
