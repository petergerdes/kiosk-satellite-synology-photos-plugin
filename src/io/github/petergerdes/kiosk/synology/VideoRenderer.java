// SPDX-License-Identifier: GPL-3.0-only
package io.github.petergerdes.kiosk.synology;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.media.MediaPlayer;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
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

    final File file;
    final String source;
    private final boolean fill;
    private final String location;
    private final Consumer<String> logger;
    private final List<PlaybackView> views = new ArrayList<>();
    private volatile boolean visible;
    private volatile boolean closed;
    volatile boolean finished;
    volatile boolean failed;
    volatile String failureReason = "";

    VideoRenderer(File file, boolean fill, String location, boolean visible) {
        this(file, fill, location, visible, "", null);
    }

    VideoRenderer(File file, boolean fill, String location, boolean visible, String source, Consumer<String> logger) {
        this.file = file;
        this.fill = fill;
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

    private final class PlaybackView extends FrameLayout implements TextureView.SurfaceTextureListener {
        private final TextureView texture;
        private MediaPlayer player;
        private Surface surface;
        private boolean prepared;
        private boolean started;
        private boolean frameRendered;
        private int videoWidth, videoHeight;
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
            texture = new TextureView(context);
            addView(texture, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            texture.setSurfaceTextureListener(this);
            if (!location.isEmpty()) {
                TextView label = new TextView(context);
                label.setText(location);
                label.setTextColor(Color.WHITE);
                label.setTextSize(24);
                label.setTypeface(Typeface.create("serif", Typeface.ITALIC));
                label.setShadowLayer(4, 0, 2, Color.BLACK);
                LayoutParams layout = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
                int margin = Math.round(24 * getResources().getDisplayMetrics().density);
                layout.setMargins(margin, margin, margin, margin);
                addView(label, layout);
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
                    videoWidth = w; videoHeight = h; resize();
                });
                player.setOnInfoListener((media, what, extra) -> {
                    if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                        frameRendered = true;
                        removeCallbacks(frameTimeout);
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
            int width = texture.getWidth(), height = texture.getHeight();
            if (videoWidth <= 0 || videoHeight <= 0 || width == 0 || height == 0) return;
            float scale = fill ? Math.max((float) width / videoWidth, (float) height / videoHeight)
                : Math.min((float) width / videoWidth, (float) height / videoHeight);
            Matrix matrix = new Matrix();
            matrix.setScale(scale * videoWidth / width, scale * videoHeight / height, width / 2f, height / 2f);
            texture.setTransform(matrix);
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
        }
    }
}
