/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package studio.webui.service;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.ZipFile;
import studio.core.v1.reader.archive.ArchiveStoryPackReader;
import studio.core.v1.reader.fs.FsStoryPackReader;
import studio.core.v1.utils.StreamingPackConversion;
import studio.driver.StoryTellerException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Makes a ZIP entering the library one that the rest of STUdio reads: {@code story.json} at the
 * root, sounds and images in formats the converters know.
 *
 * <p>Everything else (listing, preview, editor, space estimate, conversions) assumes that layout. A
 * ZIP without it used to be stored all the same and never appear. It is now put in that layout when
 * it can be (story in a sub-folder, pack in the Lunii's own format, M4A sounds...), and refused with
 * the reason otherwise. A ZIP that already is right is left untouched, byte for byte.
 */
class ArchiveImport {

    private static final Logger LOGGER = LoggerFactory.getLogger(ArchiveImport.class);

    private static final String STORY = "story.json";
    private static final String ASSETS = "assets/";
    private static final Gson GSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();

    private static final Set<String> AUDIO_EXTENSIONS = Set.of("wav", "mp3", "ogg", "oga");
    private static final Set<String> IMAGE_EXTENSIONS = Set.of("bmp", "png", "jpg", "jpeg");
    private static final Pattern PACK_IN_ZIP = Pattern.compile("(?i).*\\.(zip|7z|rar|pack|pk)");

    private static final Pattern FULL_ID = Pattern.compile(
            "(?i)(?<![0-9a-f])([0-9a-f]{8})-?([0-9a-f]{4})-?([0-9a-f]{4})-?([0-9a-f]{4})-?([0-9a-f]{12})(?![0-9a-f])");
    private static final Pattern SHORT_ID = Pattern.compile("[0-9A-Fa-f]{8}");
    private static final Pattern FS_ASSET = Pattern.compile("(?i)([rs]f/[a-z0-9_-]+/[a-z0-9_-]+)(?:\\.(?:bmp|mp3))?");

    /** Whether a pack in the Lunii's format may enter the library, asked before anything is converted. */
    interface LuniiPackGuard {
        /** Why the pack of this UUID is refused, if it is. */
        Optional<String> refusal(String uuid);
    }

    private final MediaTranscoder transcoder;
    private final LuniiPackGuard guard;
    private final long maxEntryBytes;
    private final long maxTotalBytes;

    ArchiveImport(MediaTranscoder transcoder, LuniiPackGuard guard) {
        this(transcoder, guard, ArchiveStoryPackReader.DEFAULT_MAX_ENTRY_BYTES, ArchiveStoryPackReader.DEFAULT_MAX_TOTAL_BYTES);
    }

    ArchiveImport(MediaTranscoder transcoder, LuniiPackGuard guard, long maxEntryBytes, long maxTotalBytes) {
        this.transcoder = transcoder;
        this.guard = guard;
        this.maxEntryBytes = maxEntryBytes;
        this.maxTotalBytes = maxTotalBytes;
    }

    /**
     * The archive to store for {@code zip}: {@code zip} itself when nothing has to change, otherwise
     * a new file in {@code work}.
     *
     * @param name              the file name the user sees
     * @param homemadeConfirmed whether the user said that a pack in the Lunii's format is their creation
     * @throws StoryTellerException when it cannot be used, with a message for the user
     */
    Path normalise(Path zip, String name, boolean homemadeConfirmed, Path work) throws IOException {
        Path result = zip;
        try (ZipFile z = open(zip, name)) {
            if (z == null) {
                return zip;
            }
            Map<String, ZipArchiveEntry> files = files(z);
            for (ZipArchiveEntry entry : files.values()) {
                if (entry.getGeneralPurposeBit().usesEncryption()) {
                    throw refused("« " + name + " » est protégé par un mot de passe : décompressez-le, puis refaites un ZIP sans mot de passe.");
                }
            }
            if (files.keySet().stream().noneMatch(STORY::equalsIgnoreCase)) {
                List<String> folders = foldersOf(files, STORY);
                if (folders.size() == 1) {
                    LOGGER.info("The story of " + name + " is in the folder " + folders.get(0) + ": moving it to the root");
                    result = work.resolve("racine.zip");
                    withoutPrefix(files, z, folders.get(0), result);
                } else if (folders.size() > 1) {
                    throw refused("« " + name + " » contient " + folders.size() + " packs : décompressez-le et ajoutez-les un par un.");
                } else {
                    result = work.resolve("lunii.zip");
                    fromLuniiFormat(files, z, name, homemadeConfirmed, work, result);
                }
            }
        }
        requireReadable(result, name);
        return withReadableMedia(result, work);
    }

    /** Null when only the streaming reader can read the archive (it is then kept as it is). */
    private static ZipFile open(Path zip, String name) {
        try {
            return ZipFile.builder().setPath(zip).get();
        } catch (IOException e) {
            LOGGER.warn("Unreadable central directory in " + name + ": " + e.getMessage());
            requireReadable(zip, name);
            return null;
        }
    }

    private static void requireReadable(Path zip, String name) {
        boolean story;
        try {
            story = new ArchiveStoryPackReader().readMetadata(zip) != null;
        } catch (IOException | RuntimeException e) {
            LOGGER.error("Unreadable archive: " + name, e);
            throw refused("« " + name + " » ne peut pas être lu : le ZIP est incomplet, ou son fichier story.json est abîmé.");
        }
        if (!story) {
            throw refused("« " + name + " » n'est pas un ZIP lisible, ou ne contient pas d'histoire (fichier story.json introuvable).");
        }
    }

    /** The files of the archive by normalised name, in physical order: the last one of a name wins. */
    private static Map<String, ZipArchiveEntry> files(ZipFile z) {
        Map<String, ZipArchiveEntry> files = new LinkedHashMap<>();
        for (ZipArchiveEntry entry : Collections.list(z.getEntriesInPhysicalOrder())) {
            String name = ArchiveStoryPackReader.normalizeEntryName(entry.getName());
            // __MACOSX/ and ._x: what macOS adds beside each file
            if (!entry.isDirectory() && !name.endsWith("/") && !name.startsWith("__MACOSX/")
                    && !name.substring(name.lastIndexOf('/') + 1).startsWith("._")) {
                files.remove(name);
                files.put(name, entry);
            }
        }
        return files;
    }

    /** The folders ("a/b/") holding a file named {@code file}. */
    private static List<String> foldersOf(Map<String, ZipArchiveEntry> files, String file) {
        List<String> folders = new ArrayList<>();
        for (String name : files.keySet()) {
            int slash = name.lastIndexOf('/');
            if (slash >= 0 && name.substring(slash + 1).equalsIgnoreCase(file)) {
                folders.add(name.substring(0, slash + 1));
            }
        }
        return folders;
    }

    private static void withoutPrefix(Map<String, ZipArchiveEntry> files, ZipFile z, String prefix, Path target) throws IOException {
        try (ZipArchiveOutputStream out = new ZipArchiveOutputStream(target)) {
            for (Map.Entry<String, ZipArchiveEntry> file : files.entrySet()) {
                if (file.getKey().startsWith(prefix)) {
                    copyRaw(z, file.getValue(), file.getKey().substring(prefix.length()), out);
                }
            }
        }
    }

    /** Copies an entry under another name, as it is compressed. */
    private static void copyRaw(ZipFile z, ZipArchiveEntry source, String name, ZipArchiveOutputStream out) throws IOException {
        ZipArchiveEntry entry = new ZipArchiveEntry(name);
        entry.setMethod(source.getMethod());
        entry.setSize(source.getSize());
        entry.setCompressedSize(source.getCompressedSize());
        entry.setCrc(source.getCrc());
        entry.setTime(source.getTime());
        try (InputStream raw = z.getRawInputStream(source)) {
            out.addRawArchiveEntry(entry, raw);
        }
    }

    // ---------------------------------------------------------------- packs in the Lunii's format

    /**
     * Converts a ZIP holding a pack as the Lunii stores it (ni, li, ri, si, rf/, sf/), or as Lunii Qt
     * exports it in the clear (same files, with .plain, .bmp and .mp3 extensions).
     */
    private void fromLuniiFormat(Map<String, ZipArchiveEntry> files, ZipFile z, String name, boolean homemadeConfirmed,
                                 Path work, Path target) throws IOException {
        List<String> folders = new ArrayList<>(files.containsKey("ni") ? List.of("") : List.of());
        folders.addAll(foldersOf(files, "ni"));
        folders.removeIf(folder -> !hasIndexes(files, folder));
        if (folders.isEmpty()) {
            if (files.keySet().stream().anyMatch(f -> PACK_IN_ZIP.matcher(f).matches())) {
                throw refused("« " + name + " » contient d'autres archives : décompressez-le et ajoutez-les une par une.");
            }
            throw refused("« " + name + " » ne contient pas d'histoire : ni fichier story.json (format STUdio), ni fichiers ni, li, ri et si (format Lunii).");
        }
        if (folders.size() > 1) {
            throw refused("« " + name + " » contient " + folders.size() + " packs au format Lunii : faites un ZIP par pack.");
        }
        String prefix = folders.get(0);
        long[] total = {0};
        Map<String, byte[]> indexes = new TreeMap<>();
        for (String index : List.of("ni", "li", "ri", "si")) {
            indexes.put(index, read(z, indexEntry(files, prefix, index), total));
        }
        // A pack without images has an empty ri: the sounds then tell
        byte[] witness = indexes.get("si").length > 0 ? indexes.get("si") : indexes.get("ri");
        FsStoryPackReader.Cipher cipher = witness.length == 0 ? FsStoryPackReader.Cipher.NONE : FsStoryPackReader.cipherOf(witness);
        if (cipher == FsStoryPackReader.Cipher.UNKNOWN) {
            throw refused("« " + name + " » est chiffré avec la clé d'une Lunii (copie faite depuis une Lunii V3), ou abîmé : STUdio ne peut pas le lire.");
        }
        String uuid = uuidOf(files, z, prefix, name, indexes, total);
        guard.refusal(uuid).ifPresent(why -> {
            throw refused("« " + name + " » n'est pas ajouté : " + why);
        });
        if (!homemadeConfirmed) {
            throw new StoryTellerException(StoryTellerException.Reason.HOMEMADE_CONFIRMATION_REQUIRED,
                    "« " + name + " » est au format Lunii : confirmez qu'il s'agit d'une histoire que vous avez créée.");
        }

        Path folder = Files.createDirectories(work.resolve(uuid));
        for (Map.Entry<String, byte[]> index : indexes.entrySet()) {
            Files.write(folder.resolve(index.getKey()), index.getValue());
        }
        if (files.containsKey(prefix + "nm")) {
            Files.createFile(folder.resolve("nm"));
        }
        if (cipher == FsStoryPackReader.Cipher.NONE) {
            Files.createFile(folder.resolve(FsStoryPackReader.CLEARTEXT_FILENAME));
        }
        for (Map.Entry<String, ZipArchiveEntry> file : files.entrySet()) {
            if (!file.getKey().startsWith(prefix)) {
                continue;
            }
            // Only plain names, checked by the pattern, ever reach the disk
            Matcher asset = FS_ASSET.matcher(file.getKey().substring(prefix.length()));
            if (asset.matches()) {
                Path path = folder.resolve(asset.group(1).substring(0, 2).toLowerCase(Locale.ROOT) + asset.group(1).substring(2));
                Files.createDirectories(path.getParent());
                try (InputStream in = z.getInputStream(file.getValue()); OutputStream out = Files.newOutputStream(path)) {
                    copy(in, out, file.getKey(), total);
                }
            }
        }
        try (OutputStream out = Files.newOutputStream(target)) {
            StreamingPackConversion.fsToArchive(folder, out, titleOf(name));
        } catch (IOException | RuntimeException e) {
            LOGGER.error("Cannot convert the pack in Lunii format " + name, e);
            throw refused("« " + name + " » est au format Lunii, mais il est incomplet ou abîmé : STUdio ne peut pas le lire.");
        }
        LOGGER.info("Converted " + name + " from the Lunii's format, as pack " + uuid);
    }

    private static boolean hasIndexes(Map<String, ZipArchiveEntry> files, String prefix) {
        return List.of("ni", "li", "ri", "si").stream().allMatch(index -> indexEntry(files, prefix, index) != null);
    }

    private static ZipArchiveEntry indexEntry(Map<String, ZipArchiveEntry> files, String prefix, String index) {
        ZipArchiveEntry entry = files.get(prefix + index);
        return entry != null ? entry : files.get(prefix + index + ".plain");
    }

    /**
     * The UUID of a pack in the Lunii's format, which its files do not hold: Lunii Qt's uuid.bin, or
     * the name of its folder or of the ZIP. A folder copied from a Lunii only has its last 8 digits:
     * they are kept, as the end of a made up UUID, so that the same pack is recognised on the Lunii.
     * Without any, it is drawn from the content, so that the same ZIP always gives the same pack.
     */
    private String uuidOf(Map<String, ZipArchiveEntry> files, ZipFile z, String prefix, String name,
                          Map<String, byte[]> indexes, long[] total) throws IOException {
        ZipArchiveEntry bin = files.get(prefix + "uuid.bin");
        if (bin != null) {
            byte[] bytes = read(z, bin, total);
            if (bytes.length == 16) {
                return dashed(String.format("%032x", new BigInteger(1, bytes)));
            }
        }
        String folder = prefix.isEmpty() ? "" : prefix.substring(prefix.lastIndexOf('/', prefix.length() - 2) + 1, prefix.length() - 1);
        for (String candidate : List.of(folder, name)) {
            Matcher full = FULL_ID.matcher(candidate);
            if (full.find()) {
                return dashed(full.group().replace("-", ""));
            }
        }
        if (SHORT_ID.matcher(folder).matches()) {
            return dashed("000000000000400080000000" + folder);
        }
        java.io.ByteArrayOutputStream content = new java.io.ByteArrayOutputStream();
        for (byte[] index : indexes.values()) {
            content.write(index);
        }
        // Two packs of the same shape have the same indexes: their sounds tell them apart
        for (Map.Entry<String, ZipArchiveEntry> file : new TreeMap<>(files).entrySet()) {
            content.write((file.getKey() + ":" + file.getValue().getCrc()).getBytes(StandardCharsets.UTF_8));
        }
        return UUID.nameUUIDFromBytes(content.toByteArray()).toString();
    }

    private static String dashed(String hex) {
        return hex.replaceFirst("(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5").toLowerCase(Locale.ROOT);
    }

    /** The name of the ZIP, without extension or UUID: a pack in the Lunii's format has no title. */
    static String titleOf(String name) {
        String base = name.replaceFirst("(?i)(\\.plain)?\\.(zip|pk)$", "");
        String title = FULL_ID.matcher(base).replaceAll(" ")
                .replaceFirst("\\.[0-9A-Fa-f]{8}$", "")
                .replace('_', ' ')
                .replaceAll("\\s+", " ")
                .replaceAll("^[\\s.-]+|[\\s.-]+$", "");
        return title.isEmpty() ? base : title;
    }

    // ---------------------------------------------------------------- sounds and images

    /**
     * {@code zip}, or a copy of it in {@code work} where the sounds and images STUdio cannot read
     * are converted and story.json names the converted files.
     */
    Path withReadableMedia(Path zip, Path work) throws IOException {
        ZipFile opened;
        try {
            opened = ZipFile.builder().setPath(zip).get();
        } catch (IOException e) {
            return zip;
        }
        try (ZipFile z = opened) {
            Map<String, ZipArchiveEntry> files = files(z);
            String storyName = files.keySet().stream().filter(STORY::equalsIgnoreCase).reduce((a, b) -> b).orElse(null);
            if (storyName == null) {
                return zip;
            }
            long[] total = {0};
            JsonObject story = ArchiveStoryPackReader.parseJson(read(z, files.get(storyName), total));
            Map<String, String> renamed = new TreeMap<>();
            Map<String, Path> converted = new TreeMap<>();
            JsonElement nodes = story.get("stageNodes");
            for (JsonElement node : nodes instanceof JsonArray ? (JsonArray) nodes : new JsonArray()) {
                if (node.isJsonObject()) {
                    convert(node.getAsJsonObject(), "audio", files, z, renamed, converted, work, total);
                    convert(node.getAsJsonObject(), "image", files, z, renamed, converted, work, total);
                }
            }
            if (converted.isEmpty()) {
                return zip;
            }
            Path target = work.resolve("sons-et-images.zip");
            try (ZipArchiveOutputStream out = new ZipArchiveOutputStream(target)) {
                put(out, STORY, GSON.toJson(story).getBytes(StandardCharsets.UTF_8));
                for (Map.Entry<String, ZipArchiveEntry> file : files.entrySet()) {
                    String name = file.getKey();
                    if (!name.equalsIgnoreCase(STORY) && !(name.startsWith(ASSETS) && renamed.containsKey(name.substring(ASSETS.length())))) {
                        copyRaw(z, file.getValue(), name, out);
                    }
                }
                for (Map.Entry<String, Path> asset : converted.entrySet()) {
                    out.putArchiveEntry(new ZipArchiveEntry(ASSETS + asset.getKey()));
                    Files.copy(asset.getValue(), out);
                    out.closeArchiveEntry();
                }
            }
            return target;
        }
    }

    private void convert(JsonObject node, String kind, Map<String, ZipArchiveEntry> files, ZipFile z, Map<String, String> renamed,
                         Map<String, Path> converted, Path work, long[] total) throws IOException {
        JsonElement reference = node.get(kind);
        if (reference == null || !reference.isJsonPrimitive()) {
            return;
        }
        String name = reference.getAsString();
        String known = renamed.get(name);
        ZipArchiveEntry entry = files.get(ASSETS + name);
        if (known == null && (entry == null || isReadable(z, entry, name))) {
            // A missing asset is reported by the conversion, as before
            return;
        }
        if (known == null) {
            boolean audio = kind.equals("audio");
            int dot = name.lastIndexOf('.');
            String base = (dot > 0 ? name.substring(0, dot) : name);
            String extension = audio ? ".mp3" : ".png";
            known = base + extension;
            // The former name is free: its entry is not copied
            for (int i = 2; !known.equals(name) && (files.containsKey(ASSETS + known) || converted.containsKey(known)); i++) {
                known = base + "-" + i + extension;
            }
            // Neutral names: ffmpeg must go by the content, not by an extension that may be wrong
            Path in = work.resolve("source-" + converted.size());
            Path out = work.resolve("converti-" + converted.size() + extension);
            try (InputStream source = z.getInputStream(entry); OutputStream copy = Files.newOutputStream(in)) {
                copy(source, copy, name, total);
            }
            if (audio) {
                transcoder.toMp3(in, out, name);
            } else {
                transcoder.toPng(in, out, name);
            }
            Files.delete(in);
            LOGGER.info("Converted " + name + " into " + known);
            renamed.put(name, known);
            converted.put(known, out);
        }
        node.addProperty(kind, known);
    }

    /** Whether the converters read this asset: by its extension, and by its first bytes when it lies. */
    private static boolean isReadable(ZipFile z, ZipArchiveEntry entry, String name) throws IOException {
        String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        if (!AUDIO_EXTENSIONS.contains(extension) && !IMAGE_EXTENSIONS.contains(extension)) {
            return false;
        }
        byte[] head;
        try (InputStream in = z.getInputStream(entry)) {
            head = in.readNBytes(64);
        }
        String text = new String(head, StandardCharsets.ISO_8859_1);
        boolean mp4 = text.startsWith("ftyp", 4);
        boolean webp = text.startsWith("RIFF") && text.startsWith("WEBP", 8);
        boolean opus = text.startsWith("OggS") && text.contains("OpusHead");
        return !mp4 && !webp && !opus && !text.startsWith("fLaC");
    }

    // ---------------------------------------------------------------- bounded reads

    private byte[] read(ZipFile z, ZipArchiveEntry entry, long[] total) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (InputStream in = z.getInputStream(entry)) {
            copy(in, out, entry.getName(), total);
        }
        return out.toByteArray();
    }

    /** Copies an entry, counting what comes out: the sizes a ZIP declares are not trusted. */
    private void copy(InputStream in, OutputStream out, String name, long[] total) throws IOException {
        byte[] buffer = new byte[8192];
        long count = 0;
        int n;
        while ((n = in.read(buffer)) != -1) {
            count += n;
            total[0] += n;
            if (count > maxEntryBytes || total[0] > maxTotalBytes) {
                throw refused("Le ZIP est trop gros une fois décompressé (fichier « " + name + " »).");
            }
            out.write(buffer, 0, n);
        }
    }

    private static void put(ZipArchiveOutputStream out, String name, byte[] content) throws IOException {
        out.putArchiveEntry(new ZipArchiveEntry(name));
        out.write(content);
        out.closeArchiveEntry();
    }

    private static StoryTellerException refused(String message) {
        return new StoryTellerException(StoryTellerException.Reason.INVALID_REQUEST, message);
    }
}
