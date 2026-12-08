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
import me.jxl.kiosk.plugins.KsTheme;
import me.jxl.kiosk.plugins.OverlayFactory;

/** Native playback avoids the screensaver WebView's network and document limits. */
final class VideoRenderer implements OverlayFactory, AutoCloseable {
    final File file;
    private final boolean fill;
    private final String location;
    private final List<PlaybackView> views = new ArrayList<>();
    private volatile boolean visible;
    private volatile boolean closed;
    volatile boolean finished;
    volatile boolean failed;

    VideoRenderer(File file, boolean fill, String location, boolean visible) {
        this.file = file; this.fill = fill; this.location = location; this.visible = visible;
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

    private final class PlaybackView extends FrameLayout implements TextureView.SurfaceTextureListener {
        private final TextureView texture;
        private MediaPlayer player;
        private Surface surface;
        private boolean prepared;
        private int videoWidth, videoHeight;
        private final Runnable timeout = () -> {
            if (!prepared && player != null) fail();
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
            try {
                surface = new Surface(available);
                player = new MediaPlayer();
                // Mute before preparation or any possible start; never request audio focus.
                player.setVolume(0f, 0f);
                player.setSurface(surface);
                try (FileInputStream in = new FileInputStream(file)) {
                    player.setDataSource(in.getFD());
                }
                player.setOnPreparedListener(media -> {
                    prepared = true;
                    removeCallbacks(timeout);
                    videoWidth = media.getVideoWidth(); videoHeight = media.getVideoHeight();
                    resize();
                    syncPlayback();
                });
                player.setOnVideoSizeChangedListener((media, w, h) -> {
                    videoWidth = w; videoHeight = h; resize();
                });
                player.setOnCompletionListener(media -> finished = true);
                player.setOnErrorListener((media, what, extra) -> { fail(); return true; });
                player.prepareAsync();
                postDelayed(timeout, 30_000);
            } catch (IOException | RuntimeException error) { fail(); }
        }

        void syncPlayback() {
            if (!prepared || player == null) return;
            if (!closed && !finished && visible && getWindowVisibility() == VISIBLE && isShown()) player.start();
            else if (player.isPlaying()) player.pause();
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

        private void fail() { failed = true; finished = true; release(); }

        void release() {
            removeCallbacks(timeout);
            prepared = false;
            if (player != null) { player.release(); player = null; }
            if (surface != null) { surface.release(); surface = null; }
        }

        @Override public void onSurfaceTextureSizeChanged(SurfaceTexture available, int width, int height) { resize(); }
        @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture available) { release(); return true; }
        @Override public void onSurfaceTextureUpdated(SurfaceTexture available) {}
    }
}
