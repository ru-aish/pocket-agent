package dev.pocket.agent;

import android.content.Context;
import android.content.ContextWrapper;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

@RunWith(AndroidJUnit4.class)
public final class SpringDetectorDeviceTest {
    @Test public void missingPackKeepsLegacyAndCorruptPreviewPackFailsClosed() throws Exception {
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File privateDir = Files.createTempDirectory(app.getCacheDir().toPath(), "spring-test").toFile();
        Context preview = new ContextWrapper(app) {
            @Override public String getPackageName() { return "dev.pocket.agent.uipreview"; }
            @Override public File getNoBackupFilesDir() { return privateDir; }
        };
        Context regular = new ContextWrapper(preview) {
            @Override public String getPackageName() { return "dev.pocket.agent"; }
        };
        File candidate = WakeWordSettings.springPack(preview);
        try {
            assertFalse(WakeWordSettings.springSelected(preview));
            try (WakeDetector legacy = WakeWordSettings.open(preview, () -> 0.75)) {
                assertFalse(legacy instanceof SpringDetector);
                assertFalse(legacy.accept(new short[160], 160));
            }
            // Exact size is not sufficient; the bytes must match the pinned SHA.
            try (RandomAccessFile zeros = new RandomAccessFile(candidate, "rw")) {
                zeros.setLength(SpringDetector.PACK_SIZE);
            }
            assertFalse(WakeWordSettings.springSelected(regular));
            assertEquals(BuildConfig.DEBUG, WakeWordSettings.springSelected(preview));
            if (BuildConfig.DEBUG) {
                try (WakeDetector ignored = WakeWordSettings.open(preview, () -> 0.75)) {
                    fail("Wrong preview pack opened a detector");
                } catch (IOException expected) {
                    assertEquals("Wrong Spring pack", expected.getMessage());
                }
            }
        } finally {
            Files.deleteIfExists(candidate.toPath());
            Files.deleteIfExists(privateDir.toPath());
        }
    }

    @Test public void privatePinnedPackProducesExactReferenceEvents() throws Exception {
        Context target = InstrumentationRegistry.getInstrumentation().getTargetContext();
        assumeTrue("Private Spring pack not provisioned; checked on host JVM separately", WakeWordSettings.springSelected(target));
        String[] names = {"hey_jarvis", "wake_us_f", "wake_gb", "ordinary_speech",
            "negative_alexa", "negative_player", "followup_query"};
        int[] eventAt = {34_640, 34_000, -1, -1, -1, -1, -1};
        for (int i = 0; i < names.length; i++) {
            short[] pcm = fixture(names[i]);
            try (WakeDetector detector = WakeWordSettings.open(target, () -> 0.75)) {
                assertTrue(detector instanceof SpringDetector);
                short[] block = new short[WakeDetector.BLOCK_SAMPLES];
                for (int start = 0; start < pcm.length;) {
                    int stop = Math.min(start + block.length, pcm.length);
                    if (eventAt[i] > start && eventAt[i] <= stop && eventAt[i] != start + 1)
                        stop = eventAt[i] - 1;
                    else if (eventAt[i] == start + 1) stop = start + 1;
                    System.arraycopy(pcm, start, block, 0, stop - start);
                    assertEquals(names[i] + " @ " + stop, eventAt[i] == stop,
                        detector.accept(block, stop - start));
                    start = stop;
                }
            }
        }
    }

    private static short[] fixture(String name) throws IOException {
        try (InputStream stream = InstrumentationRegistry.getInstrumentation().getContext()
                .getAssets().open(name + ".pcm")) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int n; (n = stream.read(buffer)) != -1;) bytes.write(buffer, 0, n);
            byte[] data = bytes.toByteArray();
            short[] padded = new short[data.length / 2 + 32_000];
            ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                .get(padded, 16_000, data.length / 2);
            return padded;
        }
    }
}
