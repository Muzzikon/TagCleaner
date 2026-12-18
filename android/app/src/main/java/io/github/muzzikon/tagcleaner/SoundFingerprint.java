package io.github.muzzikon.tagcleaner;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Java implementation of the Shazam-compatible spectral fingerprint and format.
 * Adapted from the MIT implementation in shazamio-core, commit
 * 083d6388c78e388c6fb5dc68c39effe523298daf (algorithm.rs, signature_format.rs).
 */
final class SoundFingerprint {
    static final int SAMPLE_RATE = 16000;
    private static final int FRAME = 2048, HOP = 128, BINS = FRAME / 2 + 1, HISTORY = 256;
    private static final int[] FREQUENCY_NEIGHBOURS = {2, 3, 6, 9};
    private static final int[] TIME_NEIGHBOURS = {4, 7, 14, 21, 28, 35, 42};
    private static final int[] SPREAD_LAGS = {1, 3, 6};

    private static final float[] WINDOW = new float[FRAME];
    private static final int[] REVERSED = new int[FRAME];
    private static final float[] COS = new float[FRAME / 2], SIN = new float[FRAME / 2];
    static {
        for (int i = 0; i < FRAME; i++) {
            double sine = Math.sin(Math.PI * (i + 1) / (FRAME + 1));
            WINDOW[i] = (float) (sine * sine);
            REVERSED[i] = Integer.reverse(i) >>> (32 - Integer.numberOfTrailingZeros(FRAME));
        }
        for (int i = 0; i < FRAME / 2; i++) {
            double angle = -2 * Math.PI * i / FRAME;
            COS[i] = (float) Math.cos(angle);
            SIN[i] = (float) Math.sin(angle);
        }
    }

    private record Peak(int frame, int magnitude, int bin) {}
    record Signature(byte[] bytes, int peakCount, int millis, List<Peak> peaks) {}
    record Overlap(double similarity, int offset, int matches) {}

    private final short[] samples = new short[FRAME];
    private final float[] real = new float[FRAME], imaginary = new float[FRAME];
    private final float[][] power = new float[HISTORY][BINS], spread = new float[HISTORY][BINS];
    private final List<List<Peak>> bands = new ArrayList<>();
    private int frames;

    private SoundFingerprint() {
        for (int i = 0; i < 4; i++) bands.add(new ArrayList<>());
    }

    static Signature create(short[] pcm) {
        var spectrum = new SoundFingerprint();
        for (int offset = 0; offset + HOP <= pcm.length; offset += HOP) spectrum.push(pcm, offset);
        return spectrum.encode(pcm.length);
    }

    private int slot(int lag) { return (frames - 1 - lag) & (HISTORY - 1); }

    private void push(short[] pcm, int offset) {
        System.arraycopy(samples, HOP, samples, 0, FRAME - HOP);
        System.arraycopy(pcm, offset, samples, FRAME - HOP, HOP);
        frames++;
        float[] current = power[slot(0)];
        fft(current);
        float[] expanded = spread[slot(0)];
        System.arraycopy(current, 0, expanded, 0, BINS);
        for (int i = 0; i + 2 < BINS; i++) {
            expanded[i] = Math.max(current[i], Math.max(current[i + 1], current[i + 2]));
        }
        for (int lag : SPREAD_LAGS) {
            float[] earlier = spread[slot(lag)];
            for (int i = 0; i < BINS; i++) earlier[i] = Math.max(earlier[i], expanded[i]);
        }
        if (frames > 45) findPeaks();
    }

    private void fft(float[] output) {
        for (int i = 0; i < FRAME; i++) {
            real[REVERSED[i]] = samples[i] * WINDOW[i];
            imaginary[REVERSED[i]] = 0;
        }
        for (int size = 2; size <= FRAME; size *= 2) {
            int half = size / 2, step = FRAME / size;
            for (int start = 0; start < FRAME; start += size) {
                for (int i = 0; i < half; i++) {
                    int left = start + i, right = left + half, angle = i * step;
                    float r = real[right] * COS[angle] - imaginary[right] * SIN[angle];
                    float im = real[right] * SIN[angle] + imaginary[right] * COS[angle];
                    real[right] = real[left] - r;
                    imaginary[right] = imaginary[left] - im;
                    real[left] += r;
                    imaginary[left] += im;
                }
            }
        }
        for (int i = 0; i < BINS; i++) {
            output[i] = Math.max(1e-10f, (real[i] * real[i] + imaginary[i] * imaginary[i]) / 131072f);
        }
    }

    private void findPeaks() {
        float[] candidate = power[slot(45)], reference = spread[slot(48)];
        for (int bin = 10; bin <= 1014; bin++) {
            float value = candidate[bin];
            int below = bin - 1;
            if (value < 1f / 64 || value < reference[below]) continue;
            if (!beatsNeighbours(value, reference, below)) continue;
            float magnitude = magnitude(value);
            float low = magnitude(candidate[bin - 1]), high = magnitude(candidate[bin + 1]);
            int refined = (bin * 64 + (int) ((high - low) * 32 / (2 * magnitude - low - high))) & 0xffff;
            int hz = refined * 125 / 1024;
            int band = hz < 250 || hz > 5500 ? -1 : hz < 520 ? 0 : hz < 1450 ? 1 : hz < 3500 ? 2 : 3;
            if (band >= 0) bands.get(band).add(new Peak(frames - 46, (int) magnitude, refined));
        }
    }

    private boolean beatsNeighbours(float value, float[] reference, int below) {
        for (int distance : FREQUENCY_NEIGHBOURS) {
            if (value <= reference[below - distance] || value <= reference[below + distance]) return false;
        }
        for (int distance : TIME_NEIGHBOURS) {
            if (value <= spread[slot(48 - distance)][below] || value <= spread[slot(48 + distance)][below]) return false;
        }
        return true;
    }

    private static float magnitude(float power) {
        return Math.max((float) Math.log(power), 1f / 64) * 1477.3f + 6144;
    }

    private Signature encode(int sampleCount) {
        var body = new ByteArrayOutputStream();
        int peakCount = 0;
        var allPeaks = new ArrayList<Peak>();
        for (int band = 0; band < bands.size(); band++) {
            List<Peak> peaks = bands.get(band);
            if (peaks.isEmpty()) continue;
            peakCount += peaks.size();
            allPeaks.addAll(peaks);
            var encoded = new ByteArrayOutputStream();
            int previous = 0;
            for (Peak peak : peaks) {
                int delta = peak.frame() - previous;
                if (delta >= 255) {
                    encoded.write(255);
                    word(encoded, peak.frame());
                    delta = 0;
                }
                encoded.write(delta);
                halfWord(encoded, peak.magnitude());
                halfWord(encoded, peak.bin());
                previous = peak.frame();
            }
            word(body, 0x60030040 + band);
            word(body, encoded.size());
            byte[] bytes = encoded.toByteArray();
            body.write(bytes, 0, bytes.length);
            while ((body.size() & 3) != 0) body.write(0);
        }
        int length = body.size() + 8;
        var result = ByteBuffer.allocate(48 + length).order(ByteOrder.LITTLE_ENDIAN);
        int[] header = {0xcafe2580, 0, length, 0x94119c00, 0, 0, 0, 3 << 27, 0, 0,
                sampleCount + 3840, 0x007c0000, 0x40000000, length};
        for (int word : header) result.putInt(word);
        result.put(body.toByteArray());
        CRC32 crc = new CRC32();
        crc.update(result.array(), 8, result.capacity() - 8);
        result.putInt(4, (int) crc.getValue());
        return new Signature(result.array(), peakCount, sampleCount * 1000 / SAMPLE_RATE, allPeaks);
    }

    /** Match time-aligned spectral peaks, allowing small codec and timing differences. */
    static Overlap compare(Signature a, Signature b) {
        final int maxOffset = 500, frequencyTolerance = 48, timeTolerance = 2;
        var buckets = new HashMap<Integer, List<Integer>>();
        for (int i = 0; i < b.peaks().size(); i++) {
            int bucket = b.peaks().get(i).bin() / 64;
            buckets.computeIfAbsent(bucket, key -> new ArrayList<>()).add(i);
        }
        int[] votes = new int[maxOffset * 2 + 1];
        for (Peak peak : a.peaks()) {
            int bucket = peak.bin() / 64;
            for (int k = bucket - 1; k <= bucket + 1; k++) {
                List<Integer> possible = buckets.get(k);
                if (possible == null) continue;
                for (int index : possible) {
                    Peak other = b.peaks().get(index);
                    int offset = other.frame() - peak.frame();
                    if (Math.abs(offset) <= maxOffset && Math.abs(other.bin() - peak.bin()) <= frequencyTolerance) {
                        votes[offset + maxOffset]++;
                    }
                }
            }
        }
        int best = 0, largest = 0;
        for (int i = 1; i + 1 < votes.length; i++) {
            int score = votes[i - 1] + votes[i] + votes[i + 1];
            if (score > largest) {
                best = i - maxOffset;
                largest = score;
            }
        }
        if (largest == 0) return new Overlap(0, 0, 0);
        int framesA = a.millis() / 8 - 45, framesB = b.millis() / 8 - 45;
        int matches = 0, countA = 0, countB = 0;
        boolean[] used = new boolean[b.peaks().size()];
        for (Peak peak : a.peaks()) {
            if (peak.frame() + best < 0 || peak.frame() + best >= framesB) continue;
            countA++;
            int nearest = -1, quality = Integer.MAX_VALUE;
            int bucket = peak.bin() / 64;
            for (int k = bucket - 1; k <= bucket + 1; k++) {
                List<Integer> possible = buckets.get(k);
                if (possible == null) continue;
                for (int index : possible) {
                    if (used[index]) continue;
                    Peak other = b.peaks().get(index);
                    int timing = Math.abs(other.frame() - peak.frame() - best);
                    int frequency = Math.abs(other.bin() - peak.bin());
                    if (timing <= timeTolerance && frequency <= frequencyTolerance && timing * 64 + frequency < quality) {
                        nearest = index;
                        quality = timing * 64 + frequency;
                    }
                }
            }
            if (nearest >= 0) {
                used[nearest] = true;
                matches++;
            }
        }
        for (Peak peak : b.peaks()) {
            if (peak.frame() - best >= 0 && peak.frame() - best < framesA) countB++;
        }
        double similarity = countA + countB == 0 ? 0 : 2.0 * matches / (countA + countB);
        return new Overlap(similarity, best, matches);
    }

    private static void word(ByteArrayOutputStream output, int value) {
        halfWord(output, value);
        halfWord(output, value >>> 16);
    }

    private static void halfWord(ByteArrayOutputStream output, int value) {
        output.write(value & 255);
        output.write((value >>> 8) & 255);
    }
}
