// SPDX-License-Identifier: GPL-3.0-only
package io.github.petergerdes.kiosk.synology;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.File;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import me.jxl.kiosk.plugins.PluginHost;
import me.jxl.kiosk.plugins.OverlayFactory;
import org.json.JSONArray;
import org.json.JSONObject;

/** An actual HTTP fake NAS checks encoding, sessions, paging, rendering and cancellation. */
public final class PluginTest {
    static final byte[] JPEG = jpegFixture();
    static final String PASSWORD = "secret &+é=";

    public static void main(String[] arguments) throws Exception {
        if (arguments.length == 2 && "--preview".equals(arguments[0])) {
            previews(Paths.get(arguments[1]));
            return;
        }
        if (arguments.length == 1) {
            liveNas(Paths.get(arguments[0]));
            return;
        }
        linksAndRenderer();
        blurredBackground();
        locationLabels();
        imageBudget();
        orderAndEffects();
        try (Nas nas = new Nas()) {
            protocol(nas);
            lifecycle(nas);
        }
        try (Nas nas = new Nas()) {
            videos(nas);
        }
        System.out.println("Synology protocol, renderer and lifecycle checks passed.");
    }

    static void orderAndEffects() {
        SynologyClient.Photo first = new SynologyClient.Photo(1, "one");
        SynologyClient.Photo second = new SynologyClient.Photo(2, "two");
        SynologyClient.Photo third = new SynologyClient.Photo(3, "three");
        List<SynologyClient.Photo> photos = new ArrayList<>(Arrays.asList(first, second, third));
        SynologyPhotosPlugin.orderPhotos(photos, "Oldest first", -1);
        assert photos.get(0).id == 1 && photos.get(2).id == 3;
        SynologyPhotosPlugin.orderPhotos(photos, "Newest first", -1);
        assert photos.get(0).id == 3 && photos.get(2).id == 1;
        for (int i = 0; i < 50; i++) {
            SynologyPhotosPlugin.orderPhotos(photos, "Shuffle", 2);
            assert photos.get(0).id != 2;
            assert new java.util.HashSet<>(photos).size() == 3;
        }
        SynologyPhotosPlugin.orderPhotos(new ArrayList<>(), "Shuffle", -1);
        SynologyPhotosPlugin.orderPhotos(new ArrayList<>(Collections.singletonList(first)), "Shuffle", 1);

        SynologyClient.Image image = new SynologyClient.Image(JPEG, "image/jpeg");
        Map<String, Object> settings = settings("");
        settings.put("transition", "Fade");
        assert PhotoHtml.imageBudget(settings) == PhotoHtml.TRANSITION_IMAGE_BYTES;
        settings.put("transitionSeconds", 1.4);
        settings.put("motion", "Ken Burns");
        String fade = PhotoHtml.photo(image, image, settings);
        assert fade.contains("class=\"fade motion\"") && fade.contains("class=\"previous\"");
        assert fade.contains("--transition:1.4s;--interval:5.0s");
        assert fade.contains("images[i].addEventListener('load'") && fade.contains("images[i].naturalWidth");
        settings.put("transition", "Slide");
        assert PhotoHtml.photo(image, image, settings).contains("class=\"slide motion\"");
        settings.put("transition", "None");
        assert PhotoHtml.imageBudget(settings) == PhotoHtml.MAX_IMAGE_BYTES;
        assert !PhotoHtml.photo(image, image, settings).contains("class=\"previous\"");
        settings.put("transition", "<script>");
        settings.put("transitionSeconds", Double.NaN);
        assert PhotoHtml.photo(image, image, settings).contains("class=\"fade motion\"");
        assert PhotoHtml.photo(image, image, settings).contains("--transition:1.0s");
        SynologyClient.Image max = new SynologyClient.Image(new byte[PhotoHtml.TRANSITION_IMAGE_BYTES], "image/jpeg");
        SynologyClient.Image outgoing = new SynologyClient.Image(new byte[PhotoHtml.MAX_IMAGE_BYTES - max.bytes.length], "image/jpeg");
        assert PhotoHtml.photo(outgoing, max, settings).getBytes(StandardCharsets.UTF_8).length < 524288 : "Two-photo transition exceeds KS limit";
        try { PhotoHtml.photo(max, max, settings); throw new AssertionError("Accepted oversized pair"); }
        catch (IllegalArgumentException expected) { }
        settings.put("transition", "None");
        assert PhotoHtml.photo(max, new SynologyClient.Image(new byte[PhotoHtml.MAX_IMAGE_BYTES], "image/jpeg"), settings)
            .getBytes(StandardCharsets.UTF_8).length < 524288;
    }

    static void previews(Path folder) throws Exception {
        Files.createDirectories(folder);
        SynologyClient.Image first = illustration(false), second = illustration(true);
        Map<String, Object> settings = settings("");
        settings.put("transitionSeconds", 2);
        settings.put("motion", "Ken Burns");
        for (String effect : Arrays.asList("None", "Fade", "Slide")) {
            settings.put("transition", effect);
            Files.write(folder.resolve(effect.toLowerCase() + ".html"),
                PhotoHtml.photo(first, second, settings, "Utrecht, Netherlands, 2024", "Lisbon, Portugal, 2025")
                    .getBytes(StandardCharsets.UTF_8));
        }
        SynologyClient.Image portrait = illustration(true, 800, 1200);
        settings.put("fit", PhotoLayout.BLUR.setting);
        settings.put("transition", "Fade");
        Files.write(folder.resolve("portrait-blur.html"),
            PhotoHtml.photo(first, portrait, settings, "Utrecht, Netherlands, 2024", "Kyoto, Japan, 2025")
                .getBytes(StandardCharsets.UTF_8));
        System.out.println("Synthetic transition previews generated.");
    }

    static void blurredBackground() {
        assert PhotoLayout.fromSetting(null) == PhotoLayout.FIT;
        assert PhotoLayout.fromSetting("Fit whole photo") == PhotoLayout.FIT;
        assert PhotoLayout.fromSetting("Fit with blurred background") == PhotoLayout.BLUR;
        assert PhotoLayout.fromSetting("Fill screen") == PhotoLayout.FILL;
        assert PhotoLayout.fromSetting("unknown") == PhotoLayout.FIT;

        SynologyClient.Image image = new SynologyClient.Image(JPEG, "image/jpeg");
        Map<String, Object> settings = settings("");
        assert !PhotoHtml.photo(image, image, settings).contains("class=\"bg\"");
        settings.put("fit", "Fill screen");
        assert !PhotoHtml.photo(image, image, settings).contains("class=\"bg\"");

        settings.put("fit", PhotoLayout.BLUR.setting);
        settings.put("transition", "Fade");
        settings.put("motion", "Ken Burns");
        String html = PhotoHtml.photo(image, image, settings, "Old place", "New place");
        assert html.contains("class=\"fade motion blur\"") && html.contains("class=\"bg\"") && html.contains("class=\"fg\"");
        assert html.contains("object-fit:contain") && html.contains("filter:blur(28px)") && html.contains("-webkit-filter:blur(28px)");
        assert html.contains("bgs[i].src=bgs[i].nextElementSibling.src");
        assert html.contains(".ready.motion .incoming .fg{animation:ken-burns");
        assert countOccurrences(html, "data:image/jpeg;base64,") == 2 : "Blur background must not duplicate base64 payloads";

        settings.put("transition", "None");
        String single = PhotoHtml.photo(image, image, settings, "Old place", "New place");
        assert countOccurrences(single, "class=\"bg\"") == 1 && countOccurrences(single, "data:image/jpeg;base64,") == 1;

        // Worst-case two-photo transition with blurred backgrounds and max-length location labels fits KS's 512 KiB limit.
        settings.put("transition", "Fade");
        String maxLabel = SynologyClient.location(new JSONObject().put("city", String.join("", Collections.nCopies(500, "<&é")))) + ", 2024";
        SynologyClient.Image incoming = new SynologyClient.Image(new byte[PhotoHtml.TRANSITION_IMAGE_BYTES], "image/jpeg");
        SynologyClient.Image outgoing = new SynologyClient.Image(new byte[PhotoHtml.MAX_IMAGE_BYTES - incoming.bytes.length], "image/jpeg");
        assert PhotoHtml.photo(outgoing, incoming, settings, maxLabel, maxLabel)
            .getBytes(StandardCharsets.UTF_8).length < 524288 : "Blurred two-photo transition exceeds KS limit";

        // Video background blur helper: preserves solid hues darkened, detects dark frames, blurs sharp edges, handles 1x1.
        int[] black = new int[16];
        Arrays.fill(black, 0xff000000);
        assert VideoRenderer.blurAndDarken(black, 4, 4, VideoRenderer.BLUR_RADIUS, VideoRenderer.BLUR_BRIGHTNESS) == 0;

        int[] solid = new int[36];
        Arrays.fill(solid, 0xffc86432);
        int solidLuma = VideoRenderer.blurAndDarken(solid, 6, 6, VideoRenderer.BLUR_RADIUS, VideoRenderer.BLUR_BRIGHTNESS);
        assert solidLuma > 100 && solidLuma < 150;
        for (int argb : solid) {
            assert (argb >>> 24) == 0xff;
            int r = (argb >>> 16) & 0xff, g = (argb >>> 8) & 0xff, b = argb & 0xff;
            assert Math.abs(r - Math.round(200 * VideoRenderer.BLUR_BRIGHTNESS)) <= 2;
            assert Math.abs(g - Math.round(100 * VideoRenderer.BLUR_BRIGHTNESS)) <= 2;
            assert Math.abs(b - Math.round(50 * VideoRenderer.BLUR_BRIGHTNESS)) <= 2;
        }

        int width = 20, height = 10;
        int[] edge = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) edge[y * width + x] = x < width / 2 ? 0xffffffff : 0xff000000;
        }
        int edgeLuma = VideoRenderer.blurAndDarken(edge, width, height, VideoRenderer.BLUR_RADIUS, VideoRenderer.BLUR_BRIGHTNESS);
        assert edgeLuma >= 120 && edgeLuma <= 135;
        int leftR = (edge[0] >>> 16) & 0xff;
        int midLeftR = (edge[width / 2 - 1] >>> 16) & 0xff;
        int midRightR = (edge[width / 2] >>> 16) & 0xff;
        int rightR = (edge[width - 1] >>> 16) & 0xff;
        assert leftR > midLeftR && midLeftR > midRightR && midRightR > rightR && rightR == 0 : "Edge was not smoothly blurred";

        int[] singlePixel = new int[]{0xff646464};
        assert VideoRenderer.blurAndDarken(singlePixel, 1, 1, VideoRenderer.BLUR_RADIUS, VideoRenderer.BLUR_BRIGHTNESS) == 100;
        assert ((singlePixel[0] >>> 16) & 0xff) >= 58 && ((singlePixel[0] >>> 16) & 0xff) <= 62;
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0, from = 0;
        while ((from = text.indexOf(needle, from)) != -1) { count++; from += needle.length(); }
        return count;
    }

    static void locationLabels() {
        assert SynologyClient.location(null).isEmpty();
        assert SynologyClient.location(new JSONObject()).isEmpty();
        JSONObject address = new JSONObject().put("city", " Amsterdam ").put("country", " Netherlands ");
        assert SynologyClient.location(address).equals("Amsterdam, Netherlands");
        address.put("city", "").put("town", "Sintra").put("country", "Portugal");
        assert SynologyClient.location(address).equals("Sintra, Portugal");
        address.remove("town");
        address.put("village", "Giethoorn").put("country", "Netherlands");
        assert SynologyClient.location(address).equals("Giethoorn, Netherlands");
        address.remove("village");
        address.put("county", "Teton County").put("state", "Wyoming").put("country", "United States");
        assert SynologyClient.location(address).equals("Teton County, United States");
        address.remove("county");
        assert SynologyClient.location(address).equals("Wyoming, United States");
        address.remove("state");
        assert SynologyClient.location(address).equals("United States");
        address.put("city", "United States");
        assert SynologyClient.location(address).equals("United States");
        address.put("country", JSONObject.NULL).put("city", 123);
        assert SynologyClient.location(address).isEmpty() : "Invalid address fields must not become labels";
        address.put("city", "Paris");
        assert SynologyClient.location(address).equals("Paris");
        String longName = String.join("", Collections.nCopies(5000, "<&é"));
        String bounded = SynologyClient.location(new JSONObject().put("city", longName));
        assert bounded.length() <= 200;

        SynologyClient.Image image = new SynologyClient.Image(JPEG, "image/jpeg");
        Map<String, Object> settings = settings("");
        SynologyClient.Photo dated = new SynologyClient.Photo(1, 1, "key", 1_735_689_599L, "Utrecht, Netherlands", false, "");
        SynologyClient.Photo undated = new SynologyClient.Photo(2, "key", "Paris");
        assert SynologyPhotosPlugin.caption(dated, settings).equals("2024");
        assert SynologyPhotosPlugin.caption(undated, settings).isEmpty();
        settings.put("showLocation", false);
        settings.put("showYear", false);
        assert SynologyPhotosPlugin.caption(dated, settings).isEmpty();
        settings.put("showLocation", true);
        assert SynologyPhotosPlugin.caption(dated, settings).equals("Utrecht, Netherlands");
        settings.put("showYear", true);
        assert SynologyPhotosPlugin.caption(dated, settings).equals("Utrecht, Netherlands, 2024");
        assert SynologyPhotosPlugin.caption(undated, settings).equals("Paris");
        assert new SynologyClient.Photo(3, 3, "key", 1_735_689_599_000L, "", false, "").year().isEmpty();
        String html = PhotoHtml.photo(image, image, settings, "Old place", "<script>alert('x')</script>&");
        assert html.contains("&lt;script&gt;alert('x')&lt;/script&gt;&amp;") && !html.contains("<script>alert");
        assert html.indexOf("Old place") < html.indexOf("class=\"incoming\"");
        assert html.indexOf("&lt;script&gt;") > html.indexOf("class=\"incoming\"");
        assert html.contains(".previous{z-index:0}.incoming{z-index:1;")
            : "Transition layers must isolate stacking contexts so the previous location cannot paint over the incoming layer";
        assert !PhotoHtml.photo(null, image, settings, "Old place", " ").contains("class=\"location\"");
        settings.put("transition", "None");
        html = PhotoHtml.photo(image, image, settings, "Old place", "Paris");
        assert !html.contains("Old place") && html.contains("Paris");
        SynologyClient.Image max = new SynologyClient.Image(new byte[PhotoHtml.MAX_IMAGE_BYTES], "image/jpeg");
        assert PhotoHtml.photo(null, max, settings, "", bounded).getBytes(StandardCharsets.UTF_8).length < 524288;
        settings.put("transition", "Fade");
        SynologyClient.Image incoming = new SynologyClient.Image(new byte[PhotoHtml.TRANSITION_IMAGE_BYTES], "image/jpeg");
        SynologyClient.Image outgoing = new SynologyClient.Image(new byte[PhotoHtml.MAX_IMAGE_BYTES - incoming.bytes.length], "image/jpeg");
        assert PhotoHtml.photo(outgoing, incoming, settings, bounded, bounded)
            .getBytes(StandardCharsets.UTF_8).length < 524288 : "Location labels must fit the renderer budget";
    }

    static SynologyClient.Image illustration(boolean second) throws Exception {
        return illustration(second, 1200, 800);
    }

    static SynologyClient.Image illustration(boolean second, int width, int height) throws Exception {
        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D graphics = image.createGraphics();
        graphics.setPaint(new java.awt.GradientPaint(0, 0, new java.awt.Color(second ? 0xD99666 : 0x386B85),
            0, height, new java.awt.Color(second ? 0x453849 : 0xA6C4C2)));
        graphics.fillRect(0, 0, width, height);
        graphics.setColor(new java.awt.Color(second ? 0xF5D89D : 0xE9E6CB));
        int sun = Math.min(width, height) / 6;
        graphics.fillOval(second ? width * 2 / 3 : width / 6, height / 7, sun, sun);
        graphics.setColor(new java.awt.Color(second ? 0x594453 : 0x315B5A));
        graphics.fillPolygon(
            new int[]{0, width / 4, width / 2, width * 4 / 5, width, width, 0},
            new int[]{height * 11 / 16, height * 2 / 5, height * 3 / 4, height / 2, height * 3 / 4, height, height}, 7);
        graphics.setColor(new java.awt.Color(second ? 0x302B36 : 0x213C3B));
        graphics.fillPolygon(
            new int[]{0, width / 3, width * 5 / 9, width * 5 / 6, width, width, 0},
            new int[]{height * 7 / 8, height * 3 / 4, height * 15 / 16, height * 11 / 16, height * 7 / 8, height, height}, 7);
        graphics.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "jpeg", out);
        return PhotoEncoder.fit(out.toByteArray(), "image/jpeg");
    }

    static byte[] jpegFixture() {
        try {
            java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_RGB);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            javax.imageio.ImageIO.write(image, "jpeg", out);
            return out.toByteArray();
        } catch (IOException error) { throw new AssertionError(error); }
    }

    static void imageBudget() throws Exception {
        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(2048, 1024, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.util.Random random = new java.util.Random(42);
        for (int y = 0; y < image.getHeight(); y++) for (int x = 0; x < image.getWidth(); x++) image.setRGB(x, y, random.nextInt());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", out);
        assert out.size() > PhotoHtml.MAX_IMAGE_BYTES;
        SynologyClient.Image result = PhotoEncoder.fit(out.toByteArray(), "image/png");
        assert result.bytes.length <= PhotoHtml.MAX_IMAGE_BYTES && result.mime.equals("image/jpeg");
        java.awt.image.BufferedImage decoded = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(result.bytes));
        assert decoded != null && Math.max(decoded.getWidth(), decoded.getHeight()) <= 1920;
        assert PhotoHtml.photo(result.bytes, result.mime, false).getBytes(StandardCharsets.UTF_8).length < 524288;
        assert Math.max(decoded.getWidth(), decoded.getHeight()) > 640 : "Detailed XL image collapsed to thumbnail resolution";
        SynologyClient.Image smaller = PhotoEncoder.fit(result.bytes, result.mime, 80_000);
        assert smaller.bytes.length <= 80_000 && smaller.width > 0 && smaller.height > 0;
        assert result.width == decoded.getWidth() && result.height == decoded.getHeight();

        java.awt.image.BufferedImage large = new java.awt.image.BufferedImage(2050, 1025, java.awt.image.BufferedImage.TYPE_INT_RGB);
        out.reset();
        javax.imageio.ImageIO.write(large, "png", out);
        SynologyClient.Image resized = PhotoEncoder.fit(out.toByteArray(), "image/png");
        decoded = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(resized.bytes));
        assert decoded.getWidth() == 1920 && decoded.getHeight() == 960 : "Decode sampling halved below the target";
        assert resized.bytes.length <= PhotoHtml.MAX_IMAGE_BYTES;
    }

    static void liveNas(Path configPath) throws Exception {
        JSONObject config = new JSONObject(new String(Files.readAllBytes(configPath), StandardCharsets.UTF_8));
        try (SynologyClient client = new SynologyClient(config.getString("albumUrl"), config.optString("albumPassword"))) {
            client.login();
            List<SynologyClient.Photo> photos = client.listPhotos();
            if (photos.isEmpty()) throw new AssertionError("Live album has no displayable photos");
            SynologyClient.Image image = client.image(photos.get(0));
            String html = PhotoHtml.photo(image.bytes, image.mime, false);
            if (html.getBytes(StandardCharsets.UTF_8).length > 524288) throw new AssertionError("Renderer budget exceeded");
            Path preview = configPath.getParent().resolve("preview/live.html");
            Files.createDirectories(preview.getParent());
            Files.write(preview, html.getBytes(StandardCharsets.UTF_8));
            System.out.println("Live NAS check passed: sharing login, " + photos.size() + " photos, "
                + image.mime + " thumbnail (" + image.bytes.length + " bytes). Private preview saved in the config's preview subdirectory.");
        }
    }

    static void linksAndRenderer() {
        SynologyClient client = new SynologyClient(" https://nas.example:5001/photo/mo/sharing/abc_123/?ignored=1#x ", "");
        assert client.loginEndpoint.toString().equals("https://nas.example:5001/photo/webapi/entry.cgi");
        assert client.albumEndpoint.toString().equals("https://nas.example:5001/photo/mo/sharing/webapi/entry.cgi");
        assert client.sharingId.equals("abc_123");
        client.close();
        SynologyClient alias = new SynologyClient("http://nas.example/photos/sharing/abc", "");
        assert alias.loginEndpoint.toString().equals("http://nas.example/photos/webapi/entry.cgi");
        alias.close();
        SynologyClient ipv6 = new SynologyClient("https://[::1]:5001/photo/mo/sharing/token", "");
        assert ipv6.albumEndpoint.getHost().contains("::1");
        ipv6.close();
        for (String invalid : Arrays.asList("nas.local", "file:///photo/mo/sharing/a", "https://nas/photo/album/1",
                "https://user:password@nas/photo/mo/sharing/a", "https://nas/photo/mo/sharing/a%0d%0a",
                "https://nas/photo/mo/sharing/a/extra", "https://quickconnect.to/album")) {
            try { new SynologyClient(invalid, ""); throw new AssertionError("Accepted invalid URL"); }
            catch (IllegalArgumentException expected) { }
        }
        String fit = PhotoHtml.photo(JPEG, "image/jpeg", false);
        assert fit.contains("object-fit:contain") && fit.contains("data:image/jpeg;base64,");
        assert PhotoHtml.photo(JPEG, "image/jpeg", true).contains("object-fit:cover");
        assert PhotoHtml.message("<script>&").contains("&lt;script&gt;&amp;");
        assert PhotoHtml.photo(new byte[PhotoHtml.MAX_IMAGE_BYTES], "image/jpeg", false)
            .getBytes(StandardCharsets.UTF_8).length < 524288;
        assert SynologyClient.imageMime("<html>not a photo".getBytes(StandardCharsets.UTF_8)) == null;
        try { PhotoHtml.photo(JPEG, "image/svg+xml", false); throw new AssertionError("Accepted active SVG"); }
        catch (IllegalArgumentException expected) { }
    }

    static void protocol(Nas nas) throws Exception {
        try (SynologyClient client = new SynologyClient(nas.link(), PASSWORD)) {
            client.login();
            List<SynologyClient.Photo> photos = client.listPhotos();
            assert photos.size() == 2 : "Pagination must include the second page and exclude videos";
            assert photos.get(1).id == 2 : "Live Photos must be shown as stills";
            assert nas.lastAdditional.equals("[\"thumbnail\"]") && photos.get(0).location.isEmpty();
            photos = client.listPhotos(true);
            assert nas.lastAdditional.equals("[\"thumbnail\",\"address\"]");
            assert photos.get(0).location.equals("Amsterdam, Netherlands");
            assert photos.get(1).location.isEmpty() : "Missing location must not exclude photos";
            SynologyClient.Image image = client.image(photos.get(0));
            assert image.mime.equals("image/jpeg") && Arrays.equals(image.bytes, JPEG);
            assert nas.sizes.contains("xl") && nas.sizes.contains("m") : "Oversized XL must fall back";
            assert nas.violations.isEmpty() : nas.violations;
        }
        try (SynologyClient badPassword = new SynologyClient(nas.link(), "wrong")) {
            try { badPassword.login(); throw new AssertionError("Wrong password accepted"); }
            catch (IOException expected) { assert expected.getMessage().contains("album password"); }
        }
        nas.redirect = true;
        try (SynologyClient redirect = new SynologyClient(nas.link(), PASSWORD)) {
            try { redirect.login(); throw new AssertionError("Followed a redirect"); }
            catch (IOException expected) { assert expected.getMessage().contains("redirect"); }
        } finally { nas.redirect = false; }
        assert nas.violations.isEmpty() : nas.violations;
    }

    static void lifecycle(Nas nas) throws Exception {
        SynologyPhotosPlugin plugin = new SynologyPhotosPlugin();
        Host host = new Host();
        Map<String, Object> config = settings(nas.link());
        plugin.start(host, settings(""));
        assert host.html.contains("Connect your album");
        plugin.configure(settings("invalid"));
        assert host.error && host.status.contains("sharing link");
        plugin.configure(config);
        await(() -> host.html.contains("data:image/jpeg"), 5000);
        assert host.status.contains("2 photos") && !host.error;
        assert host.html.contains(">2024</div>") && !host.html.contains("Amsterdam");
        Map<String, Object> withLocation = new HashMap<>(config);
        withLocation.put("showLocation", true);
        plugin.configure(withLocation);
        await(() -> host.html.contains("Amsterdam, Netherlands, 2024"), 5000);
        final int count = host.photos.get();
        Thread.sleep(1200);
        assert host.photos.get() == count : "Idle screensaver must not advance";
        plugin.onEvent("ks.screensaver.state", Collections.singletonMap("active", true));
        plugin.onEvent("ks.screensaver.view", Collections.singletonMap("view", SynologyPhotosPlugin.MODE));
        await(() -> host.photos.get() > count, 6500);
        assert host.html.contains("class=\"previous\"") : "Fade must carry the previously displayed photo";
        int incoming = host.html.indexOf("class=\"incoming\"");
        assert host.html.substring(0, incoming).contains(">Amsterdam, Netherlands, 2024</div>");
        assert host.html.substring(incoming).contains(">2025</div>") : "Each layer must keep its own caption";
        plugin.onEvent("ks.screen.state", Collections.singletonMap("on", false));
        int pausedCount = host.photos.get();
        Thread.sleep(5500);
        assert host.photos.get() == pausedCount : "Screen-off must pause downloads";
        plugin.onEvent("ks.screen.state", Collections.singletonMap("on", true));
        nas.failImages = true;
        await(() -> host.error, 6500);
        assert host.html.contains("data:image/jpeg") : "Outage must keep the last photo";
        nas.failImages = false;
        plugin.execute("refresh", Collections.emptyMap());
        await(() -> !host.error && host.html.contains("data:image/jpeg"), 5000);

        nas.brokenFirst = true;
        plugin.execute("refresh", Collections.emptyMap());
        await(() -> !host.error && host.html.contains("data:image/jpeg"), 5000);
        assert nas.lastImageId.equals("2") : "A broken first image must not starve the album";
        nas.brokenFirst = false;

        Map<String, Object> newest = new HashMap<>(config);
        newest.put("order", "Newest first");
        newest.put("transition", "None");
        newest.put("motion", "Ken Burns");
        newest.put("showYear", false);
        plugin.configure(newest);
        await(() -> !host.error && host.html.contains("data:image/jpeg"), 5000);
        assert nas.lastImageId.equals("2") : "Newest-first setting did not select the latest photo";
        assert host.html.contains("class=\"none motion\"") && !host.html.contains("class=\"previous\"");
        assert !host.html.contains("class=\"location\"") && nas.lastAdditional.equals("[\"thumbnail\"]")
            : "Disabling both options must hide the label and stop requesting address metadata";

        // A delayed response must be cancelled without publishing into a new configuration.
        nas.slowLogin = true;
        plugin.execute("refresh", Collections.emptyMap());
        assert nas.started.await(3, TimeUnit.SECONDS);
        plugin.configure(settings(""));
        nas.release.countDown();
        nas.slowLogin = false;
        Thread.sleep(1200);
        assert host.html.contains("Connect your album") : "Old request overwrote new settings";
        nas.started = new CountDownLatch(1);
        nas.release = new CountDownLatch(1);
        nas.slowLogin = true;
        plugin.configure(config);
        assert nas.started.await(3, TimeUnit.SECONDS);
        long stopStarted = System.nanoTime();
        plugin.stop();
        nas.release.countDown();
        nas.slowLogin = false;
        host.stopped = true;
        assert TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStarted) < 2800;
        Thread.sleep(1100);
        assert !host.calledAfterStop;
        assert nas.violations.isEmpty() : nas.violations;
    }

    static void videos(Nas nas) throws Exception {
        File temp = new File(System.getProperty("java.io.tmpdir"));
        List<String> before = Arrays.asList(temp.list((dir, name) -> name.startsWith("synology-video-")));
        assert SynologyClient.streamQuality(null).isEmpty();
        assert SynologyClient.streamQuality(new JSONArray()).isEmpty();
        assert SynologyClient.streamQuality(new JSONArray()
            .put(new JSONObject().put("quality", "orig_h264").put("metadata", new JSONObject().put("video_codec", "h264")))
            .put(new JSONObject().put("quality", "high").put("metadata", new JSONObject().put("video_codec", "h264")))).equals("high");
        assert SynologyClient.streamQuality(new JSONArray()
            .put(new JSONObject().put("quality", "orig_h264").put("metadata", new JSONObject().put("video_codec", "h264")))).equals("orig_h264");
        assert SynologyClient.streamQuality(new JSONArray()
            .put(new JSONObject().put("quality", "high").put("metadata", new JSONObject().put("video_codec", "hevc")))
            .put(new JSONObject().put("quality", "medium").put("metadata", new JSONObject().put("video_codec", "h264")))).equals("medium");

        try (SynologyClient client = new SynologyClient(nas.link(), PASSWORD)) {
            client.login();
            List<SynologyClient.Photo> items = client.listPhotos(true, true);
            assert nas.lastAdditional.equals("[\"thumbnail\",\"address\",\"video_convert\"]");
            assert items.size() == 101 && items.get(1).video && !items.get(100).video;
            assert items.get(1).location.equals("Amsterdam, Netherlands");
            assert SynologyPhotosPlugin.caption(items.get(1), Collections.singletonMap("showLocation", true))
                .equals("Amsterdam, Netherlands, 2024");
            assert items.get(2).year().isEmpty() : "Missing timestamps must not produce a 1970 label";
            assert items.get(1).unitId == 100 && items.get(1).streamQuality.equals("high");
            assert items.get(2).cacheKey.isEmpty() && items.get(2).streamQuality.isEmpty() : "Videos must not require a thumbnail or conversion";

            // Converted video prefers SYNO.Foto.Streaming v2 H.264 MP4 over raw original.
            SynologyClient.Video streamed = client.downloadVideo(items.get(1));
            assert streamed.source.equals("stream(high)");
            assert Arrays.equals(Files.readAllBytes(streamed.file.toPath()), Nas.STREAM_VIDEO);
            assert streamed.file.delete();

            // Older DSM without Streaming v2 falls back to Streaming v1.
            nas.failStreamV2 = true;
            try {
                SynologyClient.Video v1 = client.downloadVideo(items.get(1));
                assert Arrays.equals(Files.readAllBytes(v1.file.toPath()), Nas.STREAM_VIDEO);
                assert v1.file.delete();
            } finally { nas.failStreamV2 = false; }

            // Unavailable conversions fall back to SYNO.Foto.Download.
            nas.failStreamV2 = true;
            nas.failStreamV1 = true;
            try {
                SynologyClient.Video original = client.downloadVideo(items.get(1));
                assert original.source.equals("original");
                assert Arrays.equals(Files.readAllBytes(original.file.toPath()), Nas.VIDEO);
                assert original.file.delete();
            } finally { nas.failStreamV2 = false; nas.failStreamV1 = false; }

            // Unconverted video goes directly to SYNO.Foto.Download; JSON refusal (error 804) is rejected.
            nas.refuseDownload = true;
            try { client.video(items.get(2)); throw new AssertionError("Accepted JSON error as video"); }
            catch (IOException expected) { assert expected.getMessage().contains("804"); }
            finally { nas.refuseDownload = false; }

            nas.oversizeVideo = true;
            try { client.video(items.get(1)); throw new AssertionError("Accepted oversized video"); }
            catch (IOException expected) { assert expected.getMessage().contains("too large"); }
            finally { nas.oversizeVideo = false; }
        }

        nas.mixedPair = true;
        SynologyPhotosPlugin mixed = new SynologyPhotosPlugin();
        Host mixedHost = new Host();
        Map<String, Object> mixedSettings = settings(nas.link());
        mixedSettings.put("includeVideos", true);
        mixed.start(mixedHost, mixedSettings);
        try {
            mixed.onEvent("ks.screensaver.state", Collections.singletonMap("active", true));
            await(() -> mixedHost.photos.get() == 1, 5000);
            await(() -> mixedHost.video != null, 6500);
            mixedHost.video.finished = true;
            await(() -> mixedHost.photos.get() == 2, 5000);
            assert nas.lastImageId.equals("2") : "Photos must resume after video completion";
            assert !mixedHost.html.contains("class=\"previous\"") : "Video must not leave a stale transition photo";
        } finally { mixed.stop(); nas.mixedPair = false; }

        nas.videoOnly = true;
        SynologyPhotosPlugin plugin = new SynologyPhotosPlugin();
        Host host = new Host();
        Map<String, Object> config = settings(nas.link());
        config.put("includeVideos", true);
        config.put("showLocation", true);
        config.put("fit", PhotoLayout.BLUR.setting);
        int downloads = nas.videoDownloads.get();
        plugin.start(host, config);
        try {
            await(() -> host.video != null, 5000);
            VideoRenderer first = host.video;
            assert first.layout == PhotoLayout.BLUR : "Video renderer did not receive blurred layout setting";
            assert !host.error && host.status.contains("Video (muted)");
            assert first.file.exists() && nas.videoDownloads.get() == downloads + 1;
            first.finished = true;
            Thread.sleep(1200);
            assert host.video == first : "Idle video screensaver must not advance";
            plugin.onEvent("ks.screensaver.state", Collections.singletonMap("active", true));
            plugin.onEvent("ks.screensaver.view", Collections.singletonMap("view", SynologyPhotosPlugin.MODE));
            await(() -> host.video != first, 5000);
            assert !first.file.exists() : "Replaced videos must be deleted";
            VideoRenderer second = host.video;
            plugin.onEvent("ks.screen.state", Collections.singletonMap("on", false));
            second.finished = true;
            Thread.sleep(1200);
            assert host.video == second : "Screen-off must pause video rotation";
            plugin.onEvent("ks.screen.state", Collections.singletonMap("on", true));
            second.failureReason = "video codec produced no frames (0x0)";
            second.failed = true;
            await(() -> host.error, 5000);
            assert host.status.contains("Unable to play this video") && host.status.contains("no frames");
            assert !second.file.exists();
            plugin.execute("refresh", Collections.emptyMap());
            await(() -> host.video != second && !host.error, 5000);
            VideoRenderer third = host.video;
            config.put("includeVideos", false);
            plugin.configure(config);
            await(() -> host.error && host.status.contains("No photos"), 5000);
            assert !third.file.exists() : "Turning videos off must delete the current file";

            nas.videoOnly = false;
            plugin.configure(config);
            await(() -> !host.error && host.html.contains("data:image/jpeg"), 5000);
            assert host.status.contains("2 photos") : "Turning videos off must restore photo filtering";

            config.put("includeVideos", true);
            config.put("order", "Newest first");
            nas.videoOnly = true;
            host.nativeSupported = false;
            plugin.configure(config);
            await(() -> host.error && host.status.contains("2026.10.35"), 5000);
            host.nativeSupported = true;
            plugin.configure(config);
            await(() -> !host.error && host.video != third, 5000);
            File current = host.video.file;
            plugin.stop();
            assert !current.exists() : "Stopping must remove temporary video files";
        } finally { plugin.stop(); }
        assert new java.util.HashSet<>(before).equals(new java.util.HashSet<>(
            Arrays.asList(temp.list((dir, name) -> name.startsWith("synology-video-"))))) : "Video files leaked";
        assert nas.violations.isEmpty() : nas.violations;
    }

    static Map<String, Object> settings(String link) {
        Map<String, Object> settings = new HashMap<>();
        settings.put("albumUrl", link); settings.put("albumPassword", PASSWORD);
        settings.put("order", "Oldest first"); settings.put("intervalSeconds", 5);
        settings.put("transition", "Fade"); settings.put("motion", "None");
        settings.put("refreshMinutes", 15); settings.put("fit", "Fit whole photo");
        return settings;
    }

    static void await(BooleanSupplier condition, long timeout) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(20);
        if (!condition.getAsBoolean()) throw new AssertionError("Timed out waiting for expected state");
    }

    static final class Host implements PluginHost {
        volatile String html = "", status = "";
        volatile boolean error, stopped, calledAfterStop;
        volatile boolean nativeSupported = true;
        volatile VideoRenderer video;
        final AtomicInteger photos = new AtomicInteger();
        public void showWindow(String title, String message, String button) { throw new AssertionError("No overlay required"); }
        public void hideWindow() { }
        public void log(String message) {
            assert !message.contains(PASSWORD) && !message.contains("sharing_sid") && !message.contains("album-token") : "Secrets must not be logged";
        }
        public void subscribe(String event) { }
        public void executeCommand(String command, Map<String, Object> args, CommandCallback callback) {
            callback.onResult(true, "isScreenOn".equals(command), null);
        }
        public void publishScreensaver(String key, String title, String html) {
            if (stopped) calledAfterStop = true;
            assert html.getBytes(StandardCharsets.UTF_8).length <= 524288;
            assert !html.contains(PASSWORD) && !html.contains("sharing_sid") && !html.contains("album-token");
            this.html = html;
            if (html.contains("data:image/")) photos.incrementAndGet();
        }
        public void publishScreensaverView(String key, String title, OverlayFactory factory) {
            if (!nativeSupported) throw new UnsupportedOperationException("Older host");
            if (stopped) calledAfterStop = true;
            assert key.equals(SynologyPhotosPlugin.KEY) && title.equals("Album");
            video = (VideoRenderer) factory;
        }
        public void status(String text, boolean error) { this.status = text; this.error = error; }
        public void publishStatusTile(String key, String title, String level, String text) { assert text.length() <= 80; }
    }

    static final class Nas implements AutoCloseable {
        static final byte[] VIDEO = new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 0, 0, 0, 0, 'i', 's', 'o', 'm'};
        static final byte[] STREAM_VIDEO = new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p', 'm', 'p', '4', '2', 0, 0, 0, 0, 'm', 'p', '4', '2'};
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final ExecutorService workers = Executors.newCachedThreadPool();
        final List<String> violations = new CopyOnWriteArrayList<>();
        final List<String> sizes = new CopyOnWriteArrayList<>();
        volatile CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        volatile boolean redirect, failImages, slowLogin, brokenFirst;
        volatile boolean videoOnly, oversizeVideo, mixedPair, failStreamV2, failStreamV1, refuseDownload;
        final AtomicInteger videoDownloads = new AtomicInteger();
        volatile String lastImageId = "", lastAdditional = "";
        Nas() throws IOException {
            server.createContext("/", this::handle);
            server.setExecutor(workers);
            server.start();
        }
        String link() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/photo/mo/sharing/album-token"; }
        void handle(HttpExchange exchange) throws IOException {
            try {
                boolean isGet = "GET".equals(exchange.getRequestMethod());
                if (!isGet && !"POST".equals(exchange.getRequestMethod())) violations.add("Unexpected method");
                Map<String, String> params = isGet ? decodeQuery(exchange.getRequestURI().getRawQuery()) : decode(exchange);
                if (isGet && !"SYNO.Foto.Streaming".equals(params.get("api"))) violations.add("Unexpected GET API");
                if ("SYNO.Core.Sharing.Login".equals(params.get("api"))) {
                    assert exchange.getRequestHeaders().getFirst("X-SYNO-SHARING") == null : "Sharing header must not route the core login";
                    if (!exchange.getRequestURI().getPath().equals("/photo/webapi/entry.cgi")) violations.add("Wrong login path");
                    if (redirect) {
                        exchange.getResponseHeaders().set("Location", "http://unrelated.invalid/");
                        exchange.sendResponseHeaders(302, -1); return;
                    }
                    if (slowLogin) { started.countDown(); release.await(10, TimeUnit.SECONDS); }
                    if (!JSONObject.quote(PASSWORD).equals(params.get("password"))) {
                        send(exchange, "{\"success\":false,\"error\":{\"code\":400}}".getBytes(StandardCharsets.UTF_8)); return;
                    }
                    assert params.get("sharing_id").equals(JSONObject.quote("album-token"));
                    exchange.getResponseHeaders().add("Set-Cookie", "sharing_sid=test-session; Path=/photo; HttpOnly");
                    send(exchange, "{\"success\":true}".getBytes(StandardCharsets.UTF_8));
                    return;
                }
                if (!exchange.getRequestURI().getPath().equals("/photo/mo/sharing/webapi/entry.cgi")) violations.add("Wrong album path");
                String cookie = exchange.getRequestHeaders().getFirst("Cookie");
                if (cookie == null || !cookie.contains("sharing_sid=test-session")) violations.add("Missing session cookie");
                if (!"album-token".equals(exchange.getRequestHeaders().getFirst("X-SYNO-SHARING"))) violations.add("Missing sharing header");
                if ("SYNO.Foto.Browse.Item".equals(params.get("api"))) {
                    assert params.get("limit").equals("100");
                    lastAdditional = params.get("additional");
                    assert lastAdditional.equals("[\"thumbnail\"]")
                        || lastAdditional.equals("[\"thumbnail\",\"address\"]")
                        || lastAdditional.equals("[\"thumbnail\",\"video_convert\"]")
                        || lastAdditional.equals("[\"thumbnail\",\"address\",\"video_convert\"]");
                    assert params.get("sort_by").equals("\"takentime\"") && params.get("passphrase").equals("\"album-token\"");
                    JSONArray items = new JSONArray();
                    if (mixedPair) {
                        assert params.get("offset").equals("0");
                        items.put(photo(1)).put(video(10)).put(photo(2));
                    } else if (videoOnly) {
                        assert params.get("offset").equals("0");
                        items.put(video(10));
                    } else if (params.get("offset").equals("0")) {
                        items.put(photo(1));
                        items.put(video(10));
                        for (int i = 1; i < 99; i++) items.put(new JSONObject().put("id", i + 10).put("type", "video"));
                    } else { assert params.get("offset").equals("100"); items.put(photo(2).put("type", "live")); }
                    send(exchange, new JSONObject().put("success", true).put("data", new JSONObject().put("list", items))
                        .toString().getBytes(StandardCharsets.UTF_8));
                } else if ("SYNO.Foto.Streaming".equals(params.get("api"))) {
                    assert isGet : "Streaming must use GET";
                    assert params.get("method").equals("streaming") && params.get("quality").equals("\"high\"");
                    assert params.get("passphrase").equals("\"album-token\"") && params.get("_sharing_id").equals("album-token");
                    if ("2".equals(params.get("version"))) {
                        assert params.get("id").equals("100") && params.get("type").equals("\"unit\"") && params.get("cache_key").equals("\"cache-10\"");
                        if (failStreamV2) {
                            exchange.getResponseHeaders().set("Content-Type", "application/json");
                            send(exchange, "{\"success\":false,\"error\":{\"code\":104}}".getBytes(StandardCharsets.UTF_8));
                            return;
                        }
                    } else {
                        assert params.get("version").equals("1") && params.get("id").equals("10") && params.get("type").equals("\"item\"");
                        if (failStreamV1) { exchange.sendResponseHeaders(404, -1); return; }
                    }
                    if (oversizeVideo) exchange.sendResponseHeaders(200, (long) SynologyClient.MAX_VIDEO_BYTES + 1);
                    else {
                        exchange.getResponseHeaders().set("Content-Type", "video/mp4");
                        videoDownloads.incrementAndGet();
                        send(exchange, STREAM_VIDEO);
                    }
                } else if ("SYNO.Foto.Download".equals(params.get("api"))) {
                    assert params.get("_sharing_id").equals("album-token") && params.get("passphrase").equals("\"album-token\"");
                    assert params.get("method").equals("download") && params.get("version").equals("1");
                    if (refuseDownload) {
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        send(exchange, "{\"success\":false,\"error\":{\"code\":804}}".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    assert params.get("unit_id").equals("[100]") && params.get("cache_key").equals("\"cache-10\"");
                    if (oversizeVideo) exchange.sendResponseHeaders(200, (long) SynologyClient.MAX_VIDEO_BYTES + 1);
                    else { videoDownloads.incrementAndGet(); send(exchange, VIDEO); }
                } else if ("SYNO.Foto.Thumbnail".equals(params.get("api"))) {
                    assert params.get("_sharing_id").equals("album-token");
                    String size = new JSONArray("[" + params.get("size") + "]").getString(0);
                    sizes.add(size);
                    if (failImages || (brokenFirst && params.get("id").equals("1"))) send(exchange, "{\"success\":false}".getBytes(StandardCharsets.UTF_8));
                    else if (size.equals("xl")) send(exchange, new byte[PhotoHtml.MAX_IMAGE_BYTES + 1]);
                    else { lastImageId = params.get("id"); send(exchange, JPEG); }
                } else { violations.add("Unexpected API call"); exchange.sendResponseHeaders(400, -1); }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            } catch (AssertionError error) {
                violations.add(error.toString());
                exchange.sendResponseHeaders(500, -1);
            } finally { exchange.close(); }
        }
        JSONObject photo(int id) {
            JSONObject additional = new JSONObject().put("thumbnail", new JSONObject().put("cache_key", "cache-" + id));
            if (id == 1 || id == 10) additional.put("address", new JSONObject().put("city", "Amsterdam").put("country", "Netherlands"));
            return new JSONObject().put("id", id).put("type", "photo").put("additional", additional)
                .put("time", id == 2 ? 1_735_689_600L : 1_735_689_599L);
        }
        JSONObject video(int id) {
            JSONObject item = photo(id).put("type", "video");
            JSONObject additional = item.getJSONObject("additional");
            additional.getJSONObject("thumbnail").put("unit_id", id * 10);
            additional.put("video_convert", new JSONArray()
                .put(new JSONObject().put("quality", "high").put("metadata", new JSONObject().put("video_codec", "h264"))));
            return item;
        }
        Map<String, String> decode(HttpExchange exchange) throws IOException {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024]; int count;
            while ((count = exchange.getRequestBody().read(buffer)) != -1) body.write(buffer, 0, count);
            return decodeQuery(new String(body.toByteArray(), StandardCharsets.UTF_8));
        }
        Map<String, String> decodeQuery(String query) throws IOException {
            Map<String, String> params = new HashMap<>();
            if (query == null || query.isEmpty()) return params;
            for (String pair : query.split("&")) {
                String[] parts = pair.split("=", 2);
                params.put(URLDecoder.decode(parts[0], "UTF-8"), URLDecoder.decode(parts.length == 2 ? parts[1] : "", "UTF-8"));
            }
            return params;
        }
        void send(HttpExchange exchange, byte[] bytes) throws IOException {
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
        public void close() { release.countDown(); server.stop(0); workers.shutdownNow(); }
    }
}
