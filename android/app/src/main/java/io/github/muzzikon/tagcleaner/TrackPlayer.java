package io.github.muzzikon.tagcleaner;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;

import java.io.IOException;
import java.util.function.Consumer;

/** Foreground audition player for the file currently open in the editor. */
final class TrackPlayer {
    private final Context context;
    private final AudioManager audio;
    private final Runnable changed;
    private final Consumer<String> error;
    private final AudioAttributes attributes = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
    private final AudioManager.OnAudioFocusChangeListener focusListener = value -> {
        if (value < 0) pause();
    };
    private AudioFocusRequest focusRequest;
    private boolean focused;
    private Uri uri;
    private MediaPlayer player;
    private boolean ready, preparing, playing;
    private int duration, position;

    TrackPlayer(Context context, Runnable changed, Consumer<String> error) {
        this.context = context.getApplicationContext();
        audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        this.changed = changed;
        this.error = error;
    }

    void bind(Uri track, int durationMillis) {
        if (track == null ? uri == null : track.equals(uri)) {
            if (duration == 0) duration = durationMillis;
            return;
        }
        release();
        uri = track;
        duration = Math.max(0, durationMillis);
        position = 0;
    }

    int duration() { return duration; }
    int position() {
        if (ready && player != null) position = player.getCurrentPosition();
        return position;
    }
    boolean playing() { return playing; }
    boolean preparing() { return preparing; }

    void toggle() {
        if (uri == null || preparing) return;
        if (playing) {
            pause();
            return;
        }
        if (player != null && ready) {
            start();
            return;
        }
        try {
            MediaPlayer pending = new MediaPlayer();
            player = pending;
            preparing = true;
            pending.setAudioAttributes(attributes);
            pending.setDataSource(context, uri);
            pending.setOnPreparedListener(loaded -> {
                if (player != loaded) return;
                preparing = false;
                ready = true;
                duration = loaded.getDuration();
                if (position >= duration) position = 0;
                if (position > 0) loaded.seekTo(position);
                start();
            });
            pending.setOnCompletionListener(finished -> {
                if (player != finished) return;
                playing = false;
                position = 0;
                finished.seekTo(0);
                abandonFocus();
                changed.run();
            });
            pending.setOnErrorListener((failed, what, extra) -> {
                if (player == failed) fail("Не удалось воспроизвести этот файл.");
                return true;
            });
            pending.prepareAsync();
            changed.run();
        } catch (IOException | RuntimeException failure) {
            fail("Не удалось открыть аудио для прослушивания.");
        }
    }

    private void start() {
        if (player == null || !ready) return;
        try {
            if (!requestFocus()) {
                error.accept("Другое приложение использует звук.");
                changed.run();
                return;
            }
            player.start();
            playing = true;
            changed.run();
        } catch (RuntimeException failure) {
            fail("Воспроизведение прервано.");
        }
    }

    void seek(int millis) {
        position = Math.max(0, Math.min(duration, millis));
        if (ready && player != null) player.seekTo(position);
        changed.run();
    }

    void pause() {
        if (playing && ready && player != null) {
            try { player.pause(); } catch (IllegalStateException ignored) {}
        }
        playing = false;
        abandonFocus();
        changed.run();
    }

    void release() {
        if (player != null) {
            try { if (ready) position = player.getCurrentPosition(); } catch (IllegalStateException ignored) {}
            player.release();
            player = null;
        }
        playing = ready = preparing = false;
        abandonFocus();
        changed.run();
    }

    private boolean requestFocus() {
        if (focused) return true;
        int result;
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attributes).setOnAudioFocusChangeListener(focusListener).build();
            result = audio.requestAudioFocus(focusRequest);
        } else {
            result = audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
        }
        focused = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        return focused;
    }

    private void abandonFocus() {
        if (!focused) return;
        focused = false;
        if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) audio.abandonAudioFocusRequest(focusRequest);
        else audio.abandonAudioFocus(focusListener);
    }

    private void fail(String message) {
        release();
        error.accept(message);
    }
}
