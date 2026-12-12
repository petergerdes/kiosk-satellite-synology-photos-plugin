// SPDX-License-Identifier: GPL-3.0-only
package io.github.petergerdes.kiosk.synology;

import android.util.Base64;
import java.util.Collections;
import java.util.Map;

/** Embed both sides of a transition within KS's 512 KiB document limit. */
final class PhotoHtml {
    static final int MAX_IMAGE_BYTES = 380_000;
    static final int TRANSITION_IMAGE_BYTES = 300_000;

    static int imageBudget(Map<String, Object> settings) {
        return "None".equals(settings.get("transition")) ? MAX_IMAGE_BYTES : TRANSITION_IMAGE_BYTES;
    }

    static String photo(byte[] bytes, String mime, boolean fill) {
        return photo(null, new SynologyClient.Image(bytes, mime),
            Collections.singletonMap("fit", fill ? "Fill screen" : "Fit whole photo"));
    }

    static String photo(SynologyClient.Image previous, SynologyClient.Image image, Map<String, Object> settings) {
        return photo(previous, image, settings, "", "");
    }

    static String photo(SynologyClient.Image previous, SynologyClient.Image image, Map<String, Object> settings,
            String previousLocation, String location) {
        String transition = "Slide".equals(settings.get("transition")) ? "slide"
            : "None".equals(settings.get("transition")) ? "none" : "fade";
        if ((long) image.bytes.length + (previous == null || "none".equals(transition) ? 0 : previous.bytes.length)
                > MAX_IMAGE_BYTES) throw new IllegalArgumentException("Photos exceed renderer budget");
        PhotoLayout layout = PhotoLayout.fromSettings(settings);
        boolean blur = layout == PhotoLayout.BLUR;
        boolean motion = "Ken Burns".equals(settings.get("motion"));
        double duration = number(settings.get("transitionSeconds"), 1, 0.2, 3);
        double interval = number(settings.get("intervalSeconds"), 30, 5, 300);
        String outgoing = previous == null || "none".equals(transition) ? ""
            : "<div class=\"previous\" aria-hidden=\"true\">" + layer(previous, "", blur, previousLocation, settings) + "</div>";
        String body = "<main class=\"" + transition + (motion ? " motion" : "") + (blur ? " blur" : "")
            + "\" style=\"--transition:" + duration + "s;--interval:" + interval + "s\">" + outgoing
            + "<div class=\"incoming\">" + layer(image, "current", blur, location, settings) + "</div></main>"
            + "<script>"
            + (blur ? "const bgs=document.querySelectorAll('.bg');"
                + "for(let i=0;i<bgs.length;i++)bgs[i].src=bgs[i].nextElementSibling.src;" : "")
            + "const images=document.querySelectorAll('img');"
            + "function start(){for(let i=0;i<images.length;i++)if(!images[i].complete||!images[i].naturalWidth)return;"
            + "document.querySelector('main').classList.add('ready')}"
            + "for(let i=0;i<images.length;i++)images[i].addEventListener('load',start,{once:true});start();</script>";
        return document(body, layout);
    }

    private static String layer(SynologyClient.Image image, String id, boolean blur,
            String location, Map<String, Object> settings) {
        return (blur ? "<img class=\"bg\" aria-hidden=\"true\" alt=\"\">" : "")
            + img(image, id) + location(location, settings);
    }

    private static String img(SynologyClient.Image image, String id) {
        if (image.bytes.length > MAX_IMAGE_BYTES) throw new IllegalArgumentException("Photo exceeds renderer budget");
        if (!image.mime.matches("image/(jpeg|png|webp)")) throw new IllegalArgumentException("Unsupported image type");
        return "<img" + (id.isEmpty() ? "" : " id=\"" + id + "\"") + " class=\"fg\" alt=\"Album photo\" src=\"data:"
            + image.mime + ";base64," + Base64.encodeToString(image.bytes, Base64.NO_WRAP) + "\">";
    }

    private static double number(Object value, double fallback, double min, double max) {
        double number = value instanceof Number ? ((Number) value).doubleValue() : fallback;
        return Double.isFinite(number) ? Math.max(min, Math.min(max, number)) : fallback;
    }

    static String message(String text) {
        return document("<p>" + escape(text) + "</p>", PhotoLayout.FIT);
    }

    private static String location(String text, Map<String, Object> settings) {
        return Boolean.TRUE.equals(settings.get("showLocation")) && !text.trim().isEmpty()
            ? "<div class=\"location\" dir=\"auto\">" + escape(text) + "</div>" : "";
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String document(String body, PhotoLayout layout) {
        boolean fill = layout == PhotoLayout.FILL;
        boolean blur = layout == PhotoLayout.BLUR;
        return "<!doctype html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
            + "<style>html,body{margin:0;width:100%;height:100%;overflow:hidden;background:#000;color:#ddd}"
            + "body{display:flex;align-items:center;justify-content:center;font:20px sans-serif;text-align:center}"
            + "main{position:relative;width:100%;height:100%;overflow:hidden}"
            + ".previous,.incoming{position:absolute;top:0;left:0;width:100%;height:100%;background:#000;overflow:hidden}"
            + ".previous{z-index:0}.incoming{z-index:1;opacity:0}.ready .incoming{opacity:1}"
            + (blur ? ".bg{position:absolute;top:-10%;left:-10%;width:120%;height:120%;object-fit:cover;"
                + "-webkit-filter:blur(28px) brightness(.6);filter:blur(28px) brightness(.6);pointer-events:none}" : "")
            + ".fg{position:relative;display:block;width:100%;height:100%;object-fit:" + (fill ? "cover" : "contain") + "}"
            + ".location{position:absolute;z-index:1;left:24px;right:24px;bottom:24px;text-align:left;color:#fff;"
            + "font:italic 28px/1.3 Georgia,'Times New Roman',serif;text-shadow:0 2px 4px #000,0 0 12px #000;"
            + "overflow-wrap:break-word;pointer-events:none}"
            + "@media(max-width:600px){.location{left:16px;right:16px;bottom:16px;font-size:22px}}"
            + ".ready.fade .incoming{animation:fade-in var(--transition) ease-in-out both}"
            + ".ready.slide .incoming{animation:slide-in var(--transition) ease-in-out both}"
            + ".ready.motion .incoming .fg{animation:ken-burns var(--interval) linear both}"
            + ".motion .previous .fg{transform:scale(1.12) translate(1%,-1%)}"
            + "@keyframes fade-in{from{opacity:0}to{opacity:1}}"
            + "@keyframes slide-in{from{transform:translateX(100%)}to{transform:translateX(0)}}"
            + "@keyframes ken-burns{from{transform:scale(1.02) translate(-1%,1%)}to{transform:scale(1.12) translate(1%,-1%)}}"
            + "@media(prefers-reduced-motion:reduce){.ready .incoming,.ready.motion .incoming .fg{animation:none}"
            + ".motion .previous .fg{transform:none}}"
            + "p{padding:24px;max-width:36em}</style></head><body>" + body + "</body></html>";
    }
}
