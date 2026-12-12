package dev.pocket.agent;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Both routes use the existing detector, personalized score and the same 800 ms PCM pre-roll.
 * The foreground route owns its own microphone session; it never enters the subscription service. */
final class JarvisTrigger {
    private final JarvisDetector detector;
    private final JarvisProfile.Profile profile;
    private final short[][] history = new short[10][JarvisDetector.FRAME_SAMPLES];
    private int position;

    JarvisTrigger(JarvisDetector detector, JarvisProfile.Profile profile) {
        this.detector = detector;
        this.profile = profile;
    }

    byte[] accept(short[] frame, float threshold) throws Exception {
        System.arraycopy(frame, 0, history[position], 0, frame.length);
        position = (position + 1) % history.length;
        float base = detector.process(frame);
        float score = profile == null ? base : profile.adjust(detector.featureSnapshot(), base);
        if (!(score >= threshold)) return null;
        ByteBuffer result = ByteBuffer.allocate(history.length * frame.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int block = 0; block < history.length; block++) {
            for (short sample : history[(position + block) % history.length]) result.putShort(sample);
        }
        return result.array();
    }
}
