package dev.pocket.agent;

import android.content.Context;
import android.os.Debug;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public final class JarvisDetectorDeviceTest {
    @Test public void truncatedUnpinnedAndOversizePacksAreRejectedBeforeParsing() throws Exception {
        for (int bytes : new int[]{0, JarvisDetector.PACK_SIZE - 1, JarvisDetector.PACK_SIZE,
                JarvisDetector.PACK_SIZE + 1}) {
            try (JarvisDetector ignored = new JarvisDetector(new ByteArrayInputStream(new byte[bytes]))) {
                fail("Accepted invalid pack of size " + bytes);
            } catch (IOException expected) { }
        }
    }

    @Test public void detectionRequiresAdjacentVotesCooldownAndThreeLowScores() {
        Rs1Gate gate = new Rs1Gate();
        float high = Rs1Gate.CUTOFF;
        assertFalse(gate.accept(80, high));
        assertFalse(gate.accept(720, 0.8f));
        assertFalse(gate.accept(1360, high));
        assertTrue(gate.accept(2000, high));
        for (int i = 1; i <= 40; i++) assertFalse(gate.accept(2000 + i * 640, high));
        assertFalse(gate.accept(28240, 0f));
        assertFalse(gate.accept(28880, 0f));
        assertFalse(gate.accept(29520, high));
        assertFalse(gate.accept(30160, high));
        for (int i = 1; i <= 3; i++) assertFalse(gate.accept(30160 + i * 640, 0f));
        assertFalse(gate.accept(32720, high));
        assertTrue(gate.accept(33360, high));
        for (int i = 1; i <= 3; i++) assertFalse(gate.accept(33360 + i * 640, 0f));
        for (int i = 4; i <= 37; i++) assertFalse(gate.accept(33360 + i * 640, high));
        assertTrue(gate.accept(33360 + 38 * 640, high));
    }

    /** Private evaluation only. No fixture ever enters a voice provider or AudioRecord. */
    @Test public void provisionedSpringMatchesReferenceEventsOnExistingSyntheticFixtures() throws Exception {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        assumeTrue("RS1 not provisioned", WakeWordSettings.provisioned(context));
        long cpu = 0, samples = 0;
        for (String name : new String[]{"hey_jarvis", "wake_us_f", "wake_gb", "ordinary_speech",
                "negative_alexa", "negative_player", "followup_query"}) {
            short[] pcm = fixture(name);
            try (JarvisDetector detector = WakeWordSettings.load(context)) {
                short[] block = new short[JarvisDetector.BLOCK];
                int fired = 0;
                long before = Debug.threadCpuTimeNanos();
                for (int i = 0; i < pcm.length; i += block.length) {
                    int count = Math.min(block.length, pcm.length - i);
                    System.arraycopy(pcm, i, block, 0, count);
                    if (detector.accept(block, count)) {
                        fired++;
                        assertEquals(name, name.equals("hey_jarvis") ? 34640 : 34000, i + 80);
                    }
                }
                cpu += Debug.threadCpuTimeNanos() - before;
                samples += pcm.length;
                // Regression parity, not a claim of accuracy. The GB positive is a known miss.
                assertEquals(name, name.equals("hey_jarvis") || name.equals("wake_us_f") ? 1 : 0, fired);
                Arrays.fill(block, (short) 0);
            }
        }
        System.out.println("RS1 synthetic replay samples=" + samples + " detector thread CPU ns=" + cpu);
    }

    static short[] fixture(String name) throws IOException {
        try (InputStream stream = InstrumentationRegistry.getInstrumentation().getContext()
                .getAssets().open(name + ".pcm")) {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] part = new byte[4096];
            for (int n; (n = stream.read(part)) != -1;) bytes.write(part, 0, n);
            short[] padded = new short[bytes.size() / 2 + 32_000];
            ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                .get(padded, 16_000, bytes.size() / 2);
            return padded;
        }
    }
}
