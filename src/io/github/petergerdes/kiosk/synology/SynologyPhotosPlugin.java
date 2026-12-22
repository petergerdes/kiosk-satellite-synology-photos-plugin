// SPDX-License-Identifier: GPL-3.0-only
package io.github.petergerdes.kiosk.synology;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import me.jxl.kiosk.plugins.KioskPlugin;
import me.jxl.kiosk.plugins.PluginHost;

/** KS owns activation and wake behavior. A single worker owns all NAS requests. */
public final class SynologyPhotosPlugin implements KioskPlugin {
    static final String KEY = "album";
    static final String MODE = "plugin:synology-photos:album";
    private PluginHost host;
    private ScheduledExecutorService worker;
    private ScheduledFuture<?> task;
    private Session session;
    private Map<String, Object> settings;
    private volatile boolean active;
    private volatile boolean screenOn = true;
    private volatile String view;

    @Override public synchronized void start(PluginHost host, Map<String, Object> settings) {
        this.host = host;
        active = false;
        screenOn = true;
        view = null;
        worker = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "synology-photos");
            thread.setDaemon(true);
            return thread;
        });
        host.subscribe("screensaver.state");
        host.subscribe("screensaver.view");
        host.subscribe("screen.state");
        host.executeCommand("isScreensaverActive", Collections.emptyMap(), (ok, data, error) -> {
            synchronized (SynologyPhotosPlugin.this) {
                if (this.host == host && ok) active = Boolean.TRUE.equals(data);
            }
        });
        host.executeCommand("isScreenOn", Collections.emptyMap(), (ok, data, error) -> {
            synchronized (SynologyPhotosPlugin.this) {
                if (this.host == host && ok) screenOn = Boolean.TRUE.equals(data);
            }
        });
        configure(settings);
    }

    @Override public synchronized void configure(Map<String, Object> settings) {
        if (host == null) return;
        this.settings = new HashMap<>(settings);
        cancelSession();
        String link = string(settings, "albumUrl");
        if (link.trim().isEmpty()) {
            status("Paste your Synology Photos album sharing link to connect.", false);
            host.publishScreensaver(KEY, "Album", PhotoHtml.message("Connect your album in Plugin Manager → Synology Photos."));
            return;
        }
        try {
            session = new Session(settings);
        } catch (IllegalArgumentException error) {
            status(error.getMessage(), true);
            host.publishScreensaver(KEY, "Album", PhotoHtml.message("Check the album sharing link in Plugin Manager → Synology Photos."));
            return;
        }
        host.publishScreensaver(KEY, "Album", PhotoHtml.message("Connecting to your album…"));
        status("Checking album access and loading the first item…", false);
        Session current = session;
        task = worker.scheduleWithFixedDelay(current::tick, 0, 1, TimeUnit.SECONDS);
    }

    @Override public synchronized void execute(String command, Map<String, Object> arguments) {
        if ("refresh".equals(command) && settings != null) configure(settings);
    }

    @Override public synchronized void onEvent(String event, Map<String, Object> payload) {
        if ("ks.screensaver.state".equals(event)) active = Boolean.TRUE.equals(payload.get("active"));
        if ("ks.screen.state".equals(event)) screenOn = Boolean.TRUE.equals(payload.get("on"));
        if ("ks.screensaver.view".equals(event)) view = payload.get("view") instanceof String ? (String) payload.get("view") : null;
        if (session != null && session.videoRenderer != null) session.videoRenderer.setVisible(visible());
    }

    @Override public void stop() throws InterruptedException {
        ScheduledExecutorService previous;
        synchronized (this) {
            host = null;
            cancelSession();
            previous = worker;
            worker = null;
            settings = null;
        }
        if (previous != null) {
            previous.shutdownNow();
            previous.awaitTermination(2400, TimeUnit.MILLISECONDS);
        }
    }

    private void cancelSession() {
        if (session != null) {
            session.client.close();
            if (session.videoRenderer != null) session.videoRenderer.close();
        }
        session = null;
        if (task != null) task.cancel(true);
        task = null;
    }

    private void status(String message, boolean error) {
        host.status(message, error);
        host.publishStatusTile("album", "Synology Photos", error ? "warn" : "on",
            error ? "Album needs attention" : "" + message.substring(0, Math.min(80, message.length())));
    }

    private void log(String message) {
        PluginHost current;
        synchronized (this) { current = host; }
        if (current != null) {
            try { current.log(message); } catch (RuntimeException ignored) { }
        }
    }

    private boolean visible() {
        return active && screenOn && (view == null || MODE.equals(view));
    }

    private static String string(Map<String, Object> settings, String key) {
        Object value = settings.get(key);
        return value instanceof String ? (String) value : "";
    }

    private static int number(Map<String, Object> settings, String key, int fallback, int min, int max) {
        Object value = settings.get(key);
        double number = value instanceof Number ? ((Number) value).doubleValue() : fallback;
        return Double.isFinite(number) ? (int) Math.max(min, Math.min(max, number)) : fallback;
    }

    static String caption(SynologyClient.Photo photo, Map<String, Object> settings) {
        String location = Boolean.TRUE.equals(settings.get("showLocation")) ? photo.location : "";
        String year = Boolean.FALSE.equals(settings.get("showYear")) ? "" : photo.year();
        if (location.isEmpty()) return year;
        return year.isEmpty() ? location : location + ", " + year;
    }

    /** NAS listing is already oldest-to-newest by date taken. */
    static void orderPhotos(List<SynologyClient.Photo> photos, String order, long lastPhoto) {
        if ("Newest first".equals(order)) Collections.reverse(photos);
        else if ("Shuffle".equals(order)) {
            Collections.shuffle(photos);
            if (photos.size() > 1 && photos.get(0).id == lastPhoto) Collections.swap(photos, 0, 1);
        }
    }

    private final class Session {
        final SynologyClient client;
        final String photoOrder;
        final Map<String, Object> renderSettings;
        final long interval;
        final long refresh;
        final boolean includeVideos;
        volatile VideoRenderer videoRenderer;
        List<SynologyClient.Photo> photos = new ArrayList<>();
        int index;
        int failures;
        long lastPhoto = -1;
        long nextSlide;
        long nextRefresh;
        long retryAt;
        boolean reconnect = true;
        boolean hasPhoto;
        boolean wasVisible;
        SynologyClient.Image previousImage;
        String previousCaption = "";

        Session(Map<String, Object> settings) {
            client = new SynologyClient(string(settings, "albumUrl"), string(settings, "albumPassword"));
            photoOrder = settings.get("order") instanceof String ? (String) settings.get("order") : "Shuffle";
            renderSettings = new HashMap<>(settings);
            includeVideos = Boolean.TRUE.equals(settings.get("includeVideos"));
            interval = TimeUnit.SECONDS.toNanos(number(settings, "intervalSeconds", 30, 5, 300));
            refresh = TimeUnit.MINUTES.toNanos(number(settings, "refreshMinutes", 15, 1, 120));
        }

        void tick() {
            synchronized (SynologyPhotosPlugin.this) { if (session != this || host == null) return; }
            long now = System.nanoTime();
            boolean showing = visible();
            VideoRenderer video = videoRenderer;
            if (video != null) video.setVisible(showing);
            if (hasPhoto && !showing) { wasVisible = false; return; }
            if (hasPhoto && !wasVisible) { nextSlide = now + interval; wasVisible = true; }
            if (now < retryAt) return;
            boolean updating = reconnect || now >= nextRefresh;
            try {
                if (video != null) {
                    if (!video.finished) return;
                    video.close();
                    videoRenderer = null;
                    nextSlide = 0;
                    if (video.failed) {
                        String detail = video.failureReason.isEmpty() ? "" : " (" + video.failureReason + ")";
                        throw new java.io.IOException("Unable to play this video" + detail
                            + ". Check video conversion in Synology Photos and device codec support. Skipping it.");
                    }
                }
                if (updating) {
                    client.login();
                    List<SynologyClient.Photo> updated = client.listPhotos(Boolean.TRUE.equals(renderSettings.get("showLocation")), includeVideos);
                    if (updated.isEmpty()) throw new java.io.IOException(includeVideos
                        ? "No photos or videos found. Add media to this album and let Synology finish indexing."
                        : "No photos with thumbnails found. Add photos or turn on Include videos for a video album.");
                    photos = updated;
                    index = 0;
                    orderPhotos(photos, photoOrder, lastPhoto);
                    reconnect = false;
                    nextRefresh = System.nanoTime() + refresh;
                    failures = 0;
                    updating = false;
                }
                if (hasPhoto && now < nextSlide) return;
                SynologyClient.Photo photo = photos.get(index++);
                String caption = caption(photo, renderSettings);
                if (index == photos.size()) { index = 0; }
                if (photo.video) {
                    SynologyClient.Video downloaded = client.downloadVideo(photo);
                    log("Video loaded: " + downloaded.source + ", " + Math.max(1, downloaded.file.length() / 1024) + " KiB");
                    synchronized (SynologyPhotosPlugin.this) {
                        if (session != this || host == null) { downloaded.file.delete(); return; }
                        boolean nowShowing = visible();
                        VideoRenderer next = new VideoRenderer(downloaded.file, PhotoLayout.fromSettings(renderSettings),
                            caption, nowShowing, downloaded.source, SynologyPhotosPlugin.this::log);
                        try {
                            host.publishScreensaverView(KEY, "Album", next);
                        } catch (UnsupportedOperationException | LinkageError olderHost) {
                            next.close();
                            throw new java.io.IOException("Video playback requires Kiosk Satellite 2026.10.35 or newer. Update the kiosk or turn off Include videos.");
                        } catch (RuntimeException error) { next.close(); throw error; }
                        showing = nowShowing;
                        videoRenderer = next;
                        previousImage = null;
                        previousCaption = "";
                        status("Connected · " + photos.size() + " items · Video (muted)", false);
                    }
                } else {
                    SynologyClient.Image image = client.image(photo, PhotoHtml.imageBudget(renderSettings));
                    SynologyClient.Image outgoing = previousImage;
                    if ("None".equals(renderSettings.get("transition"))) outgoing = null;
                    else if (outgoing != null && outgoing.bytes.length + image.bytes.length > PhotoHtml.MAX_IMAGE_BYTES) {
                        outgoing = PhotoEncoder.fit(outgoing.bytes, outgoing.mime, PhotoHtml.MAX_IMAGE_BYTES - image.bytes.length);
                    }
                    String html = PhotoHtml.photo(outgoing, image, renderSettings, previousCaption, caption);
                    synchronized (SynologyPhotosPlugin.this) {
                        if (session != this || host == null) return;
                        host.publishScreensaver(KEY, "Album", html);
                        status("Connected · " + photos.size() + (includeVideos ? " items" : " photos") + " · " + image.width + " × " + image.height + " px", false);
                    }
                    previousImage = image;
                    previousCaption = caption;
                }
                lastPhoto = photo.id;
                hasPhoto = true;
                wasVisible = showing;
                failures = 0;
                retryAt = 0;
                nextSlide = System.nanoTime() + interval;
                if (index == 0 && "Shuffle".equals(photoOrder)) orderPhotos(photos, photoOrder, lastPhoto);
            } catch (Exception error) {
                synchronized (SynologyPhotosPlugin.this) {
                    if (session != this || host == null || Thread.currentThread().isInterrupted()) return;
                    String message = error instanceof java.io.IOException ? error.getMessage() : "Unable to render this item. Try another album or report this issue.";
                    status(message + (hasPhoto ? " Retrying with the next item." : " Retrying automatically."), true);
                    if (!hasPhoto) host.publishScreensaver(KEY, "Album", PhotoHtml.message("Album unavailable. Check the connection status in Plugin Manager → Synology Photos."));
                }
                failures++;
                // Try the next item; reconnect after an entire failed pass.
                if (updating || failures >= photos.size()) {
                    reconnect = true;
                    retryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                } else {
                    retryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                    nextSlide = 0;
                }
            }
        }
    }
}
