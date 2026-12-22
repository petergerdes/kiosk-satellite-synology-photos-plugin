// SPDX-License-Identifier: GPL-3.0-only
package io.github.petergerdes.kiosk.synology;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.InterruptedIOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.SocketTimeoutException;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.GregorianCalendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Read-only shared-album API. Each instance owns its cookies and cancellable connection. */
final class SynologyClient implements AutoCloseable {
    static final int PAGE_SIZE = 100;
    static final int MAX_ITEMS = 50_000;
    static final int MAX_VIDEO_BYTES = 256 * 1024 * 1024;
    private static final int API_TIMEOUT_MS = 2000;
    private static final int VIDEO_CONNECT_TIMEOUT_MS = 5000;
    private static final int VIDEO_READ_TIMEOUT_MS = 15_000;
    final URI loginEndpoint;
    final URI albumEndpoint;
    final String sharingId;
    private final String password;
    private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER);
    private volatile boolean closed;
    private HttpURLConnection connection;

    SynologyClient(String link, String password) {
        URI uri;
        try { uri = URI.create(link.trim()); }
        catch (IllegalArgumentException error) { throw new IllegalArgumentException("Paste a complete Synology Photos album sharing link."); }
        if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Use an http:// or https:// sharing link without embedded account credentials.");
        }
        Matcher path = Pattern.compile("^(.*?)(?:/mo)?/sharing/([A-Za-z0-9_-]{1,128})/?$").matcher(uri.getRawPath());
        if (!path.matches()) {
            throw new IllegalArgumentException("Use the full album link ending in /sharing/… . Open shortened or QuickConnect links in a browser first.");
        }
        sharingId = path.group(2);
        String origin = uri.getScheme() + "://" + uri.getRawAuthority();
        loginEndpoint = URI.create(origin + path.group(1) + "/webapi/entry.cgi");
        albumEndpoint = URI.create(origin + uri.getRawPath().replaceFirst("/" + sharingId + "/?$", "/webapi/entry.cgi"));
        this.password = password;
    }

    void login() throws IOException {
        cookies.getCookieStore().removeAll();
        api(loginEndpoint, params("SYNO.Core.Sharing.Login", "login", "1",
            "sharing_id", sharingId, "password", password));
    }

    List<Photo> listPhotos() throws IOException {
        return listPhotos(false);
    }

    List<Photo> listPhotos(boolean includeLocation) throws IOException {
        return listPhotos(includeLocation, false);
    }

    List<Photo> listPhotos(boolean includeLocation, boolean includeVideos) throws IOException {
        List<Photo> photos = new ArrayList<>();
        StringBuilder fields = new StringBuilder("[\"thumbnail\"");
        if (includeLocation) fields.append(",\"address\"");
        if (includeVideos) fields.append(",\"video_convert\"");
        fields.append(']');
        String additionalFields = fields.toString();
        for (int offset = 0; offset < MAX_ITEMS; offset += PAGE_SIZE) {
            JSONObject data = api(albumEndpoint, params("SYNO.Foto.Browse.Item", "list", "1",
                "offset", String.valueOf(offset), "limit", String.valueOf(PAGE_SIZE),
                "additional", additionalFields,
                "sort_by", "takentime", "sort_direction", "asc",
                "passphrase", sharingId));
            try {
                JSONArray items = data.getJSONArray("list");
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.getJSONObject(i);
                    boolean video = "video".equals(item.optString("type"));
                    if (!(video && includeVideos) && !"photo".equals(item.optString("type")) && !"live".equals(item.optString("type"))) continue;
                    JSONObject additional = item.optJSONObject("additional");
                    JSONObject thumbnail = additional == null ? null : additional.optJSONObject("thumbnail");
                    long id = item.getLong("id");
                    long unitId = thumbnail != null && thumbnail.has("unit_id") ? thumbnail.optLong("unit_id", id) : id;
                    String cacheKey = thumbnail == null ? "" : thumbnail.optString("cache_key");
                    if (video || !cacheKey.isEmpty()) {
                        String quality = video && additional != null ? streamQuality(additional.optJSONArray("video_convert")) : "";
                        photos.add(new Photo(id, unitId, cacheKey, item.optLong("time", 0),
                            includeLocation && additional != null ? location(additional.optJSONObject("address")) : "", video, quality));
                    }
                }
                if (items.length() < PAGE_SIZE) return photos;
            } catch (JSONException error) { throw new IOException("Unexpected Synology Photos album response. Check your Photos version."); }
        }
        throw new IOException("This album exceeds 50,000 items. Use a smaller screensaver album.");
    }

    static String streamQuality(JSONArray conversions) {
        if (conversions == null) return "";
        // Prefer Synology's 720p H.264 MP4 stream so iPhone HEVC/10-bit HDR originals play on Echo Shows and older Android devices.
        String[] preference = {"high", "orig_h264", "medium", "low", "mobile"};
        int best = preference.length;
        for (int i = 0; i < conversions.length(); i++) {
            JSONObject conversion = conversions.optJSONObject(i);
            if (conversion == null) continue;
            String quality = conversion.optString("quality");
            JSONObject metadata = conversion.optJSONObject("metadata");
            String codec = metadata == null ? "" : metadata.optString("video_codec");
            if (!codec.isEmpty() && !"h264".equalsIgnoreCase(codec) && !"avc".equalsIgnoreCase(codec)) continue;
            for (int p = 0; p < best; p++) {
                if (preference[p].equals(quality)) { best = p; break; }
            }
        }
        return best < preference.length ? preference[best] : "";
    }

    static String location(JSONObject address) {
        if (address == null) return "";
        String place = "";
        for (String key : new String[]{"city", "town", "village", "county", "state"}) {
            Object value = address.opt(key);
            if (value instanceof String && !((String) value).trim().isEmpty()) {
                place = ((String) value).trim();
                break;
            }
        }
        Object value = address.opt("country");
        String country = value instanceof String ? ((String) value).trim() : "";
        String label = place.isEmpty() ? country : country.isEmpty() || place.equalsIgnoreCase(country)
            ? place : place + ", " + country;
        return label.length() > 200 ? label.substring(0, 199) + "…" : label;
    }

    Image image(Photo photo) throws IOException {
        return image(photo, PhotoHtml.MAX_IMAGE_BYTES);
    }

    Image image(Photo photo, int budget) throws IOException {
        IOException last = null;
        for (String size : new String[]{"xl", "m", "sm"}) {
            try {
                byte[] bytes = request(albumEndpoint, params("SYNO.Foto.Thumbnail", "get", "2",
                    "id", String.valueOf(photo.id), "cache_key", photo.cacheKey,
                    "type", "unit", "size", size, "_sharing_id", sharingId), 8 * 1024 * 1024);
                String mime = imageMime(bytes);
                if (mime != null) return PhotoEncoder.fit(bytes, mime, budget);
                throw new IOException("Synology did not return a supported photo thumbnail. Check album access and thumbnail generation.");
            } catch (InterruptedIOException error) { throw error; }
            catch (IOException error) { last = error; }
        }
        throw last;
    }

    static String imageMime(byte[] bytes) {
        if (bytes.length >= 3 && (bytes[0] & 255) == 255 && (bytes[1] & 255) == 216 && (bytes[2] & 255) == 255) return "image/jpeg";
        if (bytes.length >= 8 && bytes[0] == (byte) 137 && bytes[1] == 80 && bytes[2] == 78 && bytes[3] == 71
                && bytes[4] == 13 && bytes[5] == 10 && bytes[6] == 26 && bytes[7] == 10) return "image/png";
        if (bytes.length >= 12 && new String(bytes, 0, 4, StandardCharsets.US_ASCII).equals("RIFF")
                && new String(bytes, 8, 4, StandardCharsets.US_ASCII).equals("WEBP")) return "image/webp";
        return null;
    }

    File video(Photo photo) throws IOException {
        return downloadVideo(photo).file;
    }

    Video downloadVideo(Photo photo) throws IOException {
        if (!photo.streamQuality.isEmpty()) {
            try {
                Map<String, String> v2 = params("SYNO.Foto.Streaming", "streaming", "2",
                    "id", String.valueOf(photo.unitId), "type", "unit", "quality", photo.streamQuality,
                    "passphrase", sharingId, "_sharing_id", sharingId);
                if (!photo.cacheKey.isEmpty()) v2.put("cache_key", JSONObject.quote(photo.cacheKey));
                return new Video(fetchMediaFile("GET", v2, ".mp4"), "stream(" + photo.streamQuality + ")");
            } catch (InterruptedIOException error) { throw error; }
            catch (IOException error) {
                if (error.getMessage() != null && error.getMessage().contains("too large")) throw error;
            }
            try {
                Map<String, String> v1 = params("SYNO.Foto.Streaming", "streaming", "1",
                    "id", String.valueOf(photo.id), "type", "item", "quality", photo.streamQuality,
                    "passphrase", sharingId, "_sharing_id", sharingId);
                return new Video(fetchMediaFile("GET", v1, ".mp4"), "stream(" + photo.streamQuality + ")");
            } catch (InterruptedIOException error) { throw error; }
            catch (IOException error) {
                if (error.getMessage() != null && error.getMessage().contains("too large")) throw error;
            }
        }
        Map<String, String> download = params("SYNO.Foto.Download", "download", "1",
            "unit_id", "[" + photo.unitId + "]", "cache_key", photo.cacheKey,
            "passphrase", sharingId, "_sharing_id", sharingId);
        return new Video(fetchMediaFile("POST", download, ".media"), "original");
    }

    private File fetchMediaFile(String httpMethod, Map<String, String> params, String suffix) throws IOException {
        File file = File.createTempFile("synology-video-", suffix);
        try {
            try (OutputStream out = new FileOutputStream(file)) {
                request(httpMethod, albumEndpoint, params, MAX_VIDEO_BYTES, VIDEO_CONNECT_TIMEOUT_MS, VIDEO_READ_TIMEOUT_MS, true, out);
            }
            return file;
        } catch (IOException | RuntimeException error) {
            file.delete();
            throw error;
        }
    }

    private JSONObject api(URI endpoint, Map<String, String> params) throws IOException {
        byte[] bytes = request(endpoint, params, 2 * 1024 * 1024);
        try {
            JSONObject response = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            if (!response.optBoolean("success")) {
                JSONObject error = response.optJSONObject("error");
                int code = error == null ? -1 : error.optInt("code", -1);
                throw new IOException("Synology API error " + code + ". Check the album password, link expiry and sharing permission (anyone with the link).");
            }
            return response.optJSONObject("data") == null ? new JSONObject() : response.getJSONObject("data");
        } catch (JSONException error) { throw new IOException("The NAS returned a web page or invalid JSON. Use a direct Photos URL and check reverse-proxy routing."); }
    }

    private byte[] request(URI endpoint, Map<String, String> params, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        request("POST", endpoint, params, limit, API_TIMEOUT_MS, API_TIMEOUT_MS, false, out);
        return out.toByteArray();
    }

    private void request(String httpMethod, URI endpoint, Map<String, String> params, int limit,
            int connectTimeoutMs, int readTimeoutMs, boolean media, OutputStream output) throws IOException {
        String encoded = form(params);
        URI target = "GET".equals(httpMethod) ? URI.create(endpoint.toString() + "?" + encoded) : endpoint;
        HttpURLConnection current = (HttpURLConnection) target.toURL().openConnection();
        synchronized (this) {
            if (closed || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Connection cancelled");
            connection = current;
        }
        try {
            current.setConnectTimeout(connectTimeoutMs);
            current.setReadTimeout(readTimeoutMs);
            current.setInstanceFollowRedirects(false);
            current.setRequestMethod(httpMethod);
            if (!"SYNO.Core.Sharing.Login".equals(params.get("api"))) current.setRequestProperty("X-SYNO-SHARING", sharingId);
            for (Map.Entry<String, List<String>> header : cookies.get(endpoint, Collections.emptyMap()).entrySet()) {
                for (String value : header.getValue()) current.addRequestProperty(header.getKey(), value);
            }
            if ("POST".equals(httpMethod)) {
                current.setDoOutput(true);
                current.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
                byte[] body = encoded.getBytes(StandardCharsets.UTF_8);
                current.setFixedLengthStreamingMode(body.length);
                try (java.io.OutputStream out = current.getOutputStream()) { out.write(body); }
            }
            int code = current.getResponseCode();
            if (code >= 300 && code < 400) throw new IOException("The NAS redirects this URL. Paste the final direct Synology Photos sharing link; redirects are not followed.");
            if (code != 200) throw new IOException("NAS returned HTTP " + code + ". Check the address, sharing access and reverse proxy.");
            cookies.put(endpoint, current.getHeaderFields());
            if (current.getContentLengthLong() > limit) throw new IOException("NAS media or API response is too large.");
            String contentType = current.getContentType();
            boolean rejectedType = media && isTextOrJsonContentType(contentType);
            try (InputStream in = current.getInputStream()) {
                if (rejectedType) throw mediaError(readSample(in));
                byte[] buffer = new byte[8192];
                int length, total = 0;
                while ((length = in.read(buffer)) != -1) {
                    if (closed || Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Connection cancelled");
                    if (media && total == 0 && looksLikeJsonOrHtml(buffer, length)) {
                        throw mediaError(readSample(buffer, length, in));
                    }
                    if (total + length > limit) throw new IOException("NAS media or API response is too large.");
                    output.write(buffer, 0, length);
                    total += length;
                }
                if (total == 0) throw new IOException("The NAS returned empty media or API data.");
            }
        } catch (SSLException error) {
            throw new IOException("HTTPS certificate could not be verified. Use a trusted certificate matching the NAS hostname.");
        } catch (UnknownHostException error) {
            throw new IOException("The kiosk cannot resolve the NAS hostname. Check DNS or use its local address.");
        } catch (SocketTimeoutException error) {
            throw new IOException("The NAS request timed out. Check Wi-Fi, the address and NAS availability.");
        } catch (ConnectException error) {
            throw new IOException("The kiosk cannot connect to the NAS. Check the address, port and firewall.");
        } finally {
            synchronized (this) { if (connection == current) connection = null; }
            current.disconnect();
        }
    }

    private static boolean isTextOrJsonContentType(String contentType) {
        if (contentType == null) return false;
        String lower = contentType.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("json") || lower.contains("html") || lower.startsWith("text/");
    }

    private static boolean looksLikeJsonOrHtml(byte[] buffer, int length) {
        for (int i = 0; i < length; i++) {
            byte b = buffer[i];
            if (b == ' ' || b == '\t' || b == '\r' || b == '\n') continue;
            return b == '{' || b == '<';
        }
        return false;
    }

    private static byte[] readSample(InputStream in) throws IOException {
        return readSample(new byte[0], 0, in);
    }

    private static byte[] readSample(byte[] prefix, int prefixLength, InputStream in) throws IOException {
        ByteArrayOutputStream sample = new ByteArrayOutputStream();
        int cap = 4096;
        if (prefixLength > 0) sample.write(prefix, 0, Math.min(prefixLength, cap));
        byte[] buf = new byte[1024];
        int n;
        while (sample.size() < cap && (n = in.read(buf, 0, Math.min(buf.length, cap - sample.size()))) != -1) {
            sample.write(buf, 0, n);
        }
        return sample.toByteArray();
    }

    private static IOException mediaError(byte[] sample) {
        try {
            JSONObject response = new JSONObject(new String(sample, StandardCharsets.UTF_8));
            if (!response.optBoolean("success")) {
                JSONObject error = response.optJSONObject("error");
                int code = error == null ? -1 : error.optInt("code", -1);
                if (code == 804) {
                    return new IOException("Synology refused video download (error 804). Allow downloads in the album sharing settings or wait for video conversion.");
                }
                return new IOException("Synology API error " + code + " while fetching video. Check sharing access and video conversion.");
            }
        } catch (JSONException ignoredError) { }
        return new IOException("The NAS returned an error page instead of video data. Check sharing access and reverse-proxy routing.");
    }

    private static Map<String, String> params(String api, String method, String version, String... pairs) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("api", api); params.put("method", method); params.put("version", version);
        // Synology's JSON request format still travels as form fields. Routing keys
        // stay plain; API string arguments must be JSON string literals.
        for (int i = 0; i < pairs.length; i += 2) {
            String key = pairs[i];
            String value = pairs[i + 1];
            boolean literal = key.equals("additional") || key.equals("offset") || key.equals("limit")
                || key.equals("id") || key.equals("unit_id") || key.equals("_sharing_id");
            params.put(key, literal ? value : JSONObject.quote(value));
        }
        return params;
    }

    private static String form(Map<String, String> params) throws IOException {
        StringBuilder body = new StringBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (body.length() > 0) body.append('&');
            body.append(URLEncoder.encode(entry.getKey(), "UTF-8")).append('=')
                .append(URLEncoder.encode(entry.getValue(), "UTF-8"));
        }
        return body.toString();
    }

    @Override public synchronized void close() {
        closed = true;
        if (connection != null) connection.disconnect();
    }

    static final class Photo {
        final long id;
        final long unitId;
        final String cacheKey;
        final long takenTime;
        final String location;
        final boolean video;
        final String streamQuality;
        Photo(long id, String cacheKey) { this(id, cacheKey, ""); }
        Photo(long id, String cacheKey, String location) {
            this(id, cacheKey, location, false);
        }
        Photo(long id, String cacheKey, String location, boolean video) {
            this(id, id, cacheKey, 0, location, video, "");
        }
        Photo(long id, long unitId, String cacheKey, long takenTime, String location, boolean video, String streamQuality) {
            this.id = id; this.unitId = unitId; this.cacheKey = cacheKey;
            this.takenTime = takenTime;
            this.location = location; this.video = video; this.streamQuality = streamQuality == null ? "" : streamQuality;
        }

        String year() {
            // Synology encodes local capture time as UTC seconds. Keep the NAS date across time zones.
            if (takenTime == 0) return "";
            GregorianCalendar date = new GregorianCalendar(TimeZone.getTimeZone("UTC"));
            date.setTimeInMillis(TimeUnit.SECONDS.toMillis(takenTime));
            int year = date.get(GregorianCalendar.YEAR);
            if (date.get(GregorianCalendar.ERA) != GregorianCalendar.AD || year < 1000 || year > 9999) return "";
            return Integer.toString(year);
        }
    }

    static final class Video {
        final File file;
        final String source;
        Video(File file, String source) { this.file = file; this.source = source; }
    }

    static final class Image {
        final byte[] bytes;
        final String mime;
        final int width, height;
        Image(byte[] bytes, String mime) { this(bytes, mime, 0, 0); }
        Image(byte[] bytes, String mime, int width, int height) {
            this.bytes = bytes; this.mime = mime; this.width = width; this.height = height;
        }
    }
}
