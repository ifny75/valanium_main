package app.valanium;

import java.util.Arrays;

/** 50 ms microphone peaks. A fixed-size copy travels inside the encrypted voice body. */
final class VoiceEnvelope {
    static final int INTERVAL = 50;
    private final byte[] peaks = new byte[2500];
    private int size;

    void reset() { Arrays.fill(peaks, (byte)0); size = 0; }

    void push(int amplitude) {
        if (size < peaks.length) peaks[size++] = level(amplitude);
    }

    static byte level(int amplitude) {
        double peak = Math.min(32768, Math.abs((double) amplitude));
        return (byte)Math.round(255 * Math.sqrt(peak / 32768));
    }

    int recent(int back) {
        return back >= size ? 0 : peaks[size - 1 - back] & 255;
    }

    byte[] finish() {
        byte[] bins = new byte[96];
        for (int i=0; i<bins.length && size>0; i++) {
            int from = i * size / bins.length;
            int to = Math.max(from + 1, (i+1) * size / bins.length);
            int peak = 0;
            for (int j=from; j<to; j++) peak = Math.max(peak, peaks[j] & 255);
            bins[i] = (byte)peak;
        }
        reset();
        return bins;
    }
}
