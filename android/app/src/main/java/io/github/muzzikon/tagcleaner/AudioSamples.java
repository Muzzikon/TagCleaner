package io.github.muzzikon.tagcleaner;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.SystemClock;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** Decode only the requested window into mono, 16 kHz PCM using Android's codecs. */
final class AudioSamples {
    private static final int MAX_RATE = 192000;
    private static final long TIMEOUT_MS = 20000;

    static long durationMillis(Context context, Uri uri) throws IOException {
        var extractor = new MediaExtractor();
        try {
            extractor.setDataSource(context, uri, null);
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String type = format.getString(MediaFormat.KEY_MIME);
                if (type != null && type.startsWith("audio/") && format.containsKey(MediaFormat.KEY_DURATION)) {
                    return format.getLong(MediaFormat.KEY_DURATION) / 1000;
                }
            }
            return 0;
        } finally {
            extractor.release();
        }
    }

    static short[] read(Context context, Uri uri, long startMillis, int lengthMillis,
                        BooleanSupplier cancelled) throws IOException {
        var extractor = new MediaExtractor();
        MediaCodec codec = null;
        boolean started = false;
        try {
            extractor.setDataSource(context, uri, null);
            MediaFormat input = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String type = format.getString(MediaFormat.KEY_MIME);
                if (type != null && type.startsWith("audio/")) {
                    extractor.selectTrack(i);
                    input = format;
                    break;
                }
            }
            if (input == null) throw new IOException("В файле нет аудиодорожки.");
            long start = startMillis * 1000, end = start + lengthMillis * 1000L;
            extractor.seekTo(start, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            codec = MediaCodec.createDecoderByType(input.getString(MediaFormat.KEY_MIME));
            codec.configure(input, null, null, 0);
            codec.start();
            started = true;
            var info = new MediaCodec.BufferInfo();
            int rate = input.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            int channels = input.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            checkFormat(rate, channels);
            int encoding = AudioFormat.ENCODING_PCM_16BIT;
            short[] decoded = new short[(int) Math.min((long) MAX_RATE * (lengthMillis + 1000) / 1000,
                    (long) rate * (lengthMillis + 1000) / 1000)];
            int count = 0;
            boolean inputEnded = false, outputEnded = false;
            long lastProgress = SystemClock.elapsedRealtime();
            while (!outputEnded) {
                if (cancelled.getAsBoolean()) throw new InterruptedIOException("Распознавание остановлено.");
                if (SystemClock.elapsedRealtime() - lastProgress > TIMEOUT_MS) throw new IOException("Декодер аудио не отвечает.");
                if (!inputEnded) {
                    int index = codec.dequeueInputBuffer(5000);
                    if (index >= 0) {
                        ByteBuffer buffer = codec.getInputBuffer(index);
                        buffer.clear();
                        int size = extractor.readSampleData(buffer, 0);
                        if (size < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputEnded = true;
                        } else {
                            codec.queueInputBuffer(index, 0, size, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                        lastProgress = SystemClock.elapsedRealtime();
                    }
                }
                int index = codec.dequeueOutputBuffer(info, 5000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat format = codec.getOutputFormat();
                    int newRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    checkFormat(newRate, channels);
                    if (count != 0 && newRate != rate) throw new IOException("Частота аудио изменилась при декодировании.");
                    rate = newRate;
                    if (count == 0) decoded = new short[(int) ((long) rate * (lengthMillis + 1000) / 1000)];
                    encoding = format.containsKey(MediaFormat.KEY_PCM_ENCODING)
                            ? format.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
                    if (encoding != AudioFormat.ENCODING_PCM_16BIT && encoding != AudioFormat.ENCODING_PCM_FLOAT) {
                        throw new IOException("Декодер вернул неподдерживаемый формат PCM.");
                    }
                    lastProgress = SystemClock.elapsedRealtime();
                } else if (index >= 0) {
                    try {
                        ByteBuffer buffer = codec.getOutputBuffer(index);
                        if (buffer != null && info.size > 0) {
                            int bytesPerSample = encoding == AudioFormat.ENCODING_PCM_FLOAT ? 4 : 2;
                            int frameSize = channels * bytesPerSample, frames = info.size / frameSize;
                            long timestamp = info.presentationTimeUs;
                            int first = (int) Math.min(frames, Math.max(0, (start - timestamp) * rate / 1000000));
                            int last = (int) Math.min(frames, Math.max(0, (end - timestamp) * rate / 1000000));
                            buffer.order(ByteOrder.nativeOrder());
                            buffer.position(info.offset + first * frameSize);
                            for (int frame = first; frame < last && count < decoded.length; frame++) {
                                float sum = 0;
                                for (int c = 0; c < channels; c++) {
                                    sum += encoding == AudioFormat.ENCODING_PCM_FLOAT ? buffer.getFloat() * 32767f : buffer.getShort();
                                }
                                decoded[count++] = (short) Math.round(Math.max(-32768, Math.min(32767, sum / channels)));
                            }
                            outputEnded = timestamp + (long) frames * 1000000 / rate >= end || count == decoded.length;
                        }
                        outputEnded |= (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    } finally {
                        codec.releaseOutputBuffer(index, false);
                    }
                    lastProgress = SystemClock.elapsedRealtime();
                }
            }
            if (count < rate * 6) throw new IOException("Для распознавания нужно хотя бы 6 секунд аудио.");
            return resample(decoded, count, rate, lengthMillis);
        } catch (IllegalArgumentException | IllegalStateException error) {
            throw new IOException("Android не смог декодировать этот аудиофайл.", error);
        } finally {
            if (codec != null) {
                try { if (started) codec.stop(); } catch (IllegalStateException ignored) {}
                codec.release();
            }
            extractor.release();
        }
    }

    private static void checkFormat(int rate, int channels) throws IOException {
        if (rate < 8000 || rate > MAX_RATE || channels < 1 || channels > 16) {
            throw new IOException("Неподдерживаемая частота или число аудиоканалов.");
        }
    }

    static short[] resample(short[] source, int count, int rate, int lengthMillis) {
        int target = Math.min((int) ((long) count * SoundFingerprint.SAMPLE_RATE / rate),
                lengthMillis * SoundFingerprint.SAMPLE_RATE / 1000);
        if (rate == SoundFingerprint.SAMPLE_RATE) return Arrays.copyOf(source, target);
        short[] result = new short[target];
        double ratio = (double) rate / SoundFingerprint.SAMPLE_RATE;
        for (int i = 0; i < target; i++) {
            double start = i * ratio, end = Math.min(count, start + Math.max(1, ratio));
            double sum = 0;
            for (int j = (int) start; j < end; j++) {
                sum += source[j] * (Math.min(j + 1, end) - Math.max(j, start));
            }
            result[i] = (short) Math.round(sum / (end - start));
        }
        return result;
    }
}
