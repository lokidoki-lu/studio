/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package studio.webui.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.io.FileUtils;
import studio.core.v1.model.StoryPack;
import studio.core.v1.model.metadata.StoryPackMetadata;
import studio.core.v1.reader.archive.ArchiveStoryPackReader;
import studio.core.v1.reader.binary.BinaryStoryPackReader;
import studio.core.v1.reader.fs.FsStoryPackReader;
import studio.core.v1.utils.PackAssetsCompression;
import studio.core.v1.utils.StreamingPackConversion;
import studio.core.v1.writer.archive.ArchiveStoryPackWriter;
import studio.core.v1.writer.binary.BinaryStoryPackWriter;
import studio.core.v1.writer.fs.FsStoryPackWriter;
import studio.driver.StoryTellerException;
import studio.driver.fs.PackTransferSizeEstimator;
import studio.metadata.DatabaseMetadataService;
import studio.metadata.DatabasePackMetadata;
import studio.webui.model.LibraryPack;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.FileVisitResult;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.Enumeration;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class LibraryService {
    public static final String LOCAL_LIBRARY_PROP = "studio.library";
    public static final String LOCAL_LIBRARY_PATH = "/.studio/library/";
    public static final String TMP_DIR_PROP = "studio.tmpdir";
    public static final String TMP_DIR_PATH = "/.studio/tmp/";
    /** Largest archive entry served to the editor: far above any image or audio asset of a pack. */
    static final int MAX_PACK_ENTRY_SIZE = (int) ArchiveStoryPackReader.DEFAULT_MAX_ENTRY_BYTES;
    /** Entry reads served at once (see readArchivePackEntry). */
    private static final Semaphore ENTRY_READS = new Semaphore(2, true);

    private final Logger LOGGER = LoggerFactory.getLogger(LibraryService.class);

    private final DatabaseMetadataService databaseMetadataService;

    /*
     * Parsed packs, keyed by path, alongside the file attributes they were read with.
     *
     * Reading a pack means walking its whole archive, so the result is worth keeping. What is not
     * worth keeping is the assumption that a path still holds the same file: this cache used to
     * store the parse alone and hand it back for five minutes regardless of what had happened on
     * disk, which meant a pack overwritten in place kept reporting its previous title, timestamp and
     * everything else until the entry expired. Overwriting in place is not unusual — saving from the
     * editor writes to the file name the pack was opened under, and dropping the same file into the
     * library twice does the same thing.
     *
     * So an entry now carries the size and modification time observed at the moment of the parse,
     * and is reused only while both still match. See readPackFileCached.
     *
     * Since that check is what keeps an entry honest, a time-based expiry adds nothing but a full
     * re-read of every pack every few minutes. Entries are bounded in number instead: one per file
     * of the library, the extra ones being paths since deleted.
     */
    private final Cache<Path, CachedPack> cachedPacks = Caffeine.newBuilder()
            .maximumSize(2_000).build();

    /**
     * A parse, and the observable state of the file it came from.
     *
     * <p>{@code pack} is an {@code Optional} because a failed parse is a result like any other and
     * is cached like any other — but a failed parse of <em>that</em> version of the file. A pack
     * copied into the library and read while the copy was still running fails to parse, and used to
     * stay invisible for five minutes after the copy finished; bound to the attributes it was read
     * with, the failure is forgotten as soon as the file changes.
     */
    private static final class CachedPack {
        private final Optional<LibraryPack> pack;
        private final long size;
        private final FileTime lastModifiedTime;

        private CachedPack(Optional<LibraryPack> pack, Fingerprint fingerprint) {
            this.pack = pack;
            this.size = fingerprint.size;
            this.lastModifiedTime = fingerprint.lastModifiedTime;
        }

        private boolean matches(Fingerprint fingerprint) {
            return size == fingerprint.size && lastModifiedTime.equals(fingerprint.lastModifiedTime);
        }
    }

    /**
     * Size and modification time of a library entry: those of the file for a file. For a folder (an
     * FS pack), the size of a folder and its own modification time say nothing of the files under
     * rf/ and sf/, which can be rewritten without the folder changing: the sum of the sizes and the
     * latest modification time of every file and folder of the tree instead, so that the cached parse
     * and the size reported for it follow what is on disk. One stat per file, no content read.
     */
    private static final class Fingerprint {
        private final long size;
        private final FileTime lastModifiedTime;

        private Fingerprint(long size, FileTime lastModifiedTime) {
            this.size = size;
            this.lastModifiedTime = lastModifiedTime;
        }

        private static Fingerprint of(Path path, BasicFileAttributes attributes) throws IOException {
            if (!attributes.isDirectory()) {
                return new Fingerprint(attributes.size(), attributes.lastModifiedTime());
            }
            long[] size = {0};
            FileTime[] latest = {attributes.lastModifiedTime()};
            Files.walkFileTree(path, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (attrs.lastModifiedTime().compareTo(latest[0]) > 0) {
                        latest[0] = attrs.lastModifiedTime();
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile()) {
                        size[0] += attrs.size();
                    }
                    if (attrs.lastModifiedTime().compareTo(latest[0]) > 0) {
                        latest[0] = attrs.lastModifiedTime();
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
            return new Fingerprint(size[0], latest[0]);
        }
    }

    private final ContentDigest contentDigest = new ContentDigest();

    private final ConversionProvenanceStore provenanceStore = new ConversionProvenanceStore();

    /** UUIDs of packs that may come from a Lunii: never proof of a pack of the user's own. */
    private final DeviceSourcedPackStore deviceSourced = new DeviceSourcedPackStore();

    /** Puts the ZIPs entering the library in the layout and formats the rest of STUdio reads. */
    private final ArchiveImport archiveImport;

    public LibraryService(DatabaseMetadataService databaseMetadataService) {
        this(databaseMetadataService, new MediaTranscoder(null));
    }

    public LibraryService(DatabaseMetadataService databaseMetadataService, MediaTranscoder transcoder) {
        this.databaseMetadataService = databaseMetadataService;
        this.archiveImport = new ArchiveImport(transcoder, this::luniiPackRefusal);

        // Create the local library folder if needed
        File libraryFolder = new File(libraryPath());
        if (!libraryFolder.exists() || !libraryFolder.isDirectory()) {
            try {
                Files.createDirectories(Paths.get(libraryPath()));
            } catch (IOException e) {
                LOGGER.error("Failed to initialize local library", e);
                throw new IllegalStateException("Failed to initialize local library");
            }
        }

        // Create the temp folder if needed
        File tmpFolder = new File(tmpDirPath());
        if (!tmpFolder.exists() || !tmpFolder.isDirectory()) {
            try {
                Files.createDirectories(Paths.get(tmpDirPath()));
            } catch (IOException e) {
                LOGGER.error("Failed to initialize temp folder", e);
                throw new IllegalStateException("Failed to initialize temp folder");
            }
        }
    }

    public JsonObject libraryInfos() {
        return new JsonObject()
                .put("path", libraryPath());
    }

    public JsonArray packs() {
        // Check that local library folder exists
        File libraryFolder = new File(libraryPath());
        if (!libraryFolder.exists() || !libraryFolder.isDirectory()) {
            return new JsonArray();
        } else {
            // First, refresh unofficial database with metadata from archive packs. Files.list, not
            // Files.walk: see the second pass.
            try (Stream<Path> paths = Files.list(Paths.get(libraryPath()))) {
                paths
                        .filter(Files::isRegularFile)
                        .filter(path -> !isStagingEntry(path))
                        .filter(path -> path.toString().endsWith(".zip"))
                        .map(this::readPackFileCached)
                        .filter(Optional::isPresent)
                        .map(Optional::get)
                        // Group packs by UUID
                        .collect(Collectors.groupingBy(p -> p.getMetadata().getUuid()))
                        .entrySet()
                        .forEach(entry -> {
                            List<LibraryPack> packs = entry.getValue();
                            packs.sort((a, b) -> Long.compare(b.getTimestamp(), a.getTimestamp()));
                            LibraryPack meta = packs.get(0);
                            LOGGER.debug("Refreshing metadata for pack `" + entry.getKey() + "` from file `" + meta.getPath() + "`");
                            // The parse just made (or reused) above: reading the file a second time,
                            // outside the cache, made every listing re-read every archive in full.
                            databaseMetadataService.refreshUnofficialMetadata(
                                    new DatabasePackMetadata(
                                            meta.getMetadata().getUuid(),
                                            meta.getMetadata().getTitle(),
                                            meta.getMetadata().getDescription(),
                                            Optional.ofNullable(meta.getMetadata().getThumbnail()).map(thumb -> "data:image/png;base64," + Base64.getEncoder().encodeToString(thumb)).orElse(null),
                                            false
                                    )
                            );
                        });
            } catch (IOException | UncheckedIOException e) {
                // UncheckedIOException: the folder could not be read further while listing it.
                // Only the refresh of the unofficial database is lost, not the listing.
                LOGGER.error("Failed to read packs from local library", e);
            }

            // List pack files in library folder. Files.list, not Files.walk: walk stats each entry
            // and fails the whole listing when one is removed meanwhile (/remove, /convert and
            // /purge may now run during a listing); a vanished entry is simply not parsed.
            try (Stream<Path> paths = Files.list(Paths.get(libraryPath()))) {
                return new JsonArray(
                        paths
                                .filter(path -> !path.equals(Paths.get(libraryPath())))
                                .filter(path -> !isStagingEntry(path))
                                .map(this::readPackFileCached)
                                .filter(Optional::isPresent)
                                .map(Optional::get)
                                // Group packs by UUID
                                .collect(Collectors.groupingBy(p -> p.getMetadata().getUuid()))
                                .entrySet().stream()
                                .collect(Collectors.toMap(
                                        Map.Entry::getKey,
                                        entry -> new JsonArray(
                                                entry.getValue().stream()
                                                        // Sort packs by timestamp descending
                                                        .sorted((a,b) -> Long.compare(b.getTimestamp(), a.getTimestamp()))
                                                        .map(this::getPackMetadata)
                                                        .collect(Collectors.toList())
                                        )
                                ))
                                .entrySet().stream()
                                .map(entry -> new JsonObject().put("uuid", entry.getKey()).put("packs", entry.getValue()))
                                .collect(Collectors.toList())
                );
            } catch (IOException e) {
                LOGGER.error("Failed to read packs from local library", e);
                throw new RuntimeException(e);
            }
        }
    }

    public Optional<File> getRawPackFile(String packPath) {
        // Only ever a direct library entry: whatever this returns is sent straight to the client.
        return libraryEntry(packPath).map(Path::toFile);
    }

    /**
     * One entry of an archive pack of the library, read through the archive's central directory
     * without going over the rest of it: what the editor needs to open a pack, entry by entry.
     *
     * @return the entry's bytes, or empty if the name is not an archive pack of the library, or if
     * the archive holds no file by that entry name
     */
    public Optional<byte[]> readArchivePackEntry(String packPath, String entryName) throws IOException {
        if (packPath == null || !packPath.toLowerCase(Locale.ROOT).endsWith(".zip")
                || entryName == null || entryName.isEmpty()) {
            return Optional.empty();
        }
        Optional<Path> pack = libraryEntry(packPath).filter(Files::isRegularFile);
        if (pack.isEmpty()) {
            return Optional.empty();
        }
        // Each read holds up to MAX_PACK_ENTRY_SIZE in memory, and the editor asks for many entries at
        // once: the number of reads in flight is bounded, so a pack of large entries cannot exhaust
        // the heap of the server (and the device transfer it may be running).
        try {
            ENTRY_READS.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting to read " + entryName, e);
        }
        try (ZipFile zip = ZipFile.builder().setPath(pack.get()).get()) {
            ZipArchiveEntry entry = findEntry(zip, entryName);
            if (entry == null) {
                return Optional.empty();
            }
            if (entry.getSize() > MAX_PACK_ENTRY_SIZE) {
                throw new IOException("Archive entry too large: " + entryName + " (" + entry.getSize() + " bytes)");
            }
            try (InputStream in = zip.getInputStream(entry)) {
                if (in == null) {
                    throw new IOException("Unsupported archive entry: " + entryName);
                }
                // Bounded, whatever the entry declares: a deflated entry can expand far beyond it
                byte[] bytes = in.readNBytes(MAX_PACK_ENTRY_SIZE + 1);
                if (bytes.length > MAX_PACK_ENTRY_SIZE) {
                    throw new IOException("Archive entry too large: " + entryName);
                }
                return Optional.of(bytes);
            }
        } finally {
            ENTRY_READS.release();
        }
    }

    /**
     * What the library preview shows of a pack beyond its listed metadata, read from headers only (see
     * {@link PackDetails}): {path, format, size} for every format, {stageNodes, stories} for the raw and
     * FS formats, {audio: {seconds, measured, estimated, unmeasured}} for an archive. A part that cannot
     * be read is left out rather than failing the whole answer.
     *
     * @return empty if the name is not a pack of the library
     */
    public Optional<JsonObject> packDetails(String packPath) throws IOException {
        Optional<Path> entry = libraryEntry(packPath).filter(Files::exists);
        if (entry.isEmpty() || isStagingEntry(entry.get())) {
            return Optional.empty();
        }
        Path pack = entry.get();
        String name = pack.getFileName().toString().toLowerCase(Locale.ROOT);
        String format;
        if (Files.isDirectory(pack)) {
            format = "fs";
        } else if (name.endsWith(".zip")) {
            format = "archive";
        } else if (name.endsWith(".pack")) {
            format = "raw";
        } else {
            return Optional.empty();
        }
        JsonObject details = new JsonObject()
                .put("path", pack.getFileName().toString())
                .put("format", format)
                // -1 when it cannot be measured (an entry removed meanwhile, an unreadable subfolder):
                // the rest of the details is still worth answering
                .put("size", diskSize(pack));
        try {
            switch (format) {
                case "archive":
                    details.put("audio", PackDetails.archiveAudio(pack));
                    break;
                case "raw":
                    details.mergeIn(PackDetails.rawStats(pack));
                    break;
                default:
                    details.mergeIn(PackDetails.fsStats(pack));
                    break;
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Failed to read the details of library pack " + packPath + ": " + e.getMessage());
        }
        return Optional.of(details);
    }

    /**
     * The space the named packs will take on the device once in {@code format} ({@code fs} or
     * {@code raw}), estimated from their sizes and asset headers without converting anything (see
     * {@link DeviceSpaceEstimate}). The FS estimate rounds every file up to the cluster derived from
     * {@code deviceBlockSize} ({@link PackTransferSizeEstimator#clusterBytes}, 32 KiB when unknown).
     *
     * @return {format, clusterSize, clusterSizeSource (device|default), total, method, packs: [{path,
     * bytes, method}], errors: [{path, message}]}; a name that is not a pack of the library, or that
     * cannot be read, is listed in errors and left out of the total
     */
    public JsonObject estimateOnDevice(List<String> packPaths, String format, OptionalLong deviceBlockSize) {
        long cluster = PackTransferSizeEstimator.clusterBytes(deviceBlockSize);
        boolean fromDevice = deviceBlockSize != null && deviceBlockSize.isPresent() && deviceBlockSize.getAsLong() == cluster;
        JsonArray packs = new JsonArray();
        JsonArray errors = new JsonArray();
        long total = 0;
        String method = DeviceSpaceEstimate.MEASURED;
        for (String packPath : packPaths) {
            Optional<Path> entry = packPath == null ? Optional.empty() : libraryEntry(packPath).filter(Files::exists);
            if (entry.isEmpty() || isStagingEntry(entry.get())) {
                errors.add(new JsonObject().put("path", packPath).put("message", "Not a pack of the library"));
                continue;
            }
            try {
                DeviceSpaceEstimate.Result result = DeviceSpaceEstimate.estimate(entry.get(), format, cluster);
                packs.add(new JsonObject().put("path", packPath).put("bytes", result.bytes).put("method", result.method));
                total = Math.addExact(total, result.bytes);
                method = DeviceSpaceEstimate.leastPrecise(method, result.method);
            } catch (IOException | RuntimeException e) {
                LOGGER.warn("Failed to estimate the size of library pack " + packPath + " on the device: " + e.getMessage());
                errors.add(new JsonObject().put("path", packPath).put("message", String.valueOf(e.getMessage())));
            }
        }
        return new JsonObject()
                .put("format", format)
                .put("clusterSize", "fs".equals(format) ? cluster : DeviceSpaceEstimate.SECTOR)
                .put("clusterSizeSource", "fs".equals(format) && !fromDevice ? "default" : "device")
                .put("total", total)
                .put("method", method)
                .put("packs", packs)
                .put("errors", errors);
    }

    /**
     * The entry by that name, matched as the pack readers match it: separators normalized ({@code \}
     * as {@code /}), story.json and thumbnail.png ignoring case, the last of duplicate names winning.
     * A lookup by exact name would 404 on a pack the library lists and converts without trouble.
     */
    static ZipArchiveEntry findEntry(ZipFile zip, String entryName) {
        String wanted = entryName.replace('\\', '/');
        boolean caseInsensitive = wanted.equalsIgnoreCase("story.json") || wanted.equalsIgnoreCase("thumbnail.png");
        ZipArchiveEntry found = null;
        Enumeration<ZipArchiveEntry> entries = zip.getEntries();
        while (entries.hasMoreElements()) {
            ZipArchiveEntry candidate = entries.nextElement();
            String name = candidate.getName() == null ? "" : candidate.getName().replace('\\', '/');
            if (candidate.isDirectory() || name.endsWith("/")) {
                continue;
            }
            if (caseInsensitive ? name.equalsIgnoreCase(wanted) : name.equals(wanted)) {
                found = candidate;
            }
        }
        return found;
    }

    public Optional<Path> addConvertedRawPackFile(String packPath, Boolean allowEnriched) {
        if (packPath.endsWith(".pack")) {
            LOGGER.error("Pack is already in raw format");
            throw new RuntimeException("Pack is already in raw format");
        }
        boolean fromArchive = packPath.endsWith(".zip");
        if (fromArchive) {
            requireMemoryForRawConversion(packPath);
        }
        return convert(packPath, fromArchive ? "archive" : "FS", "raw", ".pack", "raw",
                fromArchive ? this::readArchive : fsReader(),
                this::uncompressAssetsIfNeeded,
                rawWriter(allowEnriched));
    }

    /** Bytes per second of the audio a raw pack holds: 32 kHz, 16-bit, mono WAV. */
    static final long RAW_AUDIO_BYTES_PER_SECOND = 64_000;

    /**
     * An archive converted to raw has all of its audio decoded to WAV in memory at once. A long pack
     * used to run the heap out half way, with an OutOfMemoryError that also starved every other
     * request: the duration is read from the audio headers first (as the preview does), and a
     * conversion that cannot fit is refused with a message that says so. Assets whose duration
     * cannot be read are not counted, so the estimate errs on the side of trying.
     */
    private void requireMemoryForRawConversion(String packPath) {
        Optional<Path> pack = libraryEntry(packPath).filter(Files::isRegularFile);
        if (pack.isEmpty()) {
            return; // the conversion reports it
        }
        double seconds;
        long packBytes;
        try {
            seconds = PackDetails.archiveAudio(pack.get()).getDouble("seconds", 0.0);
            packBytes = Files.size(pack.get());
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Could not estimate the audio of " + packPath + " before converting it: " + e.getMessage());
            return;
        }
        requireMemoryFor(seconds, packBytes, Runtime.getRuntime().maxMemory());
    }

    static void requireMemoryFor(double audioSeconds, long packBytes, long maxMemory) {
        long needed = (long) (audioSeconds * RAW_AUDIO_BYTES_PER_SECOND) + packBytes;
        // Head room for everything else the server holds, and for the copies made per asset
        if (needed > maxMemory * 0.8) {
            throw new StoryTellerException("This pack holds about " + Math.round(audioSeconds / 60) + " minutes of audio,"
                    + " which needs about " + (needed >> 20) + " MiB of memory to convert to the raw format, more than"
                    + " STUdio may use (" + (maxMemory >> 20) + " MiB). Start STUdio with more memory"
                    + " (JAVA_OPTS=-Xmx...), or split the pack.");
        }
    }

    public Optional<Path> addConvertedArchivePackFile(String packPath) {
        if (packPath.endsWith(".zip")) {
            LOGGER.error("Pack is already in archive format");
            throw new RuntimeException("Pack is already in archive format");
        }
        boolean fromRaw = packPath.endsWith(".pack");
        if (!fromRaw) {
            // An FS source already carries the assets an archive wants: they are streamed from
            // their files into the archive, one at a time, never all held in memory.
            return convert(packPath, "FS", "archive", ".zip", "archive", (source, target) -> {
                try (FileOutputStream fos = new FileOutputStream(target.toFile())) {
                    String uuid = StreamingPackConversion.fsToArchive(source, fos);
                    return new Converted(uuid, target);
                }
            });
        }
        return convert(packPath, "raw", "archive", ".zip", "archive",
                binaryReader(),
                this::compressAssets,
                archiveWriter());
    }

    public Optional<Path> addConvertedFsPackFile(String packPath, Boolean allowEnriched) {
        boolean fromArchive = packPath.endsWith(".zip");
        boolean fromRaw = packPath.endsWith(".pack");
        if (!fromArchive && !fromRaw) {
            LOGGER.error("Pack is already in FS format");
            throw new RuntimeException("Pack is already in FS format");
        }
        if (fromArchive) {
            // Each asset is read from the archive, prepared (ID3 tags removed, re-encoded if need
            // be) and written to its file before the next one is read: the memory used no longer
            // grows with the pack. Same files, byte for byte, as the in-memory conversion.
            return convert(packPath, "archive", "FS", null, "fs", (source, target) -> {
                LOGGER.info("Converting assets if necessary, one at a time");
                StreamingPackConversion.Result result = withReadableMedia(source,
                        archive -> StreamingPackConversion.archiveToFs(archive, target));
                return new Converted(result.getUuid(), result.getProduced());
            });
        }
        return convert(packPath, "raw", "FS", null, "fs",
                binaryReader(),
                this::prepareAssetsForFirmware2dot4,
                fsWriter());
    }

    /**
     * The one conversion path, shared by the six conversions the library offers.
     *
     * <p>Each of those was written out in full, and the six copies had drifted: one logged "Pack to
     * transfer is in" where the others logged "Pack is in", and three took the destination UUID from
     * the pack before the asset transform while three took it after. Neither difference changed what
     * the code did — the transforms mutate and return the same instance — but keeping six copies in
     * step by hand is the problem this removes.
     *
     * <p>The order below is the part that matters and the reason this is one method rather than six.
     * The source is observed <em>before</em> anything reads it and again afterwards, and the
     * provenance record is only written if the two observations agree; the conversion writes to a
     * temporary and is moved into the library only once it has succeeded. Those are the properties
     * {@code ConversionProvenanceTest} and {@code ConversionStreamLifecycleTest} hold, and they now
     * hold in one place instead of six.
     *
     * @param extension the suffix of the produced artifact, or {@code null} when the conversion
     *                  produces a folder rather than a file
     */
    private Optional<Path> convert(String packPath, String sourceLabel, String targetLabel,
                                   String extension, String provenanceKind,
                                   PackReader reader, AssetTransform transform, PackWriter writer) {
        return convert(packPath, sourceLabel, targetLabel, extension, provenanceKind, (source, target) -> {
            LOGGER.info("Reading " + sourceLabel + " format pack");
            StoryPack storyPack = reader.read(source);

            StoryPack converted = transform.apply(storyPack);

            LOGGER.info("Writing " + targetLabel + " format pack");
            Path produced = writer.write(converted, target);
            return new Converted(converted.getUuid(), produced);
        });
    }

    /**
     * Same, with a conversion that reads the source and writes the target in one step (the
     * streaming conversions, which never hold the whole pack).
     */
    private Optional<Path> convert(String packPath, String sourceLabel, String targetLabel,
                                   String extension, String provenanceKind, PackConversion conversion) {
        Path tmp = null;
        try {
            // Observed before the conversion reads it; observed again afterwards, and
            // recorded only if the two agree. See recordProvenance.
            Optional<String> sourceBefore = sourceIdentity(packPath);

            boolean producesFolder = extension == null;
            tmp = producesFolder ? createTempDirectory(packPath) : createTempFile(packPath, extension);
            LOGGER.info("Pack is in " + sourceLabel + " format. Converting to " + targetLabel
                    + " format and storing in temporary " + (producesFolder ? "folder: " : "file: ")
                    + tmp.toAbsolutePath());

            Converted converted = conversion.convert(requireLibraryEntry(packPath), tmp);
            Path produced = converted.produced;

            String destinationName = requirePackUuid(converted.uuid) + ".converted_"
                    + System.currentTimeMillis() + (producesFolder ? "" : extension);
            Path destinationPath = requireLibraryEntry(destinationName);
            // Before the artefact is installed, so that there is no moment when an archive of a
            // pack from a Lunii is in the library unmarked: see isKnownHomemadePack. A mark that
            // cannot be stored stops the conversion.
            if (!packPath.endsWith(".zip")) {
                markUnlessHomemade(converted.uuid, DeviceSourcedPackStore.Reason.CONVERTED,
                        requireLibraryEntry(packPath), produced);
            }
            LOGGER.info("Moving " + targetLabel + " format pack into local library: " + destinationPath);
            installIntoLibrary(produced, destinationPath);
            Optional<ConversionRecord> recorded = recordProvenance(packPath, sourceBefore, destinationPath, provenanceKind);
            if (recorded.isPresent()) {
                rememberMatch(packPath, destinationName, recorded.get());
            } else if (packPath.endsWith(".zip")) {
                // Without its record, the conversion of an archive is never sent to a Lunii (see
                // isProvenSendSource): kept, it would be a copy of the pack refused at each try
                deleteQuietly(destinationPath);
                throw new StoryTellerException(StoryTellerException.Reason.INVALID_REQUEST,
                        "La conversion de " + packPath + " n'a pas pu être enregistrée dans "
                                + ConversionProvenanceStore.storePath().toAbsolutePath()
                                + " : elle a été annulée, faute de quoi elle ne pourrait pas être envoyée sur la Lunii."
                                + proofDatabaseProblem().map(p -> " " + p).orElse(""));
            }

            return Optional.of(Paths.get(destinationName));
        } catch (StoryTellerException e) {
            LOGGER.error("Conversion of " + packPath + " cancelled", e);
            throw e;
        } catch (Exception e) {
            String message = "Failed to convert " + sourceLabel + " format pack to " + targetLabel + " format";
            LOGGER.error(message, e);
            throw new RuntimeException(message, e);
        } finally {
            // Whatever is left of the temporary (all of it after a failure, the empty folder created
            // for an FS conversion after a success) is removed, never left to pile up.
            deleteQuietly(tmp);
        }
    }

    /**
     * Prefix of the entries a conversion is assembled under inside the library when it cannot be
     * renamed there in one step. They are not packs and the listing skips them.
     */
    static final String STAGING_PREFIX = ".staging-";

    /**
     * Puts a produced artefact (file or folder) at {@code destination}, which must not exist yet.
     *
     * <p>Within one filesystem this is a single rename. Across filesystems (a library configured on
     * another volume than the temporary folder) a folder cannot be moved, and a file would be copied
     * in place where the listing could see it half written. Both are then copied under a hidden
     * staging name in the library and renamed to their final name once complete.
     */
    void installIntoLibrary(Path produced, Path destination) throws IOException {
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(destination.toString());
        }
        try {
            Files.move(produced, destination, StandardCopyOption.ATOMIC_MOVE);
            return;
        } catch (AtomicMoveNotSupportedException e) {
            LOGGER.info("Temporary folder and library are on different filesystems, copying: " + destination);
        }
        Path staging = destination.resolveSibling(STAGING_PREFIX + destination.getFileName() + "." + UUID.randomUUID());
        try {
            copyRecursively(produced, staging);
            try {
                Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(staging, destination);
            }
        } catch (IOException | RuntimeException e) {
            deleteQuietly(staging);
            throw e;
        }
        deleteQuietly(produced);
    }

    private static void copyRecursively(Path source, Path target) throws IOException {
        if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            Files.copy(source, target, LinkOption.NOFOLLOW_LINKS);
            return;
        }
        try (Stream<Path> paths = Files.walk(source)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                Path copy = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectories(copy);
                } else {
                    Files.copy(path, copy, LinkOption.NOFOLLOW_LINKS);
                }
            }
        }
    }

    private void deleteQuietly(Path path) {
        if (path == null || !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                FileUtils.deleteDirectory(path.toFile());
            } else {
                Files.delete(path);
            }
        } catch (IOException e) {
            LOGGER.warn("Failed to remove temporary conversion output: " + path, e);
        }
    }

    /** Entries of the library folder that are work in progress rather than packs. */
    private static boolean isStagingEntry(Path path) {
        // ".part-" is a 1.x pack being extracted from the device (StoryTellerService).
        return path.getFileName() != null && (path.getFileName().toString().startsWith(STAGING_PREFIX)
                || path.getFileName().toString().startsWith(".part-"));
    }

    /** What a conversion produced: the uuid of the pack and what must be moved into the library. */
    private static final class Converted {
        private final String uuid;
        private final Path produced;

        private Converted(String uuid, Path produced) {
            this.uuid = uuid;
            this.produced = produced;
        }
    }

    @FunctionalInterface
    private interface PackConversion {
        /** Converts {@code source}, writing under {@code target} (the temporary file or folder). */
        Converted convert(Path source, Path target) throws Exception;
    }

    @FunctionalInterface
    private interface PackReader {
        StoryPack read(Path source) throws Exception;
    }

    @FunctionalInterface
    private interface AssetTransform {
        StoryPack apply(StoryPack pack) throws Exception;
    }

    @FunctionalInterface
    private interface PackWriter {
        /** Writes {@code pack} under {@code target} and returns what must be moved into the library. */
        Path write(StoryPack pack, Path target) throws Exception;
    }

    private StoryPack readArchive(Path source) throws Exception {
        return withReadableMedia(source, archive -> {
            try (FileInputStream fis = new FileInputStream(archive.toFile())) {
                return new ArchiveStoryPackReader().read(fis);
            }
        });
    }

    private interface ArchiveUse<T> {
        T apply(Path archive) throws Exception;
    }

    /**
     * An archive about to be converted, its sounds and images in formats the converters read. Those
     * added since 0.4.9 already are; an older one had its M4A sounds silently replaced by a blank.
     */
    private <T> T withReadableMedia(Path archive, ArchiveUse<T> use) throws Exception {
        Path work = createTempDirectory("media-");
        try {
            return use.apply(archiveImport.withReadableMedia(archive, work));
        } finally {
            deleteQuietly(work);
        }
    }

    private static PackReader binaryReader() {
        return source -> {
            try (FileInputStream fis = new FileInputStream(source.toFile())) {
                return new BinaryStoryPackReader().read(fis);
            }
        };
    }

    private static PackReader fsReader() {
        return source -> new FsStoryPackReader().read(source);
    }

    private StoryPack uncompressAssetsIfNeeded(StoryPack pack) throws Exception {
        if (PackAssetsCompression.hasCompressedAssets(pack)) {
            LOGGER.info("Uncompressing pack assets");
            return PackAssetsCompression.withUncompressedAssets(pack);
        }
        return pack;
    }

    private StoryPack compressAssets(StoryPack pack) throws Exception {
        LOGGER.info("Compressing pack assets");
        return PackAssetsCompression.withCompressedAssets(pack);
    }

    private StoryPack prepareAssetsForFirmware2dot4(StoryPack pack) throws Exception {
        // Prepare assets (RLE-encoded BMP, audio must already be MP3)
        LOGGER.info("Converting assets if necessary");
        return PackAssetsCompression.withPreparedAssetsFirmware2dot4(pack);
    }

    private static PackWriter rawWriter(Boolean allowEnriched) {
        return (pack, target) -> {
            try (FileOutputStream fos = new FileOutputStream(target.toFile())) {
                new BinaryStoryPackWriter().write(pack, fos, allowEnriched);
            }
            return target;
        };
    }

    private static PackWriter archiveWriter() {
        return (pack, target) -> {
            try (FileOutputStream fos = new FileOutputStream(target.toFile())) {
                new ArchiveStoryPackWriter().write(pack, fos);
            }
            return target;
        };
    }

    /** The FS writer creates its own folder under the temporary directory and returns it. */
    private static PackWriter fsWriter() {
        return (pack, target) -> new FsStoryPackWriter().write(pack, target);
    }

    /**
     * Whether a converted pack can stand in for a source without asking the user.
     *
     * <p>Called when a pack is dropped on a device and never while listing, because it reads both
     * artefacts in full. Both digests are recomputed here, every time. Neither the size nor the
     * modification time is allowed to stand in for that: C7-0b established they do not identify
     * content, which is fine for deciding whether to re-parse a file and not fine at all for
     * deciding to send bytes to a device without telling anyone.
     *
     * @throws IllegalArgumentException if either name does not denote a direct child of the library
     *                                  folder. That is a malformed request, not an uncertainty.
     */
    public ProvenanceVerdict verifyConversion(String sourcePath, String convertedPath) {
        return verifyConversion(sourcePath, convertedPath, false);
    }

    /**
     * Same, reusing a MATCH established earlier while neither side has changed by size and
     * modification time (see {@link #matchKey}) when {@code allowCached}. For the official-pack
     * guard only ({@link #isProvenSendSource}), which checks a transfer up to three times: a
     * stat-equal tampering is not the threat there (the user's own library, the official database
     * refusing what it lists), while it is for {@code /verify-conversion}, which decides a silent
     * transfer (C7-0b) and always hashes.
     */
    ProvenanceVerdict verifyConversion(String sourcePath, String convertedPath, boolean allowCached) {
        Path source = requireLibraryEntry(sourcePath);
        Path converted = requireLibraryEntry(convertedPath);
        try {
            Optional<ConversionRecord> recorded = provenanceStore.find(converted.getFileName().toString());
            if (!recorded.isPresent()) {
                // No ledger, an unreadable one, or a conversion made before any of this existed.
                // None of those is a statement that the artefacts differ.
                return ProvenanceVerdict.UNKNOWN;
            }
            // A MATCH established earlier, while neither side has changed (sizes and modification
            // times of every file) and the record is the same: not hashed again (a pack may weigh
            // a gigabyte, and a transfer checks it up to three times)
            Optional<String> matchKey = matchKey(source, converted, recorded.get());
            if (allowCached && matchKey.isPresent() && matchKey.get().equals(verifiedMatches.getIfPresent(sourcePath + "|" + convertedPath))) {
                return ProvenanceVerdict.MATCH;
            }
            Optional<String> currentSource = sourceIdentity(sourcePath);
            Optional<String> currentArtifact = identityOf(converted);
            if (!currentSource.isPresent() || !currentArtifact.isPresent()) {
                // Missing, unreadable, or moving while being read. Nothing was established.
                return ProvenanceVerdict.UNKNOWN;
            }
            boolean sameSource = currentSource.get().equals(recorded.get().getSourceSha256());
            boolean sameArtifact = currentArtifact.get().equals(recorded.get().getArtifactSha256());
            if (sameSource && sameArtifact) {
                // The signatures taken before hashing: a change during the hash invalidates the entry
                matchKey.ifPresent(key -> verifiedMatches.put(sourcePath + "|" + convertedPath, key));
                return ProvenanceVerdict.MATCH;
            }
            return ProvenanceVerdict.MISMATCH;
        } catch (RuntimeException e) {
            // An unexpected failure is an absence of knowledge, never a proof.
            LOGGER.error("Failed to verify the provenance of `" + convertedPath + "`", e);
            return ProvenanceVerdict.UNKNOWN;
        }
    }

    /** MATCH verdicts, by "source\0artifact", valid while {@link #matchKey} gives the same key. */
    private final Cache<String, String> verifiedMatches = Caffeine.newBuilder().maximumSize(1_000).build();

    /** The signatures of both sides and the digests of the record: what a cached MATCH stands for. */
    private Optional<String> matchKey(Path source, Path converted, ConversionRecord record) {
        Optional<String> sourceSignature = statSignature(source);
        Optional<String> artifactSignature = statSignature(converted);
        if (!sourceSignature.isPresent() || !artifactSignature.isPresent()) {
            return Optional.empty();
        }
        return Optional.of(sourceSignature.get() + "|" + artifactSignature.get() + "|"
                + record.getSourceSha256() + "|" + record.getArtifactSha256());
    }

    /** A conversion just recorded: both sides were hashed for the record, no need to hash them again. */
    private void rememberMatch(String sourcePath, String convertedPath, ConversionRecord record) {
        try {
            matchKey(requireLibraryEntry(sourcePath), requireLibraryEntry(convertedPath), record)
                    .ifPresent(key -> verifiedMatches.put(sourcePath + "|" + convertedPath, key));
        } catch (RuntimeException e) {
            LOGGER.debug("Conversion not remembered as verified: " + e.getMessage());
        }
    }

    /**
     * The identity of a library artefact, read as a file or as a tree according to its name.
     * Package-private and overridable: a test counts the artefacts hashed.
     */
    Optional<String> identityOf(Path artifact) {
        return kindOf(artifact.getFileName().toString()) == ConversionRecord.Kind.FILE
                ? contentDigest.ofFile(artifact)
                : contentDigest.ofTree(artifact);
    }

    /**
     * Resolves a name the client supplied against the library, refusing anything that is not a
     * direct child of it.
     *
     * <p>Uncertainty about two packs is a verdict; being asked about a file somewhere else on the
     * disk is not a question this is willing to answer. Without this, the two names below would let
     * a caller point the digests at arbitrary paths, and a verification endpoint would become a way
     * to probe the filesystem. The listing only ever offers names from one directory, so requiring
     * exactly that costs nothing legitimate.
     *
     * @throws IllegalArgumentException if the name is empty, or escapes the library folder, or names
     *                                  something nested inside it
     */
    private Path requireLibraryEntry(String name) {
        return libraryEntry(name).orElseThrow(
                () -> new IllegalArgumentException("Not an entry of the local library: " + name));
    }

    /**
     * The single authority turning a name into a path this service is willing to act on.
     *
     * <p>A library entry is <strong>a direct child of the library folder</strong>. That is not a
     * restriction invented here: the listing walks the folder one level deep, the client only ever
     * receives names taken from that listing, and every conversion returns a bare name. Anything
     * else — a nested path, an absolute one, a climb out and back in, {@code .} or {@code ..} — is
     * refused.
     *
     * <p>Refused, never repaired. A caller asking for the wrong thing is told no rather than handed
     * a different thing, because silently rewriting a path is how a caller ends up acting on
     * something it did not name.
     *
     * <p>Containment is measured against the <em>configured</em> root, normalised lexically and not
     * resolved through links. A library that a user has placed behind a symbolic link is a perfectly
     * ordinary setup and stays supported; resolving the root to its real path would break it for no
     * security gain, since the question is whether an <em>entry</em> leaves the library, not where
     * the library itself lives.
     *
     * <p>Which is why lexical containment is not the whole check. An entry that already exists is
     * examined with {@code NOFOLLOW_LINKS} and refused if it is a symbolic link, an NTFS junction or
     * any other special entry: those are lexically direct children while pointing somewhere else
     * entirely, and a recursive delete would follow one straight out of the library. Junctions in
     * particular report {@code isSymbolicLink()} as false — measured in C7-2b — so {@code isOther()}
     * is what catches them.
     *
     * <p>An entry that does not exist yet is allowed: an upload and a conversion both have to name a
     * destination before creating it. The lexical rule still applies to it.
     */
    /**
     * The pack UUID a library entry declares (its metadata, read as the listing reads it), or empty
     * if the name is not a readable pack of the library.
     */
    public Optional<String> declaredUuid(String name) {
        return libraryEntry(name)
                .filter(path -> Files.exists(path, LinkOption.NOFOLLOW_LINKS))
                .flatMap(this::readPackFileCached)
                .map(pack -> pack.getMetadata().getUuid());
    }

    /** Whether {@code uuid} is an official pack (Luniistore), by the metadata databases. */
    public boolean isOfficialPack(String uuid) {
        return uuid != null && (databaseMetadataService.isOfficialPack(uuid)
                || databaseMetadataService.getPackMetadata(uuid).map(DatabasePackMetadata::isOfficial).orElse(false));
    }

    /** Whether the official database is loaded (it is empty until a first download succeeds). */
    public boolean isOfficialDatabaseAvailable() {
        return databaseMetadataService.isOfficialDatabaseAvailable();
    }

    /**
     * Whether STUdio knows {@code uuid} to be one of the user's own packs, hence <em>not</em> an
     * official one: the only packs that may be transferred between a Lunii and the library.
     *
     * <p>Not being in the official database is not enough: the database may be empty (never
     * downloaded, offline) or older than the pack. So a positive proof is required, and the one
     * kept is that the library holds the pack in the editor's own format: an archive ({@code .zip}
     * with a {@code story.json}) carrying this UUID, made by the editor, by the YouTube import or
     * uploaded as such. The Luniistore never ships a pack in that format: an official pack only
     * reaches the library as a raw or FS pack extracted from a Lunii. An archive the provenance
     * ledger records as converted from such a pack does not count, for that reason.
     *
     * <p>An archive is no proof either when:
     * <ul>
     *   <li>its name is a conversion output's ({@code <uuid>.converted_<millis>.zip}), whatever the
     *   ledger says: conversions made before the ledger, or whose record failed, are not in it;</li>
     *   <li>the provenance ledger cannot be read ({@code INVALID}): none is, since none can be told
     *   apart from a conversion;</li>
     *   <li>its UUID is in {@link DeviceSourcedPackStore} (a pack copied from a Lunii, or converted
     *   from a raw or FS pack, without being proven the user's at the time): the UUID is marked,
     *   not the file, so a converted archive renamed (downloaded and uploaded again, "save as" in
     *   the editor) is no proof.</li>
     * </ul>
     *
     * <p>Rejected as proofs, because an official pack can end up in them: the unofficial database
     * (filled from every archive of the library, converted ones included, while the official
     * database was empty or stale) and the device records of {@code device-packs.json} (written for
     * any pack matched by UUID with the library, extracted ones included).
     *
     * <p>Fail-closed: anything that cannot be read is no proof.
     */
    public boolean isKnownHomemadePack(String uuid) {
        if (uuid == null || isOfficialPack(uuid)) {
            return false;
        }
        if (deviceSourced.isMarkedOrUnreadable(uuid)) {
            return false;
        }
        if (provenanceStore.state() == ConversionProvenanceStore.State.INVALID) {
            LOGGER.warn("The provenance database cannot be read: no archive proves pack " + uuid + " to be the user's");
            return false;
        }
        return !proofArchives(uuid).isEmpty();
    }

    /**
     * The archives of the library that prove {@code uuid} to be one of the user's packs (see
     * {@link #isKnownHomemadePack}, whose other conditions are not checked here).
     */
    private List<Path> proofArchives(String uuid) {
        String wanted = uuid.toLowerCase(Locale.ROOT);
        Path root = Paths.get(libraryPath());
        if (!Files.isDirectory(root)) {
            return new ArrayList<>();
        }
        try (Stream<Path> paths = Files.list(root)) {
            return paths
                    .filter(path -> !isStagingEntry(path))
                    // Case-sensitive, as readPackFile, which reads nothing else as an archive
                    .filter(path -> path.getFileName().toString().endsWith(".zip"))
                    .filter(path -> !isConversionName(path.getFileName().toString()))
                    .filter(LibraryService::isPlainEntry)
                    .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> readPackFileCached(path)
                            .map(pack -> pack.getMetadata().getUuid())
                            .map(declared -> declared.toLowerCase(Locale.ROOT).equals(wanted))
                            .orElse(false))
                    .filter(path -> !convertedFromAnotherFormat(path))
                    .collect(Collectors.toList());
        } catch (IOException | UncheckedIOException e) {
            LOGGER.warn("Cannot tell whether pack " + uuid + " is one of the user's own: the library could not be read", e);
            return new ArrayList<>();
        }
    }

    private static boolean isConversionName(String name) {
        return CONVERSION_OUTPUT_NAME.matcher(name).matches();
    }

    /**
     * Whether the library entry {@code name} (the pack {@code uuid}, one of the user's) may be the
     * source of a transfer to a Lunii. An archive may: it is the editor's format. A raw or FS pack
     * may only if the provenance ledger links it to an archive proving the pack to be the user's
     * ({@link #verifyConversion}): a folder renamed by hand to the UUID of one of the user's packs
     * is not that pack. Reads both in full: only called when a transfer is asked for.
     */
    public boolean isProvenSendSource(String name, String uuid) {
        if (name.endsWith(".zip")) {
            return true;
        }
        for (Path archive : proofArchives(uuid)) {
            if (verifyConversion(archive.getFileName().toString(), name, true) == ProvenanceVerdict.MATCH) {
                return true;
            }
        }
        return false;
    }

    /**
     * Why no archive can prove anything at the moment, naming the file at fault, or empty. In
     * French: shown as is to the user.
     */
    public Optional<String> proofDatabaseProblem() {
        if (!deviceSourced.isReadable()) {
            return Optional.of("Le fichier " + DeviceSourcedPackStore.storePath().toAbsolutePath()
                    + " est illisible : aucun pack n'est reconnu comme un des vôtres tant qu'il n'est pas"
                    + " réparé, déplacé ou supprimé.");
        }
        if (provenanceStore.state() == ConversionProvenanceStore.State.INVALID) {
            return Optional.of("Le fichier " + ConversionProvenanceStore.storePath().toAbsolutePath()
                    + " est illisible : aucun pack n'est reconnu comme un des vôtres tant qu'il n'est pas"
                    + " réparé, déplacé ou supprimé.");
        }
        return Optional.empty();
    }

    /**
     * Whether the editor may open the archive {@code name}: not an official pack, not a pack marked
     * as possibly coming from a Lunii, and not the conversion output of a pack not proven to be the
     * user's. Opening it and saving it under a new UUID (the editor renews UUIDs) would otherwise
     * make an archive of an official pack that looks like one of the user's.
     */
    public boolean mayOpenInEditor(String name) {
        return !editorRefusal(name).isPresent();
    }

    /** Why the editor may not open the archive {@code name} (see {@link #mayOpenInEditor}), in French. */
    public Optional<String> editorRefusal(String name) {
        Optional<String> declared = declaredUuid(name);
        if (!declared.isPresent()) {
            return Optional.empty();
        }
        String uuid = declared.get();
        String refused = "Le pack " + name + " est un pack officiel, ou peut venir d'une Lunii :"
                + " STUdio ne l'ouvre pas dans l'éditeur.";
        if (isOfficialPack(uuid)) {
            return Optional.of(refused);
        }
        if (!deviceSourced.isReadable()) {
            // Fail-closed: whether the pack is marked cannot be told
            return Optional.of("Le fichier " + DeviceSourcedPackStore.storePath().toAbsolutePath()
                    + " est illisible : STUdio n'ouvre pas " + name + " dans l'éditeur tant qu'il n'est pas"
                    + " réparé, déplacé ou supprimé.");
        }
        if (deviceSourced.isMarkedOrUnreadable(uuid)) {
            return Optional.of(refused);
        }
        return !isConversionName(name) || isKnownHomemadePack(uuid) ? Optional.empty() : Optional.of(refused);
    }

    // ------------------------------------------------- library check at startup

    private volatile boolean libraryCheckPending;
    private volatile boolean libraryCheckFailed;

    /** Delay before the library check is tried again after a failure. */
    static final long LIBRARY_CHECK_RETRY_MS = 60_000;

    /**
     * Whether transfers must wait for the library check (running, or failed). In French, why. After
     * a failure, asking starts the check again.
     */
    public Optional<String> libraryCheckProblem() {
        if (libraryCheckFailed) {
            startLibraryCheck();
            Optional<String> file = proofDatabaseProblem();
            return Optional.of(file.orElse("La vérification de la bibliothèque a échoué (voir le journal) : par"
                    + " précaution, aucun pack n'est transféré.") + " Elle est relancée : réessayez dans un instant.");
        }
        if (libraryCheckPending) {
            return Optional.of("Vérification de la bibliothèque en cours : réessayez dans un instant.");
        }
        return Optional.empty();
    }

    /**
     * Starts the library check in the background (never blocks the caller); transfers are refused
     * until it is done. See {@link #checkLibrary()}.
     */
    public synchronized void startLibraryCheck() {
        if (libraryCheckPending) {
            return;
        }
        libraryCheckPending = true;
        Thread thread = new Thread(() -> {
            try {
                checkLibrary();
                libraryCheckFailed = false;
            } catch (IOException | RuntimeException e) {
                LOGGER.error("The library check failed: transfers are refused until it succeeds", e);
                libraryCheckFailed = true;
                scheduleLibraryCheckRetry();
            } finally {
                libraryCheckPending = false;
            }
        }, "library-check");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * Marks the packs of the library that may come from a Lunii, as found before the marks existed
     * (idempotent: an entry already digested, unchanged since, is not read again):
     * <ul>
     *   <li>every raw or FS pack whose name is not a conversion output's: extracted from a Lunii,
     *   or uploaded as such;</li>
     *   <li>every conversion output the ledger records as converted from a raw or FS pack;</li>
     *   <li>every conversion output the ledger does not know, when the library also holds a raw or
     *   FS pack (not a conversion output) of the same UUID.</li>
     * </ul>
     * Archives of the user's own and their conversions (recorded from an archive, or alone with
     * their UUID) are left alone, and so is any pack proven to be the user's (same exception as the
     * other marks). The price: an archive renamed from the conversion of an extracted official pack
     * before any of this existed passes for a proof; the official database still refuses that pack
     * if it lists it.
     *
     * @throws IOException if a mark could not be stored
     */
    private void scheduleLibraryCheckRetry() {
        Thread retry = new Thread(() -> {
            try {
                Thread.sleep(LIBRARY_CHECK_RETRY_MS);
            } catch (InterruptedException e) {
                return;
            }
            if (libraryCheckFailed) {
                startLibraryCheck();
            }
        }, "library-check-retry");
        retry.setDaemon(true);
        retry.start();
    }

    void checkLibrary() throws IOException {
        // Nothing is marked while the ledger cannot be read (the check fails, and is tried again later)
        requireReadableLedger();
        Path root = Paths.get(libraryPath());
        if (!Files.isDirectory(root)) {
            return;
        }
        List<Path> entries;
        try (Stream<Path> paths = Files.list(root)) {
            entries = paths.filter(path -> !isStagingEntry(path)).filter(LibraryService::isPlainEntry)
                    .collect(Collectors.toList());
        }
        Map<Path, String> uuids = new HashMap<>();
        Set<String> rawOrFsUuids = new HashSet<>();
        for (Path entry : entries) {
            Optional<String> uuid = readPackFileCached(entry).map(pack -> pack.getMetadata().getUuid());
            if (!uuid.isPresent()) {
                continue;
            }
            String lower = uuid.get().toLowerCase(Locale.ROOT);
            uuids.put(entry, lower);
            if (!entry.getFileName().toString().endsWith(".zip") && !isConversionName(entry.getFileName().toString())) {
                rawOrFsUuids.add(lower);
            }
        }
        for (Map.Entry<Path, String> e : uuids.entrySet()) {
            String name = e.getKey().getFileName().toString();
            boolean mark;
            if (!isConversionName(name)) {
                mark = !name.endsWith(".zip");
            } else {
                Optional<ConversionRecord> record = provenanceStore.find(name);
                mark = record.isPresent()
                        ? record.get().getSourceName() == null || !record.get().getSourceName().endsWith(".zip")
                        : rawOrFsUuids.contains(e.getValue());
            }
            // Same exception as the other marks: a pack proven to be the user's (an archive of it made
            // with STUdio) is not marked, or the user's own pack extracted once would be blocked for good
            if (mark) {
                // Read again for each mark: the ledger may become unreadable meanwhile
                requireReadableLedger();
            }
            if (mark && !isKnownHomemadePack(e.getValue())) {
                markEntry(e.getKey(), e.getValue(), DeviceSourcedPackStore.Reason.LIBRARY_CHECK);
            }
        }
    }

    /** Marks the pack {@code uuid} of a library entry, with the digests of its assets (once per content). */
    /**
     * Refuses to go on while the provenance ledger cannot be read: no archive is a proof then, and a
     * mark set now (never removed) would block for good packs that do have their archive.
     */
    private void requireReadableLedger() {
        if (provenanceStore.state() == ConversionProvenanceStore.State.INVALID) {
            throw new StoryTellerException(StoryTellerException.Reason.INVALID_REQUEST,
                    proofDatabaseProblem().orElse("Le fichier " + ConversionProvenanceStore.storePath().toAbsolutePath()
                            + " est illisible.") + " L'opération est refusée.");
        }
    }

    private void markEntry(Path entry, String uuid, DeviceSourcedPackStore.Reason reason) throws IOException {
        String name = entry.getFileName().toString();
        Optional<String> signature = statSignature(entry);
        if (signature.isPresent() && deviceSourced.isMarkedOrUnreadable(uuid)
                && signature.equals(deviceSourced.scannedSignature(name))) {
            return;
        }
        Set<String> digests;
        try {
            digests = PackAssetDigests.of(entry);
        } catch (IOException | RuntimeException e) {
            // The UUID is marked all the same: its content just cannot be recognised elsewhere
            LOGGER.warn("Cannot digest the assets of " + entry + ": only its UUID is marked", e);
            digests = new HashSet<>();
        }
        deviceSourced.mark(uuid, reason, digests, signature.isPresent() ? name : null, signature.orElse(null));
    }

    /**
     * Marks {@code uuid} as possibly coming from a Lunii, unless it is proven to be the user's right
     * now: the mark is never removed, and the user's own pack copied back from their Lunii, or
     * converted from its FS version, must not be blocked for good.
     *
     * @throws IOException if the mark could not be stored
     */
    void markUnlessHomemade(String uuid, DeviceSourcedPackStore.Reason reason) throws IOException {
        markUnlessHomemade(uuid, reason, new Path[0]);
    }

    /** Same, with the digests of the assets of these packs (library entries or temporary outputs). */
    private void markUnlessHomemade(String uuid, DeviceSourcedPackStore.Reason reason, Path... packs) throws IOException {
        requireReadableLedger();
        if (isKnownHomemadePack(uuid)) {
            return;
        }
        Set<String> digests = new HashSet<>();
        for (Path pack : packs) {
            try {
                digests.addAll(PackAssetDigests.of(pack));
            } catch (IOException | RuntimeException e) {
                LOGGER.warn("Cannot digest the assets of " + pack + ": only its UUID is marked", e);
            }
        }
        deviceSourced.mark(uuid, reason, digests, null, null);
    }

    /**
     * Called when a pack is about to be copied from a Lunii into the library. The extraction guard
     * only lets through packs proven to be the user's, which are not marked: this is the safety net
     * for a pack that would go through otherwise.
     *
     * @throws IOException if the mark could not be stored: the extraction must not go on
     */
    public void recordExtractedFromDevice(String uuid) throws IOException {
        markUnlessHomemade(uuid, DeviceSourcedPackStore.Reason.EXTRACTED);
    }

    /** Whether the provenance ledger records this archive as converted from a raw or FS pack. */
    private boolean convertedFromAnotherFormat(Path archive) {
        return provenanceStore.find(archive.getFileName().toString())
                .map(record -> record.getSourceName() == null
                        || !record.getSourceName().toLowerCase(Locale.ROOT).endsWith(".zip"))
                .orElse(false);
    }

    public Optional<Path> libraryEntry(String name) {
        if (name == null || name.trim().isEmpty()) {
            return Optional.empty();
        }
        Path libraryRoot = Paths.get(libraryPath()).toAbsolutePath().normalize();
        Path resolved;
        try {
            resolved = libraryRoot.resolve(name).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            LOGGER.warn("Not a usable library entry name: " + name);
            return Optional.empty();
        }
        // Windows device names (NUL, CON.zip, COM1…) and names with a trailing dot or space, which
        // Win32 strips and so turns into an alias of another entry. Refused everywhere, so that a
        // library behaves the same on every system.
        String last = resolved.getFileName() == null ? "" : resolved.getFileName().toString();
        if (last.matches("(?i)(CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9])(\\..*)?") || last.endsWith(".") || last.endsWith(" ")) {
            LOGGER.warn("Refused a library entry name that Windows reserves or rewrites: " + name);
            return Optional.empty();
        }
        if (!libraryRoot.equals(resolved.getParent())) {
            LOGGER.warn("Refused a name that is not a direct entry of the local library: " + name);
            return Optional.empty();
        }
        try {
            BasicFileAttributes attributes = Files.readAttributes(resolved, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || attributes.isOther()) {
                LOGGER.warn("Refused a library entry that is a link or a special entry: " + name);
                return Optional.empty();
            }
        } catch (NoSuchFileException absent) {
            // A destination that does not exist yet. The lexical rule above already holds.
        } catch (IOException e) {
            LOGGER.warn("Could not examine a library entry, refusing it: " + name, e);
            return Optional.empty();
        }
        return Optional.of(resolved);
    }

    /**
     * The identifier a conversion output is named after, refused unless it really is one.
     *
     * <p>The name of every converted artefact starts with the pack's UUID, and that UUID comes from
     * the pack's own content — from a {@code story.json} for an archive, from a folder name for an
     * fs pack. It is therefore not trusted input, and a value containing a separator would compose a
     * destination path outside the library before anything else had a chance to object.
     *
     * <p>Checked by parsing it as a UUID rather than by looking for dangerous characters. A blacklist
     * only refuses what it was told to think of; this states what is required. And it requires
     * nothing new: {@code BinaryStoryPackWriter} and {@code FsStoryPackWriter} already call
     * {@code UUID.fromString} on these values, as does the device driver in five places. All this
     * does is ask the question before a path is built rather than after.
     */
    private static String requirePackUuid(String uuid) {
        if (uuid == null) {
            throw new IllegalArgumentException("A pack UUID is required to name a conversion");
        }
        try {
            UUID.fromString(uuid);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Not a usable pack UUID: " + uuid, e);
        }
        return uuid;
    }

    /**
     * The content identity of a library artefact used as a conversion source.
     *
     * <p>Package-private and overridable so a test can make the source change between the two
     * observations that bracket a conversion, deterministically and without timing.
     */
    Optional<String> sourceIdentity(String packPath) {
        Path source = requireLibraryEntry(packPath);
        return kindOf(packPath) == ConversionRecord.Kind.FILE
                ? contentDigest.ofFile(source)
                : contentDigest.ofTree(source);
    }

    /** A library artefact is a file when its name says so, and a tree otherwise. */
    private static ConversionRecord.Kind kindOf(String name) {
        return name.endsWith(".zip") || name.endsWith(".pack")
                ? ConversionRecord.Kind.FILE
                : ConversionRecord.Kind.TREE;
    }

    /**
     * Writes down what this conversion was made from, once the artefact is installed and only if
     * that can be said truthfully.
     *
     * <p>The source is observed twice, before the conversion reads it and again now, and a record is
     * written only if the two observations are identical. Observing once would not do. Observe only
     * before, and a source edited during the conversion is recorded as the one that produced an
     * artefact made from something else. Observe only after, and the opposite: the edited source is
     * recorded, so later it will match, and an artefact that did not come from it is reused without
     * a word — the silent wrong transfer this whole line of work exists to prevent.
     *
     * <p>What the bracket establishes is narrower than it may look, and worth stating plainly: two
     * stable observations of the source, taken before and after the whole conversion, were equal. It
     * is not a filesystem transaction, and it does not prove that the bytes hashed are the bytes the
     * converter consumed — a change followed by an exact restoration inside the window is invisible
     * to it. It does close the two ordinary races: a source edited during the conversion and left
     * edited, and a source edited before the final observation.
     *
     * <p>Nothing here can make a conversion fail. The artefact is installed before this runs, and
     * every way of failing to describe it — an unstable source, an unreadable artefact, a ledger
     * that cannot be written — ends the same way: a log line, no record, and the conversion returned
     * to the caller exactly as it would have been. The artefact simply stays unproven, which is what
     * every artefact in every library is today.
     */
    private Optional<ConversionRecord> recordProvenance(String packPath, Optional<String> sourceBefore, Path artifact,
                                                        String targetFormat) {
        try {
            String artifactName = artifact.getFileName().toString();
            if (!sourceBefore.isPresent()) {
                LOGGER.warn("No provenance for `" + artifactName + "`: the source could not be read"
                        + " before the conversion");
                return Optional.empty();
            }
            Optional<String> sourceAfter = sourceIdentity(packPath);
            if (!sourceAfter.isPresent()) {
                LOGGER.warn("No provenance for `" + artifactName + "`: the source could not be read"
                        + " after the conversion");
                return Optional.empty();
            }
            if (!sourceBefore.get().equals(sourceAfter.get())) {
                LOGGER.warn("No provenance for `" + artifactName + "`: `" + packPath + "` changed"
                        + " while it was being converted, so it cannot be recorded as the source");
                return Optional.empty();
            }
            ConversionRecord.Kind artifactKind = kindOf(artifactName);
            Optional<String> artifactDigest = identityOf(artifact);
            if (!artifactDigest.isPresent()) {
                LOGGER.warn("No provenance for `" + artifactName + "`: the artefact could not be read");
                return Optional.empty();
            }
            BasicFileAttributes attributes = Files.readAttributes(artifact, BasicFileAttributes.class);
            ConversionRecord record = new ConversionRecord(
                    Paths.get(packPath).getFileName().toString(), kindOf(packPath), sourceBefore.get(),
                    artifactKind, artifactDigest.get(), attributes.size(),
                    attributes.lastModifiedTime().toMillis(), targetFormat, ApplicationVersion.current());
            // A few attempts: Windows may hold the ledger for a moment (indexer, antivirus)
            for (int attempt = 1; attempt <= 3; attempt++) {
                if (provenanceStore.record(artifactName, record)) {
                    return Optional.of(record);
                }
                if (attempt < 3) {
                    Thread.sleep(100);
                }
            }
            LOGGER.warn("No provenance for `" + artifactName + "`: the provenance database could"
                    + " not be written");
            return Optional.empty();
        } catch (IOException | RuntimeException e) {
            LOGGER.error("Failed to record provenance for a conversion that succeeded", e);
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    public boolean addPackFile(String destPath, String uploadedFilePath) {
        return addPackFile(destPath, uploadedFilePath, false);
    }

    /**
     * @param homemadeConfirmed the user said that a pack in the Lunii's own format is their creation;
     *                          without it, such a pack is refused with HOMEMADE_CONFIRMATION_REQUIRED
     */
    public boolean addPackFile(String destPath, String uploadedFilePath, boolean homemadeConfirmed) {
        Path work = null;
        try {
            // Copy temporary file to local library
            File src = new File(uploadedFilePath);
            Optional<Path> destination = libraryEntry(destPath);
            if (!destination.isPresent()) {
                // Refused before anything is deleted, moved or created.
                return false;
            }
            File dest = destination.get().toFile();
            if (dest.isDirectory()) {
                // A pack folder of the same name: not something an upload replaces.
                return false;
            }
            if (destPath.toLowerCase(Locale.ROOT).endsWith(".zip")) {
                work = createTempDirectory("import-");
                Path uploaded = src.toPath();
                src = archiveImport.normalise(uploaded, dest.getName(), homemadeConfirmed, work).toFile();
                if (!src.toPath().equals(uploaded)) {
                    Files.deleteIfExists(uploaded);
                }
            }
            // Before it is in the library: an archive holding the content of a pack that may come
            // from a Lunii (the editor saves it under a new UUID) is no proof of a pack of the user's
            markIfDeviceSourced(src.toPath(), destPath);
            // Replaced in one step: deleting first lost the existing pack if the move then failed
            // (full disk, process killed). Across volumes, copied beside it under a staging name.
            try {
                Files.move(src.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException acrossVolumes) {
                Path staging = dest.toPath().resolveSibling(STAGING_PREFIX + dest.getName() + "." + UUID.randomUUID());
                try {
                    Files.copy(src.toPath(), staging);
                    Files.move(staging, dest.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } finally {
                    Files.deleteIfExists(staging);
                }
                Files.deleteIfExists(src.toPath());
            }
            return true;
        } catch (IOException e) {
            LOGGER.error("Failed to add pack to local library", e);
            throw new RuntimeException(e);
        } finally {
            deleteQuietly(work);
        }
    }

    /**
     * Why a pack in the Lunii's own format does not enter the library, if it does not. Such a file
     * may as well be the copy of a pack bought from Lunii: an official pack is refused by its UUID,
     * or by the 8 digits a pack folder is named after on the Lunii, and so is one already known to
     * come from a Lunii. While the official packs are not known, nothing can be told apart.
     */
    private Optional<String> luniiPackRefusal(String uuid) {
        if (!isOfficialDatabaseAvailable()) {
            return Optional.of("il est au format Lunii, et la base des packs officiels n'a pas encore pu être téléchargée."
                    + " Vérifiez la connexion à Internet, puis réessayez.");
        }
        if (isOfficialPack(uuid) || databaseMetadataService.isOfficialShortId(uuid.substring(uuid.length() - 8))) {
            return Optional.of("c'est un pack officiel de Lunii.");
        }
        if (deviceSourced.isMarkedOrUnreadable(uuid)) {
            return Optional.of("ce pack vient d'une Lunii, et rien ne prouve que vous l'avez créé.");
        }
        return Optional.empty();
    }

    /**
     * Marks the pack of a file entering the library when it may come from a Lunii: an archive that
     * shares an asset with a marked pack, a raw pack not proven to be the user's.
     *
     * @throws IOException if a mark could not be stored: the file must not enter the library
     */
    /** The digests of the assets of an archive. Package-private and overridable: a test counts them. */
    Set<String> archiveAssetDigests(Path archive) throws IOException {
        return PackAssetDigests.ofArchive(archive);
    }

    private void markIfDeviceSourced(Path file, String name) throws IOException {
        if (name.endsWith(".zip")) {
            if (!deviceSourced.isReadable() || !deviceSourced.hasMarkedAssets()) {
                // Nothing is proven while the marks cannot be read, and nothing can be recognised
                // while no content is marked: the archive is not read at all
                return;
            }
            Set<String> digests;
            try {
                digests = archiveAssetDigests(file);
            } catch (IOException | RuntimeException e) {
                LOGGER.warn("Cannot digest the assets of the archive added as " + name, e);
                return;
            }
            if (!deviceSourced.sharesAssetWithMarked(digests)) {
                return;
            }
            StoryPackMetadata metadata;
            try {
                metadata = new ArchiveStoryPackReader().readMetadata(file);
            } catch (IOException | RuntimeException e) {
                metadata = null;
            }
            if (metadata == null || metadata.getUuid() == null) {
                // Its UUID cannot be marked: the archive does not enter the library
                throw new StoryTellerException(StoryTellerException.Reason.INVALID_REQUEST,
                        "L'archive " + name + " contient des fichiers d'un pack qui peut venir d'une Lunii, et son"
                                + " identifiant ne peut pas être lu : elle n'est pas ajoutée à la bibliothèque.");
            }
            LOGGER.warn("The archive added as " + name + " holds the content of a pack that may come from a Lunii");
            deviceSourced.mark(metadata.getUuid(), DeviceSourcedPackStore.Reason.SAME_CONTENT, digests, null, null);
        } else if (name.endsWith(".pack")) {
            StoryPackMetadata metadata;
            try (FileInputStream fis = new FileInputStream(file.toFile())) {
                metadata = new BinaryStoryPackReader().readMetadata(fis);
            } catch (IOException | RuntimeException e) {
                return;
            }
            if (metadata != null && metadata.getUuid() != null) {
                markUnlessHomemade(metadata.getUuid(), DeviceSourcedPackStore.Reason.UPLOADED_RAW);
            }
        }
    }

    public boolean deletePack(String packPath) {
        File libraryFolder = new File(libraryPath());
        if (!libraryFolder.exists() || !libraryFolder.isDirectory()) {
            return false;
        } else {
            try {
                Optional<Path> entry = libraryEntry(packPath);
                if (!entry.isPresent()) {
                    // The log below used to claim this while only checking that the file existed —
                    // which one outside the folder does too. Now the claim is true.
                    LOGGER.error("Cannot remove pack from library because it is not in the folder");
                    return false;
                }
                File packFile = entry.get().toFile();
                if (packFile.exists()) {
                    FileUtils.forceDelete(packFile);
                    return true;
                } else {
                    LOGGER.error("Cannot remove pack from library because it is not in the folder");
                    return false;
                }
            } catch (IOException e) {
                LOGGER.error("Failed to remove pack from library", e);
                return false;
            }
        }
    }

    // ------------------------------------------------------------------ purge of old packs

    /**
     * Names STUdio gives its own conversion outputs: {@code <uuid>.converted_<millis>}, followed by
     * {@code .pack} or {@code .zip} when the output is a file. The same convention as
     * {@code isConversionOutput} in {@code utils/packs.js}, with one more requirement: the UUID in
     * the name must be the one the entry's own metadata declares.
     */
    private static final Pattern CONVERSION_OUTPUT_NAME =
            Pattern.compile("^([0-9a-fA-F-]{36})\\.converted_(\\d+)(\\.pack|\\.zip)?$");

    /** One parsed library entry, as the purge looks at it. */
    private static final class PurgeEntry {
        private final LibraryPack pack;
        private final String name;
        private final String format;
        /** The millis in a conversion output's name, or -1 for anything that is not one. */
        private final long conversionStamp;

        private PurgeEntry(LibraryPack pack) {
            this.pack = pack;
            this.name = pack.getPath().getFileName().toString();
            this.format = pack.getMetadata().getFormat();
            Matcher m = CONVERSION_OUTPUT_NAME.matcher(name);
            this.conversionStamp = m.matches() && m.group(1).equalsIgnoreCase(pack.getMetadata().getUuid())
                    ? parseStamp(m.group(2))
                    : -1;
        }

        private boolean isConversion() {
            return conversionStamp >= 0;
        }

        private static long parseStamp(String digits) {
            try {
                return Long.parseLong(digits);
            } catch (NumberFormatException e) {
                return -1;
            }
        }
    }

    /** Most recent first: by modification time as the listing sorts, then by name stamp, then name. */
    private static final Comparator<PurgeEntry> MOST_RECENT_FIRST = Comparator
            .comparingLong((PurgeEntry e) -> e.pack.getTimestamp())
            .thenComparingLong(e -> e.conversionStamp)
            .thenComparing(e -> e.name)
            .reversed();

    /**
     * The library entries that serve no purpose any more. Nothing is deleted here.
     *
     * <p>The rule, for the entries of one pack UUID:
     * <ul>
     * <li><b>SUPERSEDED</b> (selected): a conversion output for which another conversion output of the
     * same format is more recent both by modification time — which is what the library listing and
     * the drop on a device use to pick the one they send — and by the timestamp STUdio wrote in its
     * name. When those two orders disagree nothing is proposed: which one is "the old one" is then
     * not something this can state.</li>
     * <li><b>SOURCE_CHANGED</b> (selected): the most recent conversion output of its format, whose
     * provenance record still describes it exactly (its digest is recomputed) and proves it was made
     * from content that no other entry of the pack holds any more, while at least one source (an
     * entry that is not a conversion output) is present to make a fresh one from. A missing record,
     * an unreadable entry or any doubt leaves it alone: unknown provenance is never a reason to
     * purge.</li>
     * <li><b>DUPLICATE_SOURCE</b> (not selected): a source file older than another source of the same
     * format holding exactly the same bytes (same size, then same SHA-256).</li>
     * </ul>
     *
     * <p>Never proposed: the most recent source of each format (the current archive in particular),
     * a source whose content differs from every other (an older version the user may want), the
     * most recent conversion of each format unless its provenance proves it stale, and any entry
     * that would leave its pack with nothing at all. Entries that cannot be parsed are not packs as
     * far as the library is concerned, and are never touched.
     *
     * <p>Establishing SOURCE_CHANGED and DUPLICATE_SOURCE reads artefacts in full, so this is only
     * ever called on demand, never while listing.
     */
    public List<PurgeCandidate> purgeCandidates() {
        List<PurgeEntry> entries;
        Path root = Paths.get(libraryPath());
        if (!Files.isDirectory(root)) {
            return new ArrayList<>();
        }
        // Files.list, not Files.walk: walk stats each entry and fails as a whole when one is
        // removed meanwhile (see packs())
        try (Stream<Path> paths = Files.list(root)) {
            entries = paths
                    .filter(path -> !path.equals(root))
                    .filter(path -> !isStagingEntry(path))
                    // Only what deletePack could remove: a link (or junction) followed here would be
                    // hashed as its target and could count as the copy kept while the real file goes
                    .filter(LibraryService::isPlainEntry)
                    .map(this::readPackFileCached)
                    .filter(Optional::isPresent)
                    .map(Optional::get)
                    .filter(p -> p.getMetadata().getUuid() != null && p.getMetadata().getFormat() != null)
                    .map(PurgeEntry::new)
                    .collect(Collectors.toList());
        } catch (IOException e) {
            LOGGER.error("Failed to read packs from local library", e);
            throw new RuntimeException(e);
        }

        List<PurgeCandidate> candidates = new ArrayList<>();
        Map<String, List<PurgeEntry>> byUuid = entries.stream()
                .collect(Collectors.groupingBy(e -> e.pack.getMetadata().getUuid().toLowerCase(Locale.ROOT)));
        for (List<PurgeEntry> group : byUuid.values()) {
            candidates.addAll(purgeCandidatesOf(group));
        }
        candidates.sort(Comparator.comparing((PurgeCandidate c) -> c.getTitle() == null ? c.getUuid() : c.getTitle())
                .thenComparing(PurgeCandidate::getPath));
        return candidates;
    }

    private List<PurgeCandidate> purgeCandidatesOf(List<PurgeEntry> group) {
        Map<PurgeEntry, PurgeCandidate.Reason> reasons = new LinkedHashMap<>();
        Map<PurgeEntry, PurgeEntry> keptFor = new HashMap<>();
        Map<PurgeEntry, Optional<String>> digests = new HashMap<>();

        // Conversion outputs, by format
        Map<String, List<PurgeEntry>> conversions = group.stream().filter(PurgeEntry::isConversion)
                .collect(Collectors.groupingBy(e -> e.format));
        List<PurgeEntry> latestConversions = new ArrayList<>();
        for (List<PurgeEntry> sameFormat : conversions.values()) {
            sameFormat.sort(MOST_RECENT_FIRST);
            PurgeEntry latest = sameFormat.get(0);
            latestConversions.add(latest);
            for (PurgeEntry older : sameFormat.subList(1, sameFormat.size())) {
                if (latest.conversionStamp > older.conversionStamp
                        && latest.pack.getTimestamp() > older.pack.getTimestamp()) {
                    reasons.put(older, PurgeCandidate.Reason.SUPERSEDED);
                    keptFor.put(older, latest);
                }
            }
        }

        List<PurgeEntry> sources = group.stream().filter(e -> !e.isConversion()).collect(Collectors.toList());

        // The most recent conversion of each format, when its provenance proves it stale
        if (!sources.isEmpty()) {
            for (PurgeEntry latest : latestConversions) {
                Optional<ConversionRecord> record = provenanceStore.find(latest.name);
                if (!record.isPresent()) {
                    continue;
                }
                Optional<String> artifact = digests.computeIfAbsent(latest, this::digestOf);
                if (!artifact.isPresent() || !artifact.get().equals(record.get().getArtifactSha256())) {
                    // The record does not describe what is on disk now: nothing is proven.
                    continue;
                }
                boolean doubt = false;
                PurgeEntry origin = null;
                // Sources first, most recent first: the usual origin is found after one read. Every
                // other entry counts, superseded ones included — an origin still present anywhere
                // means this conversion is not stale.
                List<PurgeEntry> others = new ArrayList<>(group);
                others.sort(Comparator.comparing(PurgeEntry::isConversion).thenComparing(MOST_RECENT_FIRST));
                for (PurgeEntry other : others) {
                    if (other == latest) {
                        continue;
                    }
                    Optional<String> digest = digests.computeIfAbsent(other, this::digestOf);
                    if (!digest.isPresent()) {
                        doubt = true;
                        break;
                    }
                    if (digest.get().equals(record.get().getSourceSha256())) {
                        origin = other;
                        break;
                    }
                }
                if (!doubt && origin == null) {
                    reasons.put(latest, PurgeCandidate.Reason.SOURCE_CHANGED);
                    sources.stream().sorted(MOST_RECENT_FIRST).findFirst()
                            .ifPresent(source -> keptFor.put(latest, source));
                }
            }
        }

        // Older sources byte-identical to a more recent one of the same format
        Map<String, List<PurgeEntry>> sourcesByFormat = sources.stream().collect(Collectors.groupingBy(e -> e.format));
        for (List<PurgeEntry> sameFormat : sourcesByFormat.values()) {
            sameFormat.sort(MOST_RECENT_FIRST);
            for (int i = 1; i < sameFormat.size(); i++) {
                PurgeEntry older = sameFormat.get(i);
                for (PurgeEntry newer : sameFormat.subList(0, i)) {
                    if (reasons.containsKey(newer) || sizeOf(newer) != sizeOf(older)) {
                        continue;
                    }
                    Optional<String> a = digests.computeIfAbsent(older, this::digestOf);
                    Optional<String> b = digests.computeIfAbsent(newer, this::digestOf);
                    if (a.isPresent() && b.isPresent() && a.get().equals(b.get())) {
                        reasons.put(older, PurgeCandidate.Reason.DUPLICATE_SOURCE);
                        keptFor.put(older, newer);
                        break;
                    }
                }
            }
        }

        // Never the last copy of a pack. The rules above cannot get here; this does not rely on it.
        if (reasons.size() >= group.size()) {
            LOGGER.warn("Purge would leave pack `" + group.get(0).pack.getMetadata().getUuid()
                    + "` with nothing, proposing nothing for it");
            return new ArrayList<>();
        }

        String uuid = group.get(0).pack.getMetadata().getUuid();
        String title = databaseMetadataService.getPackMetadata(uuid)
                .map(DatabasePackMetadata::getTitle)
                .orElse(group.get(0).pack.getMetadata().getTitle());
        return reasons.entrySet().stream()
                .map(e -> new PurgeCandidate(e.getKey().name, uuid, title, e.getKey().format,
                        sizeOf(e.getKey()), e.getKey().pack.getTimestamp(), e.getValue(),
                        Optional.ofNullable(keptFor.get(e.getKey())).map(k -> k.name).orElse(null)))
                .collect(Collectors.toList());
    }

    private Optional<String> digestOf(PurgeEntry entry) {
        return identityOf(entry.pack.getPath());
    }

    /** A regular file or folder, not a symbolic link, junction or other reparse point. */
    private static boolean isPlainEntry(Path path) {
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return !attributes.isSymbolicLink() && !attributes.isOther();
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * What a purge compares before and after checking the candidates: size and modification time of
     * a file; for a folder, the same for every file in it. Empty if it cannot be read.
     */
    private static Optional<String> fingerprint(Path path) {
        try {
            if (!isPlainEntry(path)) {
                return Optional.empty();
            }
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                return Optional.of(a.size() + ":" + a.lastModifiedTime().toMillis());
            }
            try (Stream<Path> files = Files.walk(path)) {
                return Optional.of(files.sorted()
                        .map(p -> {
                            try {
                                BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                                return path.relativize(p) + "=" + a.size() + ":" + a.lastModifiedTime().toMillis();
                            } catch (IOException e) {
                                throw new UncheckedIOException(e);
                            }
                        })
                        .collect(Collectors.joining("|")));
            }
        } catch (IOException | UncheckedIOException e) {
            return Optional.empty();
        }
    }

    /** Bytes on disk: the file's size, or the sum of the regular files of a folder. */
    private static long sizeOf(PurgeEntry entry) {
        return diskSize(entry.pack.getPath());
    }

    /** Bytes on disk: the file's size, or the sum of the regular files of a folder; -1 if unreadable. */
    static long diskSize(Path path) {
        try {
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                return Files.size(path);
            }
            try (Stream<Path> files = Files.walk(path)) {
                return files.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                        .mapToLong(p -> p.toFile().length())
                        .sum();
            }
        } catch (IOException | UncheckedIOException e) {
            return -1;
        }
    }

    /** What a purge did with one requested name. */
    public static final class PurgeResult {
        private final String path;
        private final boolean removed;
        private final long size;
        private final String error;

        private PurgeResult(String path, boolean removed, long size, String error) {
            this.path = path;
            this.removed = removed;
            this.size = size;
            this.error = error;
        }

        public String getPath() {
            return path;
        }

        public boolean isRemoved() {
            return removed;
        }

        /** Bytes freed, 0 unless removed. */
        public long getSize() {
            return size;
        }

        /** Null when removed; otherwise {@code NOT_A_CANDIDATE} or {@code REMOVAL_FAILED}. */
        public String getError() {
            return error;
        }

        public JsonObject toJson() {
            JsonObject json = new JsonObject().put("path", path).put("removed", removed).put("size", size);
            if (error != null) {
                json.put("error", error);
            }
            return json;
        }
    }

    /**
     * Removes the named entries, each only if it is still a purge candidate right now.
     *
     * <p>The list the client sends is a selection, not an authority: candidates are recomputed here,
     * from the disk as it is, and a name that is not among them — stale list, entry since replaced,
     * a name made up — is left alone and reported as {@code NOT_A_CANDIDATE}. Removing several
     * candidates together is safe because none of them is what another one is redundant with.
     *
     * @throws IllegalArgumentException before anything is removed, if any name is not a direct entry
     *                                  of the library
     */
    public List<PurgeResult> purge(List<String> paths) {
        for (String name : paths) {
            requireLibraryEntry(name);
        }
        // Recomputing the candidates hashes every artefact and can take seconds: an entry rewritten
        // meanwhile (the editor saving under the same name, a conversion) would be judged on its old
        // content. Its state before the recomputation must still be its state when it is removed.
        Path root = Paths.get(libraryPath());
        Map<String, Optional<String>> before = new LinkedHashMap<>();
        for (String name : new LinkedHashSet<>(paths)) {
            before.put(name, fingerprint(root.resolve(name)));
        }
        Map<String, PurgeCandidate> current = purgeCandidates().stream()
                .collect(Collectors.toMap(PurgeCandidate::getPath, c -> c, (a, b) -> a));
        List<PurgeResult> results = new ArrayList<>();
        for (String name : before.keySet()) {
            PurgeCandidate candidate = current.get(name);
            if (candidate == null) {
                LOGGER.warn("Not purging `" + name + "`: it is not, or no longer, a purge candidate");
                results.add(new PurgeResult(name, false, 0, "NOT_A_CANDIDATE"));
                continue;
            }
            Optional<String> now = fingerprint(root.resolve(name));
            if (before.get(name).isEmpty() || !before.get(name).equals(now)) {
                LOGGER.warn("Not purging `" + name + "`: it changed while the candidates were checked");
                results.add(new PurgeResult(name, false, 0, "NOT_A_CANDIDATE"));
                continue;
            }
            boolean removed = deletePack(name);
            // The listing is refreshed from the disk; the parse kept for this name goes too.
            cachedPacks.asMap().keySet().removeIf(p -> p.getFileName() != null && p.getFileName().toString().equals(name));
            if (removed) {
                LOGGER.info("Purged `" + name + "` (" + candidate.getReason() + ")");
            }
            results.add(new PurgeResult(name, removed, removed ? Math.max(candidate.getSize(), 0) : 0,
                    removed ? null : "REMOVAL_FAILED"));
        }
        return results;
    }

    public String libraryPath() {
        // Path may be overridden by system property `studio.library`
        return System.getProperty(LOCAL_LIBRARY_PROP, System.getProperty("user.home") + LOCAL_LIBRARY_PATH);
    }

    private String tmpDirPath() {
        // Path may be overridden by system property `studio.tmpdir`
        return System.getProperty(TMP_DIR_PROP, System.getProperty("user.home") + TMP_DIR_PATH);
    }

    private Path createTempFile(String prefix, String suffix) throws IOException {
        return Files.createTempFile(Paths.get(tmpDirPath()), prefix, suffix);
    }

    private Path createTempDirectory(String prefix) throws IOException {
        return Files.createTempDirectory(Paths.get(tmpDirPath()), prefix);
    }

    /**
     * The cached parse for a path, if the file there is still the one it was made from.
     *
     * <p>"Still the one" means the same size and the same modification time — one stat, both values,
     * no reading of content. That is a coherence check on fast observable attributes, and its limit
     * is exactly what those attributes cannot see: a replacement of identical size whose modification
     * time has been restored goes unnoticed. Closing that gap would mean reading the file to compare
     * it, which is the work this cache exists to avoid. It is a different question in any case —
     * whether a particular converted pack was produced from a particular source is about the
     * relationship between two files, not about one path at one moment, and nothing here answers it.
     *
     * <p>If the attributes cannot be read at all, the cached entry is not reused and not trusted:
     * whatever {@code readPackFile} makes of the path as it is now becomes the answer.
     */
    private Optional<LibraryPack> readPackFileCached(Path path) {
        Fingerprint fingerprint;
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
            fingerprint = Fingerprint.of(path, attributes);
        } catch (IOException | UncheckedIOException e) {
            LOGGER.debug("Cannot read attributes, parsing without the cache: " + path.toString());
            return readPackFileWithSize(path);
        }

        CachedPack cached = cachedPacks.getIfPresent(path);
        if (cached != null && cached.matches(fingerprint)) {
            return cached.pack;
        }

        Optional<LibraryPack> pack = readPackFileWithSize(path);
        cachedPacks.put(path, new CachedPack(pack, fingerprint));
        return pack;
    }

    /** A parse plus its size on disk, measured once and kept with the cached parse. */
    private Optional<LibraryPack> readPackFileWithSize(Path path) {
        Optional<LibraryPack> pack = readPackFile(path);
        pack.ifPresent(p -> p.setSize(diskSize(path)));
        return pack;
    }

    private Optional<LibraryPack> readPackFile(Path path) {
        LOGGER.debug("Reading pack file: " + path.toString());
        // Handle all file formats
        if (path.toString().endsWith(".zip")) {
            try {
                LOGGER.debug("Reading archive pack metadata.");
                ArchiveStoryPackReader packReader = new ArchiveStoryPackReader();
                // Through the zip central directory: the assets are not read
                StoryPackMetadata meta = packReader.readMetadata(path);
                if (meta != null) {
                    LibraryPack pack = new LibraryPack(path, Files.getLastModifiedTime(path).toMillis() , meta);
                    pack.setYoutube(hasYoutubeSource(path));
                    return Optional.of(pack);
                }
                LOGGER.warn("Failed to read metadata for story pack: " + path.toString());
                return Optional.empty();
            } catch (Exception e) {
                LOGGER.error("Failed to read archive-format pack " + path.toString() + " from local library", e);
                return Optional.empty();
            }
        } else if (path.toString().endsWith(".pack")) {
            try (FileInputStream fis = new FileInputStream(path.toFile())) {
                LOGGER.debug("Reading raw pack metadata.");
                BinaryStoryPackReader packReader = new BinaryStoryPackReader();
                StoryPackMetadata meta = packReader.readMetadata(fis);
                if (meta != null) {
                    int packSectorSize = (int)Math.ceil((double)path.toFile().length() / 512d);
                    meta.setSectorSize(packSectorSize);
                    return Optional.of(new LibraryPack(path, Files.getLastModifiedTime(path).toMillis() , meta));
                }
                LOGGER.warn("Failed to read metadata for story pack: " + path.toString());
                return Optional.empty();
            } catch (Exception e) {
                LOGGER.error("Failed to read raw format pack " + path.toString() + " from local library", e);
                return Optional.empty();
            }
        } else if (Files.isDirectory(path)) {
            try {
                LOGGER.debug("Reading FS pack metadata.");
                FsStoryPackReader packReader = new FsStoryPackReader();
                StoryPackMetadata meta = packReader.readMetadata(path);
                if (meta != null) {
                    int packSectorSize = (int)Math.ceil((double)path.toFile().length() / 512d);
                    meta.setSectorSize(packSectorSize);
                    return Optional.of(new LibraryPack(path, Files.getLastModifiedTime(path).toMillis() , meta));
                }
                LOGGER.warn("Failed to read metadata for story pack: " + path.toString());
                return Optional.empty();
            } catch (Exception e) {
                LOGGER.error("Failed to read FS format pack " + path.toString() + " from local library", e);
                return Optional.empty();
            }
        }

        // Ignore other files
        return Optional.empty();
    }

    /** Whether an archive keeps what it was made from on YouTube (central directory only). */
    private static boolean hasYoutubeSource(Path path) {
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(path.toFile())) {
            return zip.getEntry(YoutubePackBuilder.SOURCE_ENTRY) != null;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private JsonObject getPackMetadata(LibraryPack pack) {
        JsonObject json = new JsonObject()
                .put("format", pack.getMetadata().getFormat())
                .put("uuid", pack.getMetadata().getUuid())
                .put("version", pack.getMetadata().getVersion())
                .put("path", pack.getPath().getFileName().toString())
                .put("timestamp", pack.getTimestamp())
                .put("nightModeAvailable", pack.getMetadata().isNightModeAvailable());
        if (pack.isYoutube()) {
            json.put("youtube", true);
        }
        Optional.ofNullable(pack.getMetadata().getTitle()).ifPresent(title -> json.put("title", title));
        Optional.ofNullable(pack.getMetadata().getDescription()).ifPresent(desc -> json.put("description", desc));
        Optional.ofNullable(pack.getMetadata().getThumbnail()).ifPresent(thumb -> json.put("image", "data:image/png;base64," + Base64.getEncoder().encodeToString(thumb)));
        Optional.ofNullable(pack.getMetadata().getSectorSize()).ifPresent(size -> json.put("sectorSize", size));
        if (pack.getSize() >= 0) {
            json.put("size", pack.getSize());
        }
        return databaseMetadataService.getPackMetadata(pack.getMetadata().getUuid())
                .map(metadata -> {
                    // Only what the database knows: an incomplete official entry must not erase
                    // the title read from the pack itself
                    Optional.ofNullable(metadata.getTitle()).ifPresent(title -> json.put("title", title));
                    Optional.ofNullable(metadata.getDescription()).ifPresent(desc -> json.put("description", desc));
                    Optional.ofNullable(metadata.getThumbnail()).ifPresent(image -> json.put("image", image));
                    return json.put("official", metadata.isOfficial());
                })
                .orElse(json);
    }

    // ------------------------------------------------------------ origin of an artefact (device updates)

    /** Digests of library artefacts, bound to the observable state (sizes, times) they were taken over. */
    private final Cache<Path, String[]> originDigests = Caffeine.newBuilder().maximumSize(2_000).build();

    /**
     * What content a library artefact stands for: the digest of the source it was converted from,
     * when the provenance ledger records the conversion and the artefact is still exactly what was
     * recorded; otherwise the digest of the artefact itself.
     *
     * <p>Used to tell whether a pack on a device is still the library's current content, which is a
     * display decision, never a decision to send bytes. So unlike {@link #verifyConversion}, the
     * digest of an artefact is reused while its files keep the same sizes and modification times
     * (for a folder: every file of it), rather than re-read in full at each listing.
     *
     * @return empty if the name is not an entry of the library or could not be read
     */
    public Optional<String> originOf(String name) {
        Optional<Path> entry = libraryEntry(name);
        if (!entry.isPresent() || !Files.exists(entry.get(), LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        Path path = entry.get();
        Optional<String> signature = statSignature(path);
        if (!signature.isPresent()) {
            return Optional.empty();
        }
        String[] cached = originDigests.getIfPresent(path);
        String identity;
        if (cached != null && cached[0].equals(signature.get())) {
            identity = cached[1];
        } else {
            Optional<String> computed = identityOf(path);
            if (!computed.isPresent()) {
                return Optional.empty();
            }
            identity = computed.get();
            originDigests.put(path, new String[]{signature.get(), identity});
        }
        Optional<ConversionRecord> record = provenanceStore.find(path.getFileName().toString());
        if (record.isPresent() && identity.equals(record.get().getArtifactSha256()) && record.get().getSourceSha256() != null) {
            return Optional.of(record.get().getSourceSha256());
        }
        return Optional.of(identity);
    }

    /** Sizes and modification times of a file, or of every file under a folder. */
    private static Optional<String> statSignature(Path path) {
        try {
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                return Optional.of(Files.size(path) + "@" + Files.getLastModifiedTime(path).toMillis());
            }
            StringBuilder sb = new StringBuilder();
            try (Stream<Path> files = Files.walk(path)) {
                files.filter(f -> Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)).sorted().forEach(f -> {
                    try {
                        sb.append(path.relativize(f)).append(':').append(Files.size(f)).append('@')
                                .append(Files.getLastModifiedTime(f).toMillis()).append('\n');
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            }
            return Optional.of(sb.toString());
        } catch (IOException | UncheckedIOException e) {
            return Optional.empty();
        }
    }
}
