// SPDX-License-Identifier: GPL-3.0-only
package io.github.petergerdes.kiosk.synology;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.media.MediaPlayer;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import me.jxl.kiosk.plugins.KsTheme;
import me.jxl.kiosk.plugins.OverlayFactory;

/** Native playback avoids the screensaver WebView's network and document limits. */
final class VideoRenderer implements OverlayFactory, AutoCloseable {
    private static final long PREPARE_TIMEOUT_MS = 20_000;
    private static final long FIRST_FRAME_TIMEOUT_MS = 8_000;
    private static final int MEDIA_INFO_VIDEO_NOT_PLAYING = 805;
    static final int BLUR_SAMPLE_MAX_SIDE = 128;
    static final int BLUR_RADIUS = 2;
    static final float BLUR_BRIGHTNESS = 0.6f;
    static final int MIN_FRAME_LUMA = 12;
    private static final int MAX_BACKGROUND_ATTEMPTS = 5;
    private static final long BACKGROUND_RETRY_MS = 400;

    final File file;
    final String source;
    final PhotoLayout layout;
    private final String location;
    private final Consumer<String> logger;
    private final List<PlaybackView> views = new ArrayList<>();
    private volatile boolean visible;
    private volatile boolean closed;
    volatile boolean finished;
    volatile boolean failed;
    volatile String failureReason = "";

    VideoRenderer(File file, boolean fill, String location, boolean visible) {
        this(file, fill ? PhotoLayout.FILL : PhotoLayout.FIT, location, visible, "", null);
    }

    VideoRenderer(File file, PhotoLayout layout, String location, boolean visible, String source, Consumer<String> logger) {
        this.file = file;
        this.layout = layout == null ? PhotoLayout.FIT : layout;
        this.location = location;
        this.visible = visible;
        this.source = source == null ? "" : source;
        this.logger = logger;
    }

    @Override public synchronized View create(Context context, KsTheme theme) {
        PlaybackView view = new PlaybackView(context);
        if (!closed) views.add(view);
        return view;
    }

    @Override public synchronized void onDestroy(View view) {
        ((PlaybackView) view).release();
        views.remove(view);
    }

    synchronized void setVisible(boolean visible) {
        if (this.visible == visible) return;
        this.visible = visible;
        for (PlaybackView view : views) view.post(view::syncPlayback);
    }

    @Override public synchronized void close() {
        closed = true;
        for (PlaybackView view : views) view.post(view::release);
        views.clear();
        file.delete();
    }

    private void log(String message) {
        if (logger != null) logger.accept(message);
    }

    /** 3-pass separable box blur approximating a Gaussian blur, plus darkening; returns original average luma (0–255). */
    static int blurAndDarken(int[] pixels, int width, int height, int radius, float brightness) {
        int count = width * height;
        if (width <= 0 || height <= 0 || pixels.length < count) return 0;
        long lumaSum = 0;
        for (int i = 0; i < count; i++) {
            int argb = pixels[i];
            int r = (argb >>> 16) & 0xff;
            int g = (argb >>> 8) & 0xff;
            int b = argb & 0xff;
            lumaSum += (r * 77 + g * 150 + b * 29) >>> 8;
        }
        int averageLuma = (int) (lumaSum / count);
        if (radius > 0) {
            int[] temp = new int[count];
            for (int pass = 0; pass < 3; pass++) {
                boxBlurHorizontal(pixels, temp, width, height, radius);
                boxBlurVertical(temp, pixels, width, height, radius);
            }
        }
        int scale = Math.max(0, Math.min(256, Math.round(brightness * 256f)));
        for (int i = 0; i < count; i++) {
            int argb = pixels[i];
            int r = (((argb >>> 16) & 0xff) * scale) >>> 8;
            int g = (((argb >>> 8) & 0xff) * scale) >>> 8;
            int b = ((argb & 0xff) * scale) >>> 8;
            pixels[i] = 0xff000000 | (r << 16) | (g << 8) | b;
        }
        return averageLuma;
    }

    private static void boxBlurHorizontal(int[] src, int[] dst, int width, int height, int radius) {
        int window = radius * 2 + 1;
        int half = window / 2;
        for (int y = 0; y < height; y++) {
            int row = y * width;
            int rSum = 0, gSum = 0, bSum = 0;
            for (int k = -radius; k <= radius; k++) {
                int argb = src[row + clamp(k, 0, width - 1)];
                rSum += (argb >>> 16) & 0xff;
                gSum += (argb >>> 8) & 0xff;
                bSum += argb & 0xff;
            }
            for (int x = 0; x < width; x++) {
                dst[row + x] = 0xff000000
                    | (((rSum + half) / window) << 16)
                    | (((gSum + half) / window) << 8)
                    | ((bSum + half) / window);
                int outArgb = src[row + clamp(x - radius, 0, width - 1)];
                int inArgb = src[row + clamp(x + radius + 1, 0, width - 1)];
                rSum += ((inArgb >>> 16) & 0xff) - ((outArgb >>> 16) & 0xff);
                gSum += ((inArgb >>> 8) & 0xff) - ((outArgb >>> 8) & 0xff);
                bSum += (inArgb & 0xff) - (outArgb & 0xff);
            }
        }
    }

    private static void boxBlurVertical(int[] src, int[] dst, int width, int height, int radius) {
        int window = radius * 2 + 1;
        int half = window / 2;
        for (int x = 0; x < width; x++) {
            int rSum = 0, gSum = 0, bSum = 0;
            for (int k = -radius; k <= radius; k++) {
                int argb = src[clamp(k, 0, height - 1) * width + x];
                rSum += (argb >>> 16) & 0xff;
                gSum += (argb >>> 8) & 0xff;
                bSum += argb & 0xff;
            }
            for (int y = 0; y < height; y++) {
                dst[y * width + x] = 0xff000000
                    | (((rSum + half) / window) << 16)
                    | (((gSum + half) / window) << 8)
                    | ((bSum + half) / window);
                int outArgb = src[clamp(y - radius, 0, height - 1) * width + x];
                int inArgb = src[clamp(y + radius + 1, 0, height - 1) * width + x];
                rSum += ((inArgb >>> 16) & 0xff) - ((outArgb >>> 16) & 0xff);
                gSum += ((inArgb >>> 8) & 0xff) - ((outArgb >>> 8) & 0xff);
                bSum += (inArgb & 0xff) - (outArgb & 0xff);
            }
        }
    }

    private static int clamp(int value, int min, int max) {
        return value < min ? min : Math.min(value, max);
    }

    private final class PlaybackView extends FrameLayout implements TextureView.SurfaceTextureListener {
        private final ImageView background;
        private final TextureView texture;
        private MediaPlayer player;
        private Surface surface;
        private Bitmap backgroundBitmap;
        private boolean prepared;
        private boolean started;
        private boolean frameRendered;
        private boolean backgroundReady;
        private int backgroundAttempts;
        private long nextBackgroundCaptureAt;
        private int videoWidth, videoHeight;
        private int targetVideoWidth, targetVideoHeight;
        private final Runnable prepareTimeout = () -> {
            if (!prepared && !closed && !finished) {
                fail(player == null ? "video surface did not initialize" : "video preparation timed out");
            }
        };
        private final Runnable frameTimeout = () -> {
            if (!frameRendered && !closed && !finished) {
                fail("video codec produced no frames (" + videoWidth + "x" + videoHeight + ")");
            }
        };

        PlaybackView(Context context) {
            super(context);
            setBackgroundColor(Color.BLACK);
            if (layout == PhotoLayout.BLUR) {
                background = new ImageView(context);
                background.setScaleType(ImageView.ScaleType.CENTER_CROP);
                addView(background, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            } else {
                background = null;
            }
            texture = new TextureView(context);
            addView(texture, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER));
            texture.setSurfaceTextureListener(this);
            if (!location.isEmpty()) {
                TextView label = new TextView(context);
                label.setText(location);
                label.setTextColor(Color.WHITE);
                label.setTextSize(24);
                label.setTypeface(Typeface.create("serif", Typeface.ITALIC));
                label.setShadowLayer(4, 0, 2, Color.BLACK);
                LayoutParams layoutParams = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
                int margin = Math.round(24 * getResources().getDisplayMetrics().density);
                layoutParams.setMargins(margin, margin, margin, margin);
                addView(label, layoutParams);
            }
        }

        @Override public void onSurfaceTextureAvailable(SurfaceTexture available, int width, int height) {
            if (closed) return;
            release();
            try {
                surface = new Surface(available);
                player = new MediaPlayer();
                // Mute before preparation and again when prepared; never request audio focus.
                player.setVolume(0f, 0f);
                player.setSurface(surface);
                try (FileInputStream in = new FileInputStream(file)) {
                    player.setDataSource(in.getFD());
                }
                player.setOnPreparedListener(media -> {
                    prepared = true;
                    removeCallbacks(prepareTimeout);
                    media.setVolume(0f, 0f);
                    videoWidth = media.getVideoWidth();
                    videoHeight = media.getVideoHeight();
                    log("Video prepared" + (source.isEmpty() ? "" : " (" + source + ")") + ": " + videoWidth + "x" + videoHeight);
                    resize();
                    syncPlayback();
                });
                player.setOnVideoSizeChangedListener((media, w, h) -> {
                    if (w != videoWidth || h != videoHeight) {
                        videoWidth = w; videoHeight = h;
                        backgroundReady = false;
                        backgroundAttempts = 0;
                        resize();
                    }
                });
                player.setOnInfoListener((media, what, extra) -> {
                    if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                        frameRendered = true;
                        removeCallbacks(frameTimeout);
                        if (layout == PhotoLayout.BLUR && !backgroundReady) maybeCaptureBackground();
                    } else if (what == MEDIA_INFO_VIDEO_NOT_PLAYING) {
                        fail("device cannot decode this video track (info " + what + "/" + extra + ")");
                        return true;
                    }
                    return false;
                });
                player.setOnCompletionListener(media -> {
                    removeCallbacks(frameTimeout);
                    if (!frameRendered) {
                        fail("video ended without rendering frames (" + videoWidth + "x" + videoHeight + ")");
                    } else {
                        finished = true;
                    }
                });
                player.setOnErrorListener((media, what, extra) -> {
                    fail("media player error (" + what + "/" + extra + ")");
                    return true;
                });
                player.prepareAsync();
                armPrepareTimeout();
            } catch (IOException | RuntimeException error) {
                fail("unable to open video: " + error.getClass().getSimpleName());
            }
        }

        private boolean canShow() {
            return !closed && !finished && visible && isAttachedToWindow()
                && getWindowVisibility() == VISIBLE && isShown();
        }

        private void armPrepareTimeout() {
            removeCallbacks(prepareTimeout);
            if (!prepared && canShow()) postDelayed(prepareTimeout, PREPARE_TIMEOUT_MS);
        }

        void syncPlayback() {
            armPrepareTimeout();
            if (!prepared || player == null) return;
            if (canShow()) {
                if (!player.isPlaying()) {
                    player.setVolume(0f, 0f);
                    player.start();
                    started = true;
                }
                if (!frameRendered) {
                    removeCallbacks(frameTimeout);
                    postDelayed(frameTimeout, FIRST_FRAME_TIMEOUT_MS);
                }
            } else {
                removeCallbacks(frameTimeout);
                if (player.isPlaying()) player.pause();
            }
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (w > 0 && h > 0 && (w != oldw || h != oldh)) post(this::resize);
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            syncPlayback();
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(prepareTimeout);
            removeCallbacks(frameTimeout);
            super.onDetachedFromWindow();
        }

        @Override protected void onVisibilityChanged(View changedView, int visibility) {
            super.onVisibilityChanged(changedView, visibility);
            syncPlayback();
        }

        @Override protected void onWindowVisibilityChanged(int visibility) {
            super.onWindowVisibilityChanged(visibility);
            syncPlayback();
        }

        private void resize() {
            int viewWidth = getWidth(), viewHeight = getHeight();
            if (videoWidth <= 0 || videoHeight <= 0 || viewWidth == 0 || viewHeight == 0) return;
            if (layout == PhotoLayout.BLUR) {
                float scale = Math.min((float) viewWidth / videoWidth, (float) viewHeight / videoHeight);
                int targetWidth = Math.max(1, Math.round(videoWidth * scale));
                int targetHeight = Math.max(1, Math.round(videoHeight * scale));
                targetVideoWidth = targetWidth;
                targetVideoHeight = targetHeight;
                LayoutParams params = (LayoutParams) texture.getLayoutParams();
                if (params.width != targetWidth || params.height != targetHeight || params.gravity != Gravity.CENTER) {
                    texture.setLayoutParams(new LayoutParams(targetWidth, targetHeight, Gravity.CENTER));
                }
                int texWidth = texture.getWidth(), texHeight = texture.getHeight();
                if (texWidth == targetWidth && texHeight == targetHeight) {
                    texture.setTransform(null);
                    maybeCaptureBackground();
                } else if (texWidth > 0 && texHeight > 0) {
                    applyMatrix(texWidth, texHeight, false);
                }
                return;
            }
            int width = texture.getWidth(), height = texture.getHeight();
            if (width == 0 || height == 0) return;
            applyMatrix(width, height, layout == PhotoLayout.FILL);
        }

        private void applyMatrix(int width, int height, boolean fill) {
            float scale = fill ? Math.max((float) width / videoWidth, (float) height / videoHeight)
                : Math.min((float) width / videoWidth, (float) height / videoHeight);
            Matrix matrix = new Matrix();
            matrix.setScale(scale * videoWidth / width, scale * videoHeight / height, width / 2f, height / 2f);
            texture.setTransform(matrix);
        }

        private void maybeCaptureBackground() {
            if (background == null || backgroundReady || !frameRendered || closed || finished) return;
            if (targetVideoWidth <= 0 || targetVideoHeight <= 0) return;
            if (texture.getWidth() != targetVideoWidth || texture.getHeight() != targetVideoHeight) return;
            if (targetVideoWidth >= getWidth() && targetVideoHeight >= getHeight()) return;
            long now = SystemClock.uptimeMillis();
            if (backgroundAttempts > 0 && now < nextBackgroundCaptureAt) return;
            int captureWidth, captureHeight;
            if (targetVideoWidth >= targetVideoHeight) {
                captureWidth = BLUR_SAMPLE_MAX_SIDE;
                captureHeight = Math.max(1, Math.round((float) BLUR_SAMPLE_MAX_SIDE * targetVideoHeight / targetVideoWidth));
            } else {
                captureHeight = BLUR_SAMPLE_MAX_SIDE;
                captureWidth = Math.max(1, Math.round((float) BLUR_SAMPLE_MAX_SIDE * targetVideoWidth / targetVideoHeight));
            }
            Bitmap sample = null;
            try {
                sample = Bitmap.createBitmap(captureWidth, captureHeight, Bitmap.Config.ARGB_8888);
                if (texture.getBitmap(sample) == null) {
                    sample.recycle();
                    return;
                }
                int[] pixels = new int[captureWidth * captureHeight];
                sample.getPixels(pixels, 0, captureWidth, 0, 0, captureWidth, captureHeight);
                int averageLuma = blurAndDarken(pixels, captureWidth, captureHeight, BLUR_RADIUS, BLUR_BRIGHTNESS);
                sample.setPixels(pixels, 0, captureWidth, 0, 0, captureWidth, captureHeight);
                Bitmap previous = backgroundBitmap;
                backgroundBitmap = sample;
                sample = null;
                background.setImageBitmap(backgroundBitmap);
                if (previous != null) previous.recycle();
                backgroundAttempts++;
                if (averageLuma >= MIN_FRAME_LUMA || backgroundAttempts >= MAX_BACKGROUND_ATTEMPTS) {
                    backgroundReady = true;
                } else {
                    nextBackgroundCaptureAt = now + BACKGROUND_RETRY_MS;
                }
            } catch (RuntimeException ignored) {
                if (sample != null) sample.recycle();
            }
        }

        private void fail(String reason) {
            failureReason = reason;
            log("Video failed" + (source.isEmpty() ? "" : " (" + source + ")") + ": " + reason);
            failed = true;
            finished = true;
            release();
        }

        void release() {
            removeCallbacks(prepareTimeout);
            removeCallbacks(frameTimeout);
            prepared = false;
            started = false;
            frameRendered = false;
            backgroundReady = false;
            backgroundAttempts = 0;
            nextBackgroundCaptureAt = 0;
            targetVideoWidth = 0;
            targetVideoHeight = 0;
            if (background != null) background.setImageBitmap(null);
            if (backgroundBitmap != null) { backgroundBitmap.recycle(); backgroundBitmap = null; }
            if (player != null) { player.release(); player = null; }
            if (surface != null) { surface.release(); surface = null; }
        }

        @Override public void onSurfaceTextureSizeChanged(SurfaceTexture available, int width, int height) { resize(); }
        @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture available) { release(); return true; }
        @Override public void onSurfaceTextureUpdated(SurfaceTexture available) {
            if (started && !frameRendered) {
                frameRendered = true;
                removeCallbacks(frameTimeout);
            }
            if (frameRendered && layout == PhotoLayout.BLUR && !backgroundReady) maybeCaptureBackground();
        }
    }
}
