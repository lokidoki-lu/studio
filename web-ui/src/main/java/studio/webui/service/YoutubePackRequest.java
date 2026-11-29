/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package studio.webui.service;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What to make a pack from, and how: the options of Lunii Pack that make sense in STUdio. Built
 * from the JSON body of {@code POST /api/youtube/jobs}; every field is checked here.
 */
public final class YoutubePackRequest {

    public static final int MAX_LINKS = 20;
    public static final int MAX_TITLE = 100;
    public static final int MAX_DESCRIPTION = 500;
    /** A story's title, as the voice reads it. */
    public static final int MAX_STORY_TITLE = 200;
    public static final Set<Integer> BITRATES = Set.of(48, 64, 96, 128);
    public static final int DEFAULT_BITRATE = 96;
    public static final int DEFAULT_MENU_SIZE = 10;
    public static final int DEFAULT_MAX_VIDEOS = 50;
    public static final int MAX_VIDEOS = 200;

    private static final Set<String> HOSTS = Set.of("youtube.com", "www.youtube.com", "m.youtube.com",
            "music.youtube.com", "youtu.be", "www.youtu.be");
    private static final Pattern VIDEO_ID = Pattern.compile("[A-Za-z0-9_-]{11}");
    private static final Pattern DATA_URL = Pattern.compile("data:image/(png|jpeg|jpg);base64,([A-Za-z0-9+/=\\s]+)");
    /** Largest cover picture accepted. */
    public static final int MAX_COVER_BYTES = 5 * 1024 * 1024;

    public final List<String> urls;
    /** Pack title, or null: the playlist (or video) title is used. */
    public final String title;
    public final String description;
    public final String voice;
    public final String engine;
    public final boolean cleanTitles;
    public final boolean sponsorBlock;
    public final boolean seasons;
    public final boolean autoplayNext;
    public final boolean pauses;
    /** Seconds, 0 = no bound. */
    public final int minDuration;
    public final int maxDuration;
    public final int menuSize;
    public final int bitrate;
    public final int maxVideos;
    public final YoutubeImageStyle imageStyle;
    /** Only read the links and give the videos found, for the dialog's preview: no pack is made. */
    public final boolean analyseOnly;
    /**
     * The videos chosen in the preview, in order, with their (edited) titles: the links are not read
     * again. Null: everything the links hold, as before.
     */
    public final List<Chosen> videos;
    /**
     * The library file of a pack made from YouTube to update with {@link #videos}: the stories it
     * already has keep their audio, the pack keeps its identity (version + 1) and its file. Null: a
     * new pack.
     */
    public final String replace;
    /** The cover: the thumbnail of this video of the pack, or null. */
    public final String coverVideo;
    /** The cover: this picture (PNG or JPEG), or null. Neither: a mosaic of the first thumbnails. */
    public final byte[] coverImage;
    /** The type of {@link #coverImage}: "png" or "jpg". */
    public final String coverImageType;

    /** A video kept in the preview. */
    public static final class Chosen {
        public final String id;
        public final String title;
        /** Sub-menu (playlist or season), or null. */
        public final String group;
        /** Seconds, 0 when unknown. */
        public final double duration;

        Chosen(String id, String title, String group, double duration) {
            this.id = id;
            this.title = title;
            this.group = group;
            this.duration = duration;
        }
    }

    private YoutubePackRequest(List<String> urls, String title, String description, String voice, String engine,
                               boolean cleanTitles, boolean sponsorBlock, boolean seasons, boolean autoplayNext,
                               boolean pauses, int minDuration, int maxDuration, int menuSize, int bitrate, int maxVideos,
                               YoutubeImageStyle imageStyle, boolean analyseOnly, List<Chosen> videos, String replace,
                               String coverVideo, byte[] coverImage, String coverImageType) {
        this.urls = urls;
        this.title = title;
        this.description = description;
        this.voice = voice;
        this.engine = engine;
        this.cleanTitles = cleanTitles;
        this.sponsorBlock = sponsorBlock;
        this.seasons = seasons;
        this.autoplayNext = autoplayNext;
        this.pauses = pauses;
        this.minDuration = minDuration;
        this.maxDuration = maxDuration;
        this.menuSize = menuSize;
        this.bitrate = bitrate;
        this.maxVideos = maxVideos;
        this.imageStyle = imageStyle;
        this.analyseOnly = analyseOnly;
        this.videos = videos;
        this.replace = replace;
        this.coverVideo = coverVideo;
        this.coverImage = coverImage;
        this.coverImageType = coverImageType;
    }

    public static YoutubePackRequest fromJson(JsonObject body) {
        if (body == null) {
            throw invalid("Le corps de la requ\u00eate est vide");
        }
        Object rawUrls = body.getValue("urls");
        List<String> urls = new ArrayList<>();
        if (rawUrls instanceof String) {
            // One link per line, as pasted in the dialog
            for (String line : ((String) rawUrls).split("\\R")) {
                if (!line.isBlank()) {
                    urls.add(line.trim());
                }
            }
        } else if (rawUrls instanceof JsonArray) {
            for (Object o : (JsonArray) rawUrls) {
                if (!(o instanceof String)) {
                    throw invalid("urls doit contenir des cha\u00eenes");
                }
                if (!((String) o).isBlank()) {
                    urls.add(((String) o).trim());
                }
            }
        } else if (rawUrls != null) {
            throw invalid("urls doit \u00eatre une liste de liens");
        }
        if (urls.isEmpty()) {
            throw invalid("Indiquez au moins un lien YouTube");
        }
        if (urls.size() > MAX_LINKS) {
            throw invalid("Au plus " + MAX_LINKS + " liens \u00e0 la fois");
        }
        List<String> normalized = new ArrayList<>();
        for (String u : urls) {
            String n = normalizeUrl(u);
            if (!normalized.contains(n)) {
                normalized.add(n);
            }
        }

        String title = text(body, "title", MAX_TITLE);
        String description = text(body, "description", MAX_DESCRIPTION);
        String voice = text(body, "voice", 100);
        if (voice != null && !TitleVoiceService.isValidVoice(voice)) {
            throw invalid("Nom de voix invalide : " + voice);
        }
        String engine = text(body, "engine", 20);
        if (engine != null) {
            engine = engine.toLowerCase(Locale.ROOT);
            if (!TitleVoiceService.isKnownEngine(engine)) {
                throw invalid("Moteur de voix inconnu : " + engine);
            }
        }
        int minDuration = integer(body, "minDuration", 0, 0, 24 * 3600);
        int maxDuration = integer(body, "maxDuration", 0, 0, 24 * 3600);
        if (maxDuration > 0 && minDuration > maxDuration) {
            throw invalid("La dur\u00e9e minimale d\u00e9passe la dur\u00e9e maximale");
        }
        int bitrate = integer(body, "bitrate", DEFAULT_BITRATE, 0, 1000);
        if (!BITRATES.contains(bitrate)) {
            throw invalid("D\u00e9bit audio non propos\u00e9 : " + bitrate + " (48, 64, 96 ou 128)");
        }
        String style = text(body, "imageStyle", 20);
        YoutubeImageStyle imageStyle = style == null ? YoutubeImageStyle.DEFAULT
                : YoutubeImageStyle.fromId(style).orElseThrow(() -> invalid("Style d'image inconnu : " + style));
        boolean analyseOnly = bool(body, "analyseOnly", false);
        List<Chosen> videos = analyseOnly ? null : chosen(body.getValue("videos"));
        String replace = analyseOnly ? null : text(body, "replace", 255);
        // The cover chosen in the preview: {"video": id} or {"image": "data:image/png;base64,..."}
        String coverVideo = null;
        byte[] coverImage = null;
        String coverImageType = null;
        Object cover = analyseOnly ? null : body.getValue("cover");
        if (cover != null) {
            if (!(cover instanceof JsonObject)) {
                throw invalid("cover doit \u00eatre un objet");
            }
            JsonObject c = (JsonObject) cover;
            Object video = c.getValue("video");
            Object image = c.getValue("image");
            if (video != null) {
                if (!(video instanceof String) || !VIDEO_ID.matcher((String) video).matches()) {
                    throw invalid("Identifiant de vid\u00e9o invalide pour la couverture : " + video);
                }
                coverVideo = (String) video;
            } else if (image != null) {
                if (!(image instanceof String)) {
                    throw invalid("L'image de couverture doit \u00eatre une cha\u00eene");
                }
                java.util.regex.Matcher m = DATA_URL.matcher((String) image);
                if (!m.matches()) {
                    throw invalid("L'image de couverture doit \u00eatre une image PNG ou JPEG");
                }
                if (m.group(2).length() > MAX_COVER_BYTES / 3 * 4 + 4) {
                    throw invalid("L'image de couverture d\u00e9passe " + MAX_COVER_BYTES / (1024 * 1024) + " Mo");
                }
                try {
                    coverImage = java.util.Base64.getDecoder().decode(m.group(2));
                } catch (IllegalArgumentException e) {
                    throw invalid("Image de couverture illisible");
                }
                coverImageType = m.group(1).equals("png") ? "png" : "jpg";
            }
        }
        if (replace != null && videos == null) {
            throw invalid("La mise \u00e0 jour d'un pack demande la liste de ses vid\u00e9os");
        }
        return new YoutubePackRequest(List.copyOf(normalized), title, description == null ? "" : description, voice, engine,
                bool(body, "cleanTitles", true), bool(body, "sponsorBlock", true), bool(body, "seasons", true),
                bool(body, "autoplayNext", false), bool(body, "pauses", true),
                minDuration, maxDuration, integer(body, "menuSize", DEFAULT_MENU_SIZE, 0, 50), bitrate,
                integer(body, "maxVideos", DEFAULT_MAX_VIDEOS, 1, MAX_VIDEOS), imageStyle, analyseOnly, videos, replace,
                coverVideo, coverImage, coverImageType);
    }

    /** The settings, as a pack made from YouTube keeps them to be updated later. */
    public JsonObject optionsJson() {
        JsonObject o = new JsonObject()
                .put("cleanTitles", cleanTitles)
                .put("sponsorBlock", sponsorBlock)
                .put("seasons", seasons)
                .put("autoplayNext", autoplayNext)
                .put("pauses", pauses)
                .put("minDuration", minDuration)
                .put("maxDuration", maxDuration)
                .put("menuSize", menuSize)
                .put("bitrate", bitrate)
                .put("maxVideos", maxVideos)
                .put("imageStyle", imageStyle.id);
        if (voice != null) {
            o.put("voice", voice);
        }
        if (engine != null) {
            o.put("engine", engine);
        }
        return o;
    }

    /** The videos kept in the preview: an id, a title, a sub-menu. Null when none were sent. */
    private static List<Chosen> chosen(Object raw) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof JsonArray)) {
            throw invalid("videos doit \u00eatre une liste");
        }
        JsonArray array = (JsonArray) raw;
        if (array.isEmpty()) {
            throw invalid("Gardez au moins une vid\u00e9o");
        }
        if (array.size() > MAX_VIDEOS) {
            throw invalid("Au plus " + MAX_VIDEOS + " vid\u00e9os par pack");
        }
        List<Chosen> list = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        for (Object o : array) {
            if (!(o instanceof JsonObject)) {
                throw invalid("videos doit contenir des objets");
            }
            JsonObject v = (JsonObject) o;
            Object id = v.getValue("id");
            if (!(id instanceof String) || !VIDEO_ID.matcher((String) id).matches()) {
                throw invalid("Identifiant de vid\u00e9o invalide : " + id);
            }
            if (ids.contains(id)) {
                continue;
            }
            String t = text(v, "title", MAX_STORY_TITLE);
            if (t == null) {
                throw invalid("Chaque histoire doit avoir un titre");
            }
            ids.add((String) id);
            Object d = v.getValue("duration");
            double duration = d instanceof Number && ((Number) d).doubleValue() > 0 ? ((Number) d).doubleValue() : 0;
            list.add(new Chosen((String) id, t, text(v, "group", MAX_TITLE), duration));
        }
        return List.copyOf(list);
    }

    /**
     * A YouTube link as yt-dlp will receive it: http(s), a YouTube host, nothing a command line
     * could take for an option. Short links and bare video ids are accepted.
     */
    static String normalizeUrl(String raw) {
        String u = raw.trim();
        if (VIDEO_ID.matcher(u).matches()) {
            return "https://www.youtube.com/watch?v=" + u;
        }
        if (!u.toLowerCase(Locale.ROOT).startsWith("http://") && !u.toLowerCase(Locale.ROOT).startsWith("https://")) {
            u = "https://" + u;
        }
        URI uri;
        try {
            uri = new URI(u);
        } catch (URISyntaxException e) {
            throw invalid("Lien invalide : " + raw);
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!HOSTS.contains(host) || uri.getUserInfo() != null || (uri.getPort() != -1 && uri.getPort() != 443 && uri.getPort() != 80)) {
            throw invalid("Ce lien n'est pas un lien YouTube : " + raw);
        }
        if (u.chars().anyMatch(c -> c <= ' ' || c == 0x7f)) {
            throw invalid("Lien invalide : " + raw);
        }
        // A video opened from a playlist ("watch?v=…&list=…", "youtu.be/…?list=…"): the whole
        // playlist is wanted. Not a mix (RD…), endless and made for one viewer, nor the private
        // lists (watch later, liked videos)
        String list = playlistId(uri.getRawQuery());
        if (list != null && !uri.getPath().startsWith("/playlist")) {
            return "https://www.youtube.com/playlist?list=" + list;
        }
        return uri.toString();
    }

    private static final Pattern LIST_ID = Pattern.compile("[A-Za-z0-9_-]{10,64}");

    /** The playlist named by a link's query, when it is one to take in full; null otherwise. */
    static String playlistId(String query) {
        if (query == null) {
            return null;
        }
        for (String part : query.split("&")) {
            if (part.startsWith("list=")) {
                String id = part.substring("list=".length());
                if (LIST_ID.matcher(id).matches() && !id.startsWith("RD") && !id.equals("WL") && !id.equals("LL")
                        && !id.startsWith("UL")) {
                    return id;
                }
            }
        }
        return null;
    }

    /** Whether the link names a playlist page (and not a video that happens to be in one). */
    public static boolean isPlaylistPage(String url) {
        return url.contains("/playlist") || (url.contains("list=") && !url.contains("v=") && !url.contains("youtu.be/"));
    }

    private static String text(JsonObject body, String field, int max) {
        Object v = body.getValue(field);
        if (v == null) {
            return null;
        }
        if (!(v instanceof String)) {
            throw invalid(field + " doit \u00eatre une cha\u00eene");
        }
        String s = ((String) v).replaceAll("[\\p{Cntrl}]", " ").replaceAll(" {2,}", " ").trim();
        if (s.isEmpty()) {
            return null;
        }
        if (s.codePointCount(0, s.length()) > max) {
            throw invalid(field + " d\u00e9passe " + max + " caract\u00e8res");
        }
        return s;
    }

    private static boolean bool(JsonObject body, String field, boolean def) {
        Object v = body.getValue(field);
        if (v == null) {
            return def;
        }
        if (!(v instanceof Boolean)) {
            throw invalid(field + " doit \u00eatre vrai ou faux");
        }
        return (Boolean) v;
    }

    private static int integer(JsonObject body, String field, int def, int min, int max) {
        Object v = body.getValue(field);
        if (v == null) {
            return def;
        }
        if (!(v instanceof Number) || ((Number) v).doubleValue() != Math.rint(((Number) v).doubleValue())) {
            throw invalid(field + " doit \u00eatre un nombre entier");
        }
        long n = ((Number) v).longValue();
        if (n < min || n > max) {
            throw invalid(field + " doit \u00eatre entre " + min + " et " + max);
        }
        return (int) n;
    }

    private static YoutubePackException invalid(String message) {
        return new YoutubePackException(YoutubePackException.Code.INVALID_REQUEST, message);
    }
}
