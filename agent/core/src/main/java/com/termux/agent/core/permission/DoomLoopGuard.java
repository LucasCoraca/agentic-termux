package com.termux.agent.core.permission;

public final class DoomLoopGuard {

    private final int threshold;
    private String lastSignature;
    private int count;

    public DoomLoopGuard(int threshold) {
        this.threshold = Math.max(2, threshold);
    }

    public boolean isLoop(String signature) {
        if (signature.equals(lastSignature)) {
            count++;
        } else {
            lastSignature = signature;
            count = 1;
        }
        return count >= threshold;
    }

    public void reset() {
        lastSignature = null;
        count = 0;
    }
}
