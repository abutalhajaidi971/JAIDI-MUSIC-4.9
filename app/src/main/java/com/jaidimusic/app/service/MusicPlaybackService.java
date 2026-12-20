package com.jaidimusic.app.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.jaidimusic.app.MainActivity;
import com.jaidimusic.app.R;
import com.jaidimusic.app.data.MediaScannerHelper;
import com.jaidimusic.app.model.SongItem;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MusicPlaybackService extends Service {
    public static final String CHANNEL_ID = "jaidi_music_playback";
    public static final int NOTIFICATION_ID = 1001;

    public static final String ACTION_PLAY_PAUSE = "com.jaidimusic.action.PLAY_PAUSE";
    public static final String ACTION_NEXT = "com.jaidimusic.action.NEXT";
    public static final String ACTION_PREV = "com.jaidimusic.action.PREV";
    public static final String ACTION_STOP = "com.jaidimusic.action.STOP";

    public interface PlaybackListener {
        void onStateChanged();
    }

    public class LocalBinder extends Binder {
        public MusicPlaybackService getService() {
            return MusicPlaybackService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final ExecutorService artExecutor = Executors.newSingleThreadExecutor();
    private final Random random = new Random();

    private MediaPlayer mediaPlayer;
    private MediaSessionCompat mediaSession;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;

    private final List<SongItem> queue = new ArrayList<>();
    private int currentIndex = -1;
    private boolean shuffle = false;
    private String repeatMode = "all"; // "off" | "all" | "one"
    private boolean isPrepared = false;
    private PlaybackListener listener;

    private Bitmap currentArtBitmap = null;
    private String currentArtPath = null;

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (isPlaying()) pause();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        createNotificationChannel();

        mediaSession = new MediaSessionCompat(this, "JaidiMusicSession");
        mediaSession.setCallback(new MediaSessionCompat.Callback() {
            @Override
            public void onPlay() { resume(); }
            @Override
            public void onPause() { pause(); }
            @Override
            public void onSkipToNext() { playNext(); }
            @Override
            public void onSkipToPrevious() { playPrevious(); }
            @Override
            public void onSeekTo(long pos) { seekTo(pos); }
        });
        mediaSession.setActive(true);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            switch (intent.getAction()) {
                case ACTION_PLAY_PAUSE:
                    togglePlayPause();
                    break;
                case ACTION_NEXT:
                    playNext();
                    break;
                case ACTION_PREV:
                    playPrevious();
                    break;
                case ACTION_STOP:
                    pause();
                    stopForeground(true);
                    stopSelf();
                    break;
            }
        }
        return START_NOT_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    public void setListener(PlaybackListener listener) {
        this.listener = listener;
    }

    private void notifyListener() {
        if (listener != null) listener.onStateChanged();
    }

    public void setQueueAndPlay(List<SongItem> newQueue, int startIndex) {
        if (newQueue == null || newQueue.isEmpty()) return;
        queue.clear();
        queue.addAll(newQueue);
        currentIndex = Math.max(0, Math.min(startIndex, queue.size() - 1));
        playCurrent();
    }

    public SongItem getCurrentSong() {
        if (currentIndex >= 0 && currentIndex < queue.size()) {
            return queue.get(currentIndex);
        }
        return null;
    }

    public void updateSongMetadata(String filePath, String title, String artist, String album, long lastModified) {
        for (SongItem item : queue) {
            if (filePath != null && filePath.equals(item.filePath)) {
                item.title = title;
                item.artist = artist;
                item.album = album;
                item.lastModified = lastModified;
            }
        }
        SongItem cur = getCurrentSong();
        if (cur != null && filePath != null && filePath.equals(cur.filePath)) {
            currentArtPath = null;
            loadArtworkForNotificationAsync(cur);
        }
        notifyListener();
    }

    private void playCurrent() {
        SongItem song = getCurrentSong();
        if (song == null) return;

        releasePlayer();
        isPrepared = false;

        requestAudioFocus();
        MediaScannerHelper.incrementPlayCount(this, song.filePath);
        song.playCount += 1;

        mediaPlayer = new MediaPlayer();
        mediaPlayer.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
        mediaPlayer.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build());

        try {
            if (song.filePath.startsWith("content://")) {
                mediaPlayer.setDataSource(this, Uri.parse(song.filePath));
            } else {
                File f = new File(song.filePath);
                if (f.exists() && f.canRead()) {
                    mediaPlayer.setDataSource(song.filePath);
                } else {
                    String uriStr = (song.contentUri != null && !song.contentUri.isEmpty())
                            ? song.contentUri
                            : MediaScannerHelper.lookupContentUri(song.filePath);
                    if (uriStr != null) {
                        mediaPlayer.setDataSource(this, Uri.parse(uriStr));
                    } else {
                        mediaPlayer.setDataSource(song.filePath);
                    }
                }
            }

            mediaPlayer.setOnPreparedListener(mp -> {
                isPrepared = true;
                mp.start();
                updateNotificationAndSession();
                notifyListener();
            });

            mediaPlayer.setOnCompletionListener(mp -> handleTrackCompleted());
            mediaPlayer.setOnErrorListener((mp, what, extra) -> {
                isPrepared = false;
                notifyListener();
                return true;
            });

            mediaPlayer.prepareAsync();
            updateNotificationAndSession();
            loadArtworkForNotificationAsync(song);
            notifyListener();
        } catch (Exception ignored) {
            releasePlayer();
            notifyListener();
        }
    }

    private void handleTrackCompleted() {
        if (queue.isEmpty()) return;
        if ("one".equals(repeatMode)) {
            seekTo(0);
            resume();
            return;
        }
        if ("off".equals(repeatMode) && !shuffle && currentIndex >= queue.size() - 1) {
            pause();
            return;
        }
        playNext();
    }

    public void togglePlayPause() {
        if (mediaPlayer == null) {
            if (!queue.isEmpty()) {
                if (currentIndex < 0) currentIndex = 0;
                playCurrent();
            }
            return;
        }
        if (isPlaying()) pause();
        else resume();
    }

    public void pause() {
        if (mediaPlayer != null && isPrepared && mediaPlayer.isPlaying()) {
            mediaPlayer.pause();
        }
        updateNotificationAndSession();
        notifyListener();
    }

    public void resume() {
        if (mediaPlayer != null && isPrepared && !mediaPlayer.isPlaying()) {
            requestAudioFocus();
            mediaPlayer.start();
        } else if (mediaPlayer == null && !queue.isEmpty()) {
            playCurrent();
            return;
        }
        updateNotificationAndSession();
        notifyListener();
    }

    public void playNext() {
        if (queue.isEmpty()) return;
        if (shuffle && queue.size() > 1) {
            int next = random.nextInt(queue.size());
            if (next == currentIndex) next = (next + 1) % queue.size();
            currentIndex = next;
        } else {
            currentIndex = (currentIndex + 1) % queue.size();
        }
        playCurrent();
    }

    public void playPrevious() {
        if (queue.isEmpty()) return;
        if (getCurrentPositionMs() > 4000) {
            seekTo(0);
            return;
        }
        currentIndex = currentIndex <= 0 ? queue.size() - 1 : currentIndex - 1;
        playCurrent();
    }

    public void seekTo(long posMs) {
        if (mediaPlayer != null && isPrepared) {
            try {
                int clamped = (int) Math.max(0, Math.min(posMs, getDurationMs()));
                mediaPlayer.seekTo(clamped);
            } catch (Exception ignored) {}
        }
        updateNotificationAndSession();
        notifyListener();
    }

    public void setShuffle(boolean enabled) {
        this.shuffle = enabled;
        notifyListener();
    }

    public void setRepeatMode(String mode) {
        if ("off".equals(mode) || "all".equals(mode) || "one".equals(mode)) {
            this.repeatMode = mode;
        }
        notifyListener();
    }

    public boolean isPlaying() {
        try {
            return mediaPlayer != null && isPrepared && mediaPlayer.isPlaying();
        } catch (Exception ignored) {
            return false;
        }
    }

    public long getCurrentPositionMs() {
        try {
            return (mediaPlayer != null && isPrepared) ? mediaPlayer.getCurrentPosition() : 0L;
        } catch (Exception ignored) {
            return 0L;
        }
    }

    public long getDurationMs() {
        try {
            if (mediaPlayer != null && isPrepared) {
                int d = mediaPlayer.getDuration();
                if (d > 0) return d;
            }
        } catch (Exception ignored) {}
        SongItem cur = getCurrentSong();
        return cur != null ? Math.max(1000L, cur.durationMs) : 0L;
    }

    public JSONObject buildStateJson() {
        JSONObject obj = new JSONObject();
        try {
            SongItem cur = getCurrentSong();
            if (cur != null) obj.put("filePath", cur.filePath);
            else obj.put("filePath", JSONObject.NULL);
            obj.put("isPlaying", isPlaying());
            obj.put("positionMs", getCurrentPositionMs());
            obj.put("durationMs", getDurationMs());
            obj.put("shuffle", shuffle);
            obj.put("repeatMode", repeatMode);
        } catch (Exception ignored) {}
        return obj;
    }

    private void loadArtworkForNotificationAsync(SongItem song) {
        final String path = song.filePath;
        if (path != null && path.equals(currentArtPath)) return;
        currentArtBitmap = null;
        currentArtPath = path;

        artExecutor.execute(() -> {
            byte[] bytes = MediaScannerHelper.extractEmbeddedArtwork(this, path);
            Bitmap bmp = null;
            if (bytes != null && bytes.length > 0) {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
                int sample = 1;
                while (bounds.outWidth / sample > 512 || bounds.outHeight / sample > 512) {
                    sample *= 2;
                }
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = sample;
                bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
            }
            if (path != null && path.equals(currentArtPath)) {
                currentArtBitmap = bmp;
                updateNotificationAndSession();
            }
        });
    }

    private void updateNotificationAndSession() {
        SongItem song = getCurrentSong();
        if (song == null) return;

        boolean playing = isPlaying();
        long pos = getCurrentPositionMs();
        long dur = getDurationMs();

        PlaybackStateCompat state = new PlaybackStateCompat.Builder()
                .setActions(
                        PlaybackStateCompat.ACTION_PLAY
                                | PlaybackStateCompat.ACTION_PAUSE
                                | PlaybackStateCompat.ACTION_PLAY_PAUSE
                                | PlaybackStateCompat.ACTION_SKIP_TO_NEXT
                                | PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                                | PlaybackStateCompat.ACTION_SEEK_TO
                )
                .setState(
                        playing ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED,
                        pos,
                        playing ? 1f : 0f
                )
                .build();
        mediaSession.setPlaybackState(state);

        MediaMetadataCompat.Builder metaBuilder = new MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, song.title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, song.artist)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, song.album)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, dur);
        if (currentArtBitmap != null) {
            metaBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, currentArtBitmap);
        }
        mediaSession.setMetadata(metaBuilder.build());

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        NotificationCompat.Builder nb = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_headphones_logo)
                .setContentTitle(song.title)
                .setContentText(song.artist)
                .setSubText("JAIDI MUSIC")
                .setContentIntent(contentPi)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(playing)
                .setOnlyAlertOnce(true)
                .setLargeIcon(currentArtBitmap)
                .addAction(R.drawable.ic_prev_white, "Previous", serviceActionIntent(ACTION_PREV, 1))
                .addAction(playing ? R.drawable.ic_pause : R.drawable.ic_play,
                        playing ? "Pause" : "Play", serviceActionIntent(ACTION_PLAY_PAUSE, 2))
                .addAction(R.drawable.ic_next_white, "Next", serviceActionIntent(ACTION_NEXT, 3))
                .setStyle(new androidx.media.app.NotificationCompat.MediaStyle()
                        .setMediaSession(mediaSession.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));

        Notification notification = nb.build();
        try {
            if (playing) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                } else {
                    startForeground(NOTIFICATION_ID, notification);
                }
            } else {
                NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) nm.notify(NOTIFICATION_ID, notification);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_DETACH);
                } else {
                    stopForeground(false);
                }
            }
        } catch (Exception ignored) {}
    }

    private PendingIntent serviceActionIntent(String action, int reqCode) {
        Intent i = new Intent(this, MusicPlaybackService.class);
        i.setAction(action);
        return PendingIntent.getService(
                this, reqCode, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "JAIDI MUSIC Playback",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setShowBadge(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private void requestAudioFocus() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setOnAudioFocusChangeListener(focusListener)
                        .build();
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception ignored) {}
    }

    private void releasePlayer() {
        if (mediaPlayer != null) {
            try {
                if (mediaPlayer.isPlaying()) mediaPlayer.stop();
            } catch (Exception ignored) {}
            try {
                mediaPlayer.release();
            } catch (Exception ignored) {}
            mediaPlayer = null;
        }
        isPrepared = false;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        releasePlayer();
        if (mediaSession != null) {
            mediaSession.setActive(false);
            mediaSession.release();
        }
        artExecutor.shutdownNow();
    }
}
