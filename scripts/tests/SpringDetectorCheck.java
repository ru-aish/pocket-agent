package dev.pocket.agent;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

/** Host JVM checks for the Android-independent detector. No audio or assets are downloaded. */
public final class SpringDetectorCheck {
    public static void main(String[] args) throws Exception {
        rejectsMalformedPacks();
        checksGate();
        System.out.println("PASS: malformed packs (4), gate vote/rearm/cooldown");
        if (args.length == 1) {
            System.out.println("SKIP: pinned model and PCM parity (no private pack supplied)");
            return;
        }
        Path fixtures = Path.of(args[0]);
        Path model = Path.of(args[1]);
        String[] names = {"hey_jarvis", "wake_us_f", "wake_gb", "ordinary_speech", "negative_alexa",
            "negative_player", "followup_query"};
        int[] events = {34_640, 34_000, -1, -1, -1, -1, -1};
        for (int i = 0; i < names.length; i++) {
            short[] pcm = fixture(fixtures.resolve(names[i] + ".pcm"));
            replay(model, pcm, events[i], names[i], new int[]{640});
            replay(model, pcm, events[i], names[i], new int[]{13, 477, 1, 221, 640, 7});
        }
        System.out.println("PASS: 14 frozen-pack replays (7 fixtures x 2 read patterns); exact match samples 34640 and 34000");
    }

    private static void rejectsMalformedPacks() throws Exception {
        for (int size : new int[]{0, SpringDetector.PACK_SIZE - 1, SpringDetector.PACK_SIZE,
                SpringDetector.PACK_SIZE + 1}) {
            try (SpringDetector ignored = new SpringDetector(new ByteArrayInputStream(new byte[size]))) {
                throw new AssertionError("Accepted malformed pack: " + size);
            } catch (IOException expected) { /* no parsing with invalid untrusted bytes */ }
        }
    }

    private static void checksGate() {
        Rs1Gate gate = new Rs1Gate();
        float high = Rs1Gate.CUTOFF;
        require(!gate.accept(80, high), "one vote");
        require(!gate.accept(720, high * 0.9f), "non-adjacent vote");
        require(!gate.accept(1360, high), "new first vote");
        require(gate.accept(2000, high), "adjacent votes");
        for (int i = 1; i <= 3; i++) require(!gate.accept(2000 + i * 640, 0f), "quiet votes");
        for (int i = 4; i <= 37; i++) require(!gate.accept(2000 + i * 640, high), "cooldown");
        require(gate.accept(2000 + 38 * 640, high), "next allowed vote");
        require(!gate.accept(28_000, 0f), "needs three new quiet votes");
        require(!gate.accept(28_640, 0f), "two quiet votes");
        require(!gate.accept(29_280, high), "quiet votes must be adjacent");
        require(!gate.accept(29_920, high), "not rearmed");
    }

    private static short[] fixture(Path file) throws IOException {
        byte[] raw = Files.readAllBytes(file);
        short[] padded = new short[raw.length / 2 + 32_000];
        ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            .get(padded, 16_000, raw.length / 2);
        return padded;
    }

    private static void replay(Path model, short[] pcm, int event, String name, int[] sizes) throws Exception {
        try (InputStream stream = Files.newInputStream(model);
                SpringDetector detector = new SpringDetector(stream)) {
            short[] block = new short[640];
            for (int position = 0, chunk = 0; position < pcm.length; chunk++) {
                int stop = Math.min(pcm.length, position + sizes[chunk % sizes.length]);
                // Split immediately before and on the expected event sample,
                // to assert the exact clock, not merely the enclosing chunk.
                if (event > position && event <= stop) stop = Math.max(position + 1, event - 1);
                System.arraycopy(pcm, position, block, 0, stop - position);
                require(detector.accept(block, stop - position) == (stop == event), name + " @ " + stop);
                position = stop;
            }
            detector.close();
            try {
                detector.accept(block, 0);
                throw new AssertionError("Accepted calls after close");
            } catch (IllegalStateException expected) { }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
