package com.jaidimusic.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import java.io.ByteArrayOutputStream;
import android.graphics.BitmapFactory;
import android.graphics.Bitmap;
import android.media.MediaScannerConnection;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.LruCache;
import android.view.KeyEvent;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.jaidimusic.app.data.MediaScannerHelper;
import com.jaidimusic.app.model.SongItem;
import com.jaidimusic.app.service.MusicPlaybackService;

import org.jaudiotagger.audio.AudioFile;
import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;
import org.jaudiotagger.tag.Tag;
import org.jaudiotagger.tag.images.Artwork;
import org.jaudiotagger.tag.images.ArtworkFactory;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {
    private static final String APP_HOST = "appassets.androidplatform.net";
    private static final String APP_URL = "https://" + APP_HOST + "/index.html";
    private static final String HOME_COVER_FILE = "user_cover.png";
    private static final String PROFILE_AVATAR_FILE = "avatar_saved.png";
    private static final String KEY_HOME_COVER_PATH = "home_cover_path";
    private static final String KEY_PROFILE_AVATAR_PATH = "profile_avatar_path";
    private static final String KEY_SEEKBAR_STYLE = "seekbar_style";

    private WebView webView;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newFixedThreadPool(3);

    private List<SongItem> scannedSongs = new ArrayList<>();
    private MusicPlaybackService playbackService;
    private boolean serviceBound = false;
    private boolean pendingScanAfterPermission = false;
    private ValueCallback<Uri[]> fileChooserCallback;

    // Separate fast thumbnail cache (10MB ~ 1000 covers) + full-res cache (6MB)
    private final LruCache<String, byte[]> thumbCache = new LruCache<String, byte[]>(16 * 1024 * 1024) {
        @Override
        protected int sizeOf(@NonNull String key, @NonNull byte[] value) {
            return value.length;
        }
    };
    private final LruCache<String, byte[]> fullArtCache = new LruCache<String, byte[]>(12 * 1024 * 1024) {
        @Override
        protected int sizeOf(@NonNull String key, @NonNull byte[] value) {
            return value.length;
        }
    };

    private final Runnable progressTicker = new Runnable() {
        @Override
        public void run() {
            if (playbackService != null && playbackService.isPlaying()) {
                pushPlaybackState();
                mainHandler.postDelayed(this, 500);
            }
        }
    };

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            MusicPlaybackService.LocalBinder binder = (MusicPlaybackService.LocalBinder) service;
            playbackService = binder.getService();
            serviceBound = true;
            playbackService.setListener(() -> mainHandler.post(() -> {
                pushPlaybackState();
                mainHandler.removeCallbacks(progressTicker);
                if (playbackService != null && playbackService.isPlaying()) {
                    mainHandler.postDelayed(progressTicker, 500);
                }
            }));
            pushPlaybackState();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            serviceBound = false;
            playbackService = null;
        }
    };

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                boolean audioGranted = hasAudioPermission();
                if (audioGranted) {
                    if (pendingScanAfterPermission) {
                        pendingScanAfterPermission = false;
                        runMediaScan();
                    }
                } else {
                    pendingScanAfterPermission = false;
                    showNativeToast("Storage/Audio permission required to scan songs.");
                    evalJs("window.__jaidiOnSongsLoaded && window.__jaidiOnSongsLoaded([]);");
                }
            });

    private final ActivityResultLauncher<Intent> homeImageLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), res -> {
                if (res.getResultCode() == RESULT_OK && res.getData() != null && res.getData().getData() != null) {
                    Uri uri = res.getData().getData();
                    ioExecutor.execute(() -> saveHomeCoverFromUri(uri));
                }
            });

    private final ActivityResultLauncher<Intent> webFileChooserLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), res -> {
                if (fileChooserCallback == null) return;
                Uri[] results = null;
                if (res.getResultCode() == RESULT_OK && res.getData() != null) {
                    if (res.getData().getData() != null) {
                        results = new Uri[]{res.getData().getData()};
                    } else if (res.getData().getClipData() != null && res.getData().getClipData().getItemCount() > 0) {
                        Uri clipUri = res.getData().getClipData().getItemAt(0).getUri();
                        if (clipUri != null) results = new Uri[]{clipUri};
                    }
                }
                fileChooserCallback.onReceiveValue(results);
                fileChooserCallback = null;
            });

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.parseColor("#0B1026"));
        getWindow().setNavigationBarColor(Color.parseColor("#0B1026"));
        WindowInsetsControllerCompat insetsCtrl =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (insetsCtrl != null) {
            insetsCtrl.setAppearanceLightStatusBars(false);
            insetsCtrl.setAppearanceLightNavigationBars(false);
        }

        setContentView(R.layout.activity_main);

        View root = findViewById(R.id.rootContainer);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        webView = findViewById(R.id.webView);
        configureWebView();

        // Start + bind foreground playback service so audio keeps playing in background
        Intent svcIntent = new Intent(this, MusicPlaybackService.class);
        startService(svcIntent);
        bindService(svcIntent, serviceConnection, Context.BIND_AUTO_CREATE);

        // Request notification permission politely on Android 13+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            // Will request alongside audio permission when scan starts
        }

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView != null) {
                    webView.evaluateJavascript(
                        "(function(){ return window.__jaidiHandleBackPress ? window.__jaidiHandleBackPress() : false; })()",
                        value -> {
                            if (!"true".equals(value)) {
                                moveTaskToBack(true);
                            }
                        }
                    );
                } else {
                    moveTaskToBack(true);
                }
            }
        });

        webView.loadUrl(APP_URL);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configureWebView() {
        webView.setBackgroundColor(Color.parseColor("#0B1026"));
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setTextZoom(100);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);

        webView.addJavascriptInterface(new JaidiBridge(), "JaidiNative");

        webView.setWebViewClient(new WebViewClient() {
            @Nullable
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri == null || !APP_HOST.equals(uri.getHost())) {
                    return null;
                }
                String path = uri.getPath();
                if (path == null) path = "/";

                if ("/jaidi-art".equals(path)) {
                    return handleArtworkRequest(uri);
                }
                if ("/home-cover".equals(path)) {
                    return handleHomeCoverRequest();
                }
                if ("/profile-avatar".equals(path)) {
                    return handleProfileAvatarRequest();
                }
                return handleLocalAssetRequest(path);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                return uri == null || !APP_HOST.equals(uri.getHost());
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView wv, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileChooserCallback != null) {
                    fileChooserCallback.onReceiveValue(null);
                }
                fileChooserCallback = callback;
                try {
                    Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                    pick.addCategory(Intent.CATEGORY_OPENABLE);
                    pick.setType("image/*");
                    webFileChooserLauncher.launch(Intent.createChooser(pick, "Choose Cover Image"));
                    return true;
                } catch (Exception e) {
                    fileChooserCallback = null;
                    return false;
                }
            }
        });
    }

    private WebResourceResponse handleArtworkRequest(Uri uri) {
        String filePath = uri.getQueryParameter("path");
        String version = uri.getQueryParameter("v");
        boolean wantThumb = "1".equals(uri.getQueryParameter("thumb"));
        if (filePath == null || filePath.isEmpty()) {
            return notFoundResponse();
        }
        String cacheKey = filePath + ":" + (version != null ? version : "1");
        if (wantThumb) {
            byte[] thumb = thumbCache.get(cacheKey);
            if (thumb == null) {
                byte[] raw = MediaScannerHelper.extractEmbeddedArtwork(this, filePath);
                if (raw != null && raw.length > 0) {
                    thumb = makeThumbnailBytes(raw, 512);
                    if (thumb != null && thumb.length > 0) {
                        thumbCache.put(cacheKey, thumb);
                    }
                }
            }
            if (thumb == null || thumb.length == 0) {
                return notFoundResponse();
            }
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "public, max-age=604800");
            headers.put("Access-Control-Allow-Origin", "https://" + APP_HOST);
            return new WebResourceResponse("image/jpeg", null, 200, "OK", headers, new ByteArrayInputStream(thumb));
        }

        byte[] bytes = fullArtCache.get(cacheKey);
        if (bytes == null) {
            bytes = MediaScannerHelper.extractEmbeddedArtwork(this, filePath);
            if (bytes != null && bytes.length > 0 && bytes.length <= 1536 * 1024) {
                fullArtCache.put(cacheKey, bytes);
            }
        }
        if (bytes == null || bytes.length == 0) {
            return notFoundResponse();
        }
        String mime = MediaScannerHelper.detectImageMime(bytes);
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "public, max-age=604800");
        headers.put("Access-Control-Allow-Origin", "https://" + APP_HOST);
        return new WebResourceResponse(mime, null, 200, "OK", headers, new ByteArrayInputStream(bytes));
    }

    private byte[] makeThumbnailBytes(byte[] raw, int targetPx) {
        Bitmap bmp = null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
            int sample = 1;
            int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
            while (maxDim / sample > targetPx * 2) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
            if (bmp == null) return raw;
            if (bmp.getWidth() > targetPx || bmp.getHeight() > targetPx) {
                float scale = (float) targetPx / Math.max(bmp.getWidth(), bmp.getHeight());
                int nw = Math.max(1, Math.round(bmp.getWidth() * scale));
                int nh = Math.max(1, Math.round(bmp.getHeight() * scale));
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
                if (scaled != bmp) {
                    bmp.recycle();
                    bmp = scaled;
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 92, out);
            return out.toByteArray();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (bmp != null && !bmp.isRecycled()) bmp.recycle();
        }
    }

    private WebResourceResponse handleHomeCoverRequest() {
        SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
        String savedPath = sp.getString(KEY_HOME_COVER_PATH, "");
        File file = (savedPath != null && !savedPath.isEmpty()) ? new File(savedPath) : new File(getFilesDir(), HOME_COVER_FILE);
        if (!file.exists()) {
            return notFoundResponse();
        }
        try {
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store");
            String mime = file.getName().toLowerCase().endsWith(".png") ? "image/png" : "image/jpeg";
            return new WebResourceResponse(mime, null, 200, "OK", headers, new FileInputStream(file));
        } catch (Exception e) {
            return notFoundResponse();
        }
    }

    private WebResourceResponse handleProfileAvatarRequest() {
        SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
        String savedPath = sp.getString(KEY_PROFILE_AVATAR_PATH, "");
        File file = (savedPath != null && !savedPath.isEmpty()) ? new File(savedPath) : new File(getFilesDir(), PROFILE_AVATAR_FILE);
        if (!file.exists()) {
            return notFoundResponse();
        }
        try {
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
            headers.put("Pragma", "no-cache");
            headers.put("Expires", "0");
            String mime = file.getName().toLowerCase().endsWith(".png") ? "image/png" : "image/jpeg";
            return new WebResourceResponse(mime, null, 200, "OK", headers, new FileInputStream(file));
        } catch (Exception e) {
            return notFoundResponse();
        }
    }

    private WebResourceResponse handleLocalAssetRequest(String rawPath) {
        String rel = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
        if (rel.isEmpty()) rel = "index.html";
        if (rel.contains("..") || rel.contains("\\")) {
            return notFoundResponse();
        }
        try {
            InputStream is = getAssets().open("www/" + rel);
            String mime = guessMime(rel);
            String encoding = isTextMime(mime) ? "UTF-8" : null;
            Map<String, String> headers = new HashMap<>();
            headers.put("Access-Control-Allow-Origin", "https://" + APP_HOST);
            return new WebResourceResponse(mime, encoding, 200, "OK", headers, is);
        } catch (Exception e) {
            return notFoundResponse();
        }
    }

    private WebResourceResponse notFoundResponse() {
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", headers,
                new ByteArrayInputStream(new byte[0]));
    }

    private String guessMime(String path) {
        String p = path.toLowerCase(Locale.US);
        if (p.endsWith(".html") || p.endsWith(".htm")) return "text/html";
        if (p.endsWith(".js") || p.endsWith(".mjs")) return "text/javascript";
        if (p.endsWith(".css")) return "text/css";
        if (p.endsWith(".svg")) return "image/svg+xml";
        if (p.endsWith(".png")) return "image/png";
        if (p.endsWith(".jpg") || p.endsWith(".jpeg")) return "image/jpeg";
        if (p.endsWith(".webp")) return "image/webp";
        if (p.endsWith(".ico")) return "image/x-icon";
        if (p.endsWith(".json")) return "application/json";
        if (p.endsWith(".woff2")) return "font/woff2";
        if (p.endsWith(".woff")) return "font/woff";
        return "application/octet-stream";
    }

    private boolean isTextMime(String mime) {
        return mime.startsWith("text/") || "application/json".equals(mime) || "image/svg+xml".equals(mime);
    }

    private boolean hasAudioPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestRequiredPermissionsAndScan() {
        pendingScanAfterPermission = true;
        List<String> perms = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.READ_MEDIA_AUDIO);
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        } else {
            perms.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
        }
        permissionLauncher.launch(perms.toArray(new String[0]));
    }

    private void runMediaScan() {
        ioExecutor.execute(() -> {
            List<SongItem> items = MediaScannerHelper.scanAllAudio(MainActivity.this);
            scannedSongs = items;
            String json = MediaScannerHelper.toJsonArray(items).toString();
            mainHandler.post(() -> {
                evalJs("window.__jaidiOnSongsLoaded && window.__jaidiOnSongsLoaded(" + json + ");");
                if (items.isEmpty()) {
                    showNativeToast("No audio files found on device.");
                }
            });
        });
    }

    private void pushPlaybackState() {
        if (playbackService == null || webView == null) return;
        String stateJson = playbackService.buildStateJson().toString();
        evalJs("window.__jaidiOnPlaybackUpdate && window.__jaidiOnPlaybackUpdate(" + stateJson + ");");
    }

    private void saveHomeCoverFromUri(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return;
            ByteArrayOutputStream rawBuf = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) rawBuf.write(buf, 0, n);
            byte[] rawBytes = rawBuf.toByteArray();
            byte[] optimized = makeThumbnailBytes(rawBytes, 1080);
            byte[] toWrite = (optimized != null && optimized.length > 0) ? optimized : rawBytes;
            File outFile = new File(getFilesDir(), HOME_COVER_FILE);
            try (OutputStream out = new FileOutputStream(outFile)) {
                out.write(toWrite);
            }
            getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE)
                    .edit().putString(KEY_HOME_COVER_PATH, outFile.getAbsolutePath()).apply();
            String url = "https://" + APP_HOST + "/home-cover?v=" + System.currentTimeMillis();
            mainHandler.post(() -> {
                evalJs("window.__jaidiOnHomeImageChanged && window.__jaidiOnHomeImageChanged(" + JSONObject.quote(url) + ");");
                showNativeToast("Home cover image updated.");
            });
        } catch (Exception e) {
            showNativeToast("Could not save selected image.");
        }
    }

    private void saveArtworkToGalleryInternal(String filePath, String title) {
        ioExecutor.execute(() -> {
            byte[] bytes = MediaScannerHelper.extractEmbeddedArtwork(this, filePath);
            if (bytes == null || bytes.length == 0) {
                showNativeToast("No embedded artwork in this song.");
                return;
            }
            String mime = MediaScannerHelper.detectImageMime(bytes);
            String ext = "image/png".equals(mime) ? ".png" : ".jpg";
            String safeTitle = (title == null ? "cover" : title).replaceAll("[^a-zA-Z0-9\u0980-\u09FF_-]+", "_");
            String fileName = "JAIDI_" + safeTitle + "_" + System.currentTimeMillis() + ext;

            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ContentValues values = new ContentValues();
                    values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
                    values.put(MediaStore.Images.Media.MIME_TYPE, mime);
                    values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/JaidiMusic");
                    Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                    if (uri == null) throw new IllegalStateException("Insert failed");
                    try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                        if (out == null) throw new IllegalStateException("Stream null");
                        out.write(bytes);
                    }
                } else {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "JaidiMusic");
                    if (!dir.exists()) dir.mkdirs();
                    File outFile = new File(dir, fileName);
                    try (FileOutputStream fos = new FileOutputStream(outFile)) {
                        fos.write(bytes);
                    }
                    MediaScannerConnection.scanFile(this, new String[]{outFile.getAbsolutePath()}, new String[]{mime}, null);
                }
                showNativeToast("Saved to Pictures/JaidiMusic");
            } catch (Exception e) {
                showNativeToast("Could not save image to gallery.");
            }
        });
    }

    private void savePermanentTagInternal(String filePath, String title, String artist, String album, String newCoverBase64) {
        ioExecutor.execute(() -> {
            if (filePath == null || filePath.startsWith("content://")) {
                showNativeToast("Cannot edit read-only URI directly on this Android version.");
                notifyTagSaved(filePath, false, title, artist, album, System.currentTimeMillis());
                return;
            }
            File audioFileRef = new File(filePath);
            if (!audioFileRef.exists() || !audioFileRef.canWrite()) {
                showNativeToast("Android storage blocked writing to this file location.");
                notifyTagSaved(filePath, false, title, artist, album, System.currentTimeMillis());
                return;
            }

            File tempArt = null;
            try {
                AudioFile f = AudioFileIO.read(audioFileRef);
                Tag tag = f.getTagOrCreateAndSetDefault();
                if (title != null && !title.isEmpty()) tag.setField(FieldKey.TITLE, title);
                if (artist != null && !artist.isEmpty()) tag.setField(FieldKey.ARTIST, artist);
                if (album != null && !album.isEmpty()) tag.setField(FieldKey.ALBUM, album);

                if (newCoverBase64 != null && !newCoverBase64.isEmpty()) {
                    String pure = newCoverBase64.contains(",")
                            ? newCoverBase64.substring(newCoverBase64.indexOf(",") + 1)
                            : newCoverBase64;
                    byte[] imgBytes = Base64.decode(pure, Base64.DEFAULT);
                    String mime = MediaScannerHelper.detectImageMime(imgBytes);
                    String ext = "image/png".equals(mime) ? ".png" : ".jpg";
                    tempArt = new File(getCacheDir(), "jaidi_temp_cover_" + System.currentTimeMillis() + ext);
                    try (FileOutputStream fos = new FileOutputStream(tempArt)) {
                        fos.write(imgBytes);
                    }
                    Artwork artwork = ArtworkFactory.createArtworkFromFile(tempArt);
                    tag.deleteArtworkField();
                    tag.setField(artwork);
                }

                f.commit();

                long newMod = System.currentTimeMillis();
                MediaScannerConnection.scanFile(this, new String[]{filePath}, null, null);

                // Invalidate cached art entry and update in-memory lists
                thumbCache.evictAll();
                fullArtCache.evictAll();
                for (SongItem s : scannedSongs) {
                    if (filePath.equals(s.filePath)) {
                        s.title = title;
                        s.artist = artist;
                        s.album = album;
                        s.lastModified = newMod;
                    }
                }
                if (playbackService != null) {
                    playbackService.updateSongMetadata(filePath, title, artist, album, newMod);
                }

                showNativeToast("Artwork & tags saved permanently!");
                notifyTagSaved(filePath, true, title, artist, album, newMod);
            } catch (Throwable t) {
                showNativeToast("Could not write tags into this audio file.");
                notifyTagSaved(filePath, false, title, artist, album, System.currentTimeMillis());
            } finally {
                if (tempArt != null && tempArt.exists()) {
                    tempArt.delete();
                }
            }
        });
    }

    private void notifyTagSaved(String filePath, boolean ok, String title, String artist, String album, long lastMod) {
        String js = "window.__jaidiOnTagSaved && window.__jaidiOnTagSaved("
                + JSONObject.quote(filePath != null ? filePath : "") + ","
                + ok + ","
                + JSONObject.quote(title != null ? title : "") + ","
                + JSONObject.quote(artist != null ? artist : "") + ","
                + JSONObject.quote(album != null ? album : "") + ","
                + lastMod + ");";
        evalJs(js);
    }

    private void evalJs(String js) {
        mainHandler.post(() -> {
            if (webView != null) webView.evaluateJavascript(js, null);
        });
    }

    private void showNativeToast(String msg) {
        mainHandler.post(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
    }

    // Native JavaScript bridge matching src/utils/nativeBridge.ts
    public class JaidiBridge {
        @JavascriptInterface
        public boolean isNativeApp() {
            return true;
        }

        @JavascriptInterface
        public void scanMedia() {
            mainHandler.post(() -> {
                if (hasAudioPermission()) {
                    runMediaScan();
                } else {
                    requestRequiredPermissionsAndScan();
                }
            });
        }

        @JavascriptInterface
        public String getCachedSongsJson() {
            return MediaScannerHelper.getCachedSongsJson(MainActivity.this);
        }

        @JavascriptInterface
        public void playSong(String filePath, String queueJson, int index) {
            mainHandler.post(() -> {
                if (playbackService == null) return;
                List<SongItem> targetQueue = new ArrayList<>();
                if (queueJson != null && !queueJson.trim().isEmpty()) {
                    try {
                        JSONArray arr = new JSONArray(queueJson);
                        for (int i = 0; i < arr.length(); i++) {
                            SongItem item = SongItem.fromJson(arr.optJSONObject(i));
                            if (item != null) {
                                item.contentUri = MediaScannerHelper.lookupContentUri(item.filePath);
                                targetQueue.add(item);
                            }
                        }
                    } catch (Exception ignored) {}
                }
                if (targetQueue.isEmpty()) {
                    targetQueue.addAll(scannedSongs);
                }
                if (targetQueue.isEmpty()) {
                    try {
                        JSONArray cached = new JSONArray(MediaScannerHelper.getCachedSongsJson(MainActivity.this));
                        for (int i = 0; i < cached.length(); i++) {
                            SongItem item = SongItem.fromJson(cached.optJSONObject(i));
                            if (item != null) targetQueue.add(item);
                        }
                    } catch (Exception ignored) {}
                }
                int resolvedIndex = Math.max(0, Math.min(index, Math.max(0, targetQueue.size() - 1)));
                if (filePath != null && !filePath.isEmpty()) {
                    for (int i = 0; i < targetQueue.size(); i++) {
                        if (filePath.equals(targetQueue.get(i).filePath)) {
                            resolvedIndex = i;
                            break;
                        }
                    }
                }
                playbackService.setQueueAndPlay(targetQueue, resolvedIndex);
            });
        }

        @JavascriptInterface
        public void togglePlayPause() {
            mainHandler.post(() -> {
                if (playbackService != null) playbackService.togglePlayPause();
            });
        }

        @JavascriptInterface
        public void playNext() {
            mainHandler.post(() -> {
                if (playbackService != null) playbackService.playNext();
            });
        }

        @JavascriptInterface
        public void playPrevious() {
            mainHandler.post(() -> {
                if (playbackService != null) playbackService.playPrevious();
            });
        }

        @JavascriptInterface
        public void seekTo(double positionMs) {
            mainHandler.post(() -> {
                if (playbackService != null) playbackService.seekTo(Math.round(positionMs));
            });
        }

        @JavascriptInterface
        public void setShuffle(boolean enabled) {
            mainHandler.post(() -> {
                if (playbackService != null) playbackService.setShuffle(enabled);
            });
        }

        @JavascriptInterface
        public void setRepeatMode(String mode) {
            mainHandler.post(() -> {
                if (playbackService != null) playbackService.setRepeatMode(mode);
            });
        }

        @JavascriptInterface
        public void saveArtworkToGallery(String filePath, String title) {
            saveArtworkToGalleryInternal(filePath, title);
        }

        @JavascriptInterface
        public void pickHomeImage() {
            mainHandler.post(() -> {
                try {
                    Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                    pick.addCategory(Intent.CATEGORY_OPENABLE);
                    pick.setType("image/*");
                    homeImageLauncher.launch(Intent.createChooser(pick, "Choose Home Image"));
                } catch (Exception e) {
                    showNativeToast("Unable to open gallery.");
                }
            });
        }

        @JavascriptInterface
        public String getHomeImageUrl() {
            SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
            String savedPath = sp.getString(KEY_HOME_COVER_PATH, "");
            File file = (savedPath != null && !savedPath.isEmpty()) ? new File(savedPath) : new File(getFilesDir(), HOME_COVER_FILE);
            if (!file.exists()) return "";
            return "https://" + APP_HOST + "/home-cover?v=" + file.lastModified();
        }

        @JavascriptInterface
        public void resetHomeImage() {
            SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
            String savedPath = sp.getString(KEY_HOME_COVER_PATH, "");
            File file = (savedPath != null && !savedPath.isEmpty()) ? new File(savedPath) : new File(getFilesDir(), HOME_COVER_FILE);
            if (file.exists()) file.delete();
            sp.edit().remove(KEY_HOME_COVER_PATH).apply();
        }

        @JavascriptInterface
        public void saveProfileAvatarBase64(String base64Data) {
            ioExecutor.execute(() -> {
                if (base64Data == null || base64Data.isEmpty()) return;
                try {
                    String pure = base64Data.contains(",") ? base64Data.substring(base64Data.indexOf(",") + 1) : base64Data;
                    byte[] rawBytes = Base64.decode(pure, Base64.DEFAULT);
                    File outFile = new File(getFilesDir(), PROFILE_AVATAR_FILE);
                    android.graphics.Bitmap decoded = android.graphics.BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.length);
                    try (OutputStream out = new FileOutputStream(outFile)) {
                        if (decoded != null) {
                            decoded.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
                            decoded.recycle();
                        } else {
                            out.write(rawBytes);
                        }
                        out.flush();
                    }
                    getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE)
                            .edit().putString(KEY_PROFILE_AVATAR_PATH, outFile.getAbsolutePath()).apply();
                    String url = "https://" + APP_HOST + "/profile-avatar?v=" + System.currentTimeMillis();
                    runOnUiThread(() -> { if (webView != null) webView.clearCache(false); });
                    evalJs("window.__jaidiOnProfileAvatarChanged && window.__jaidiOnProfileAvatarChanged(" + JSONObject.quote(url) + ");");
                    showNativeToast("Profile photo saved.");
                } catch (Exception e) {
                    showNativeToast("Could not save profile photo.");
                }
            });
        }

        @JavascriptInterface
        public String getProfileAvatarUrl() {
            SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
            String savedPath = sp.getString(KEY_PROFILE_AVATAR_PATH, "");
            File file = (savedPath != null && !savedPath.isEmpty()) ? new File(savedPath) : new File(getFilesDir(), PROFILE_AVATAR_FILE);
            if (!file.exists()) return "";
            return "https://" + APP_HOST + "/profile-avatar?v=" + System.currentTimeMillis();
        }

        @JavascriptInterface
        public void resetProfileAvatar() {
            SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
            String savedPath = sp.getString(KEY_PROFILE_AVATAR_PATH, "");
            File file = (savedPath != null && !savedPath.isEmpty()) ? new File(savedPath) : new File(getFilesDir(), PROFILE_AVATAR_FILE);
            if (file.exists()) file.delete();
            sp.edit().remove(KEY_PROFILE_AVATAR_PATH).apply();
        }

        @JavascriptInterface
        public void savePermanentTag(String filePath, String title, String artist, String album, String newCoverBase64) {
            savePermanentTagInternal(filePath, title, artist, album, newCoverBase64);
        }

        @JavascriptInterface
        public void showToast(String message) {
            showNativeToast(message);
        }

        @JavascriptInterface
        public void moveAudioFile(String filePath, String targetFolder) {
            ioExecutor.execute(() -> {
                if (filePath == null || targetFolder == null || targetFolder.trim().isEmpty()) return;
                try {
                    File src = new File(filePath);
                    if (!src.exists()) {
                        showNativeToast("Source file not found.");
                        return;
                    }
                    File musicRoot = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MUSIC);
                    File destDir = new File(musicRoot, targetFolder.trim());
                    if (!destDir.exists()) destDir.mkdirs();
                    File dst = new File(destDir, src.getName());
                    if (src.renameTo(dst)) {
                        android.media.MediaScannerConnection.scanFile(
                            MainActivity.this,
                            new String[]{src.getAbsolutePath(), dst.getAbsolutePath()},
                            null,
                            (p, u) -> runMediaScan()
                        );
                        showNativeToast("Moved to " + targetFolder.trim());
                    } else {
                        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
                            byte[] buf = new byte[8192];
                            int len;
                            while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                        }
                        src.delete();
                        android.media.MediaScannerConnection.scanFile(
                            MainActivity.this,
                            new String[]{src.getAbsolutePath(), dst.getAbsolutePath()},
                            null,
                            (p, u) -> runMediaScan()
                        );
                        showNativeToast("Moved to " + targetFolder.trim());
                    }
                } catch (Exception e) {
                    showNativeToast("Could not move file (storage permission needed).");
                }
            });
        }

        @JavascriptInterface
        public void copyAudioFile(String filePath, String targetFolder) {
            ioExecutor.execute(() -> {
                if (filePath == null || targetFolder == null || targetFolder.trim().isEmpty()) return;
                try {
                    File src = new File(filePath);
                    if (!src.exists()) {
                        showNativeToast("Source file not found.");
                        return;
                    }
                    File musicRoot = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_MUSIC);
                    File destDir = new File(musicRoot, targetFolder.trim());
                    if (!destDir.exists()) destDir.mkdirs();
                    File dst = new File(destDir, src.getName());
                    try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
                        byte[] buf = new byte[8192];
                        int len;
                        while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                    }
                    android.media.MediaScannerConnection.scanFile(
                        MainActivity.this,
                        new String[]{dst.getAbsolutePath()},
                        null,
                        (p, u) -> runMediaScan()
                    );
                    showNativeToast("Copied to " + targetFolder.trim());
                } catch (Exception e) {
                    showNativeToast("Could not copy file.");
                }
            });
        }

        @JavascriptInterface
        public void deleteAudioFile(String filePath) {
            ioExecutor.execute(() -> {
                if (filePath == null || filePath.trim().isEmpty()) return;
                try {
                    File f = new File(filePath);
                    boolean deleted = !f.exists() || f.delete();
                    if (deleted) {
                        getContentResolver().delete(
                            android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                            android.provider.MediaStore.Audio.Media.DATA + "=?",
                            new String[]{filePath}
                        );
                        showNativeToast("Song deleted.");
                        runMediaScan();
                    } else {
                        showNativeToast("Could not delete file from storage.");
                    }
                } catch (Exception e) {
                    showNativeToast("Delete requires storage access permission.");
                }
            });
        }

        @JavascriptInterface
        public String getSeekbarStyle() {
            SharedPreferences sp = getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE);
            return sp.getString(KEY_SEEKBAR_STYLE, "waveform");
        }

        @JavascriptInterface
        public void setSeekbarStyle(String style) {
            if (style == null) return;
            String normalized = style.trim().toLowerCase();
            if (!"waveform".equals(normalized) && !"classic".equals(normalized) && !"welding".equals(normalized)) {
                return;
            }
            getSharedPreferences(MediaScannerHelper.PREFS_NAME, MODE_PRIVATE)
                .edit().putString(KEY_SEEKBAR_STYLE, normalized).apply();
        }

        @JavascriptInterface
        public int getVolumePercent() {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return 75;
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            return Math.round((cur * 100f) / max);
        }

        @JavascriptInterface
        public void setVolumePercent(int percent) {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am == null) return;
            int clamped = Math.max(0, Math.min(100, percent));
            int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            int target = Math.round((clamped * max) / 100f);
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
        }

        @JavascriptInterface
        public void openExternalUrl(String url) {
            if (url == null || url.trim().isEmpty()) return;
            final String target = url.trim();
            runOnUiThread(() -> {
                try {
                    Intent intent;
                    if (target.startsWith("mailto:")) {
                        intent = new Intent(Intent.ACTION_SENDTO, Uri.parse(target));
                    } else if (target.startsWith("https://") || target.startsWith("http://")) {
                        intent = new Intent(Intent.ACTION_VIEW, Uri.parse(target));
                    } else {
                        return;
                    }
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                } catch (Exception e) {
                    showNativeToast("No app available to open link.");
                }
            });
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
                AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
                if (am != null) {
                    int dir = (code == KeyEvent.KEYCODE_VOLUME_UP)
                        ? AudioManager.ADJUST_RAISE
                        : AudioManager.ADJUST_LOWER;
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0);
                    int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                    int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                    int pct = Math.round((cur * 100f) / max);
                    evalJs("window.__jaidiOnVolumeChange && window.__jaidiOnVolumeChange(" + pct + ");");
                    return true;
                }
            }
        } else if (event.getAction() == KeyEvent.ACTION_UP) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (playbackService != null) {
            pushPlaybackState();
            if (playbackService.isPlaying()) {
                mainHandler.removeCallbacks(progressTicker);
                mainHandler.postDelayed(progressTicker, 500);
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        mainHandler.removeCallbacks(progressTicker);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mainHandler.removeCallbacks(progressTicker);
        if (serviceBound) {
            unbindService(serviceConnection);
            serviceBound = false;
        }
        ioExecutor.shutdownNow();
        if (webView != null) {
            webView.destroy();
            webView = null;
        }
    }
}
