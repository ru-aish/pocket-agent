package dev.pocket.agent;

/** Native Spring R30 policy. One call per 640 new samples, not per AudioRecord.read. */
final class Rs1Gate {
    static final float CUTOFF = 0.8581489324569702f;
    private boolean armed = true;
    private boolean previousHigh;
    private int quietVotes;
    private long nextAllowed;

    boolean accept(long samples, float probability) {
        if (probability < CUTOFF * 0.6f) {
            if (quietVotes < 3) quietVotes++;
            if (quietVotes == 3) armed = true;
        } else quietVotes = 0;
        boolean high = probability >= CUTOFF;
        boolean detected = armed && previousHigh && high && samples >= nextAllowed;
        previousHigh = high;
        if (detected) {
            armed = false;
            nextAllowed = samples + 24_000;
        }
        return detected;
    }
}
