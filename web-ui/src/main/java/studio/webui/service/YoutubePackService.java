/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package studio.webui.service;

import io.vertx.core.json.DecodeException;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;
import studio.core.v1.reader.archive.ArchiveStoryPackReader;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Makes a pack from YouTube links, in the background, as Lunii Pack does: yt-dlp downloads the
 * audio and the thumbnails, SponsorBlock tells which credits and self-promotion to cut, ffmpeg
 * converts to mono MP3 with a normalised volume, {@link TitleVoiceService} speaks the titles, and
 * the pack is added to the library.
 *
 * <p>One creation at a time: YouTube blocks bursts of downloads, and two would compete for it.
 * Every external program is started from an argument list (never through a shell), with a time
 * limit, and is killed when the creation is cancelled.
 */
public class YoutubePackService {

    private static final Logger LOGGER = LoggerFactory.getLogger(YoutubePackService.class);

    public static final String YTDLP_PROP = "studio.youtube.ytdlp";
    public static final String FFMPEG_PROP = "studio.youtube.ffmpeg";
    public static final String LANG_PROP = "studio.youtube.lang";
    public static final String PAUSE_MIN_PROP = "studio.youtube.pauseMinSeconds";
    public static final String PAUSE_MAX_PROP = "studio.youtube.pauseMaxSeconds";

    /** Same categories as Lunii Pack. */
    static final List<String> SPONSORBLOCK_CATEGORIES = List.of("sponsor", "selfpromo", "interaction", "intro", "outro", "preview");

    /**
     * What YouTube says when it blocks the downloads. Only the robot check and the rate limit: "Sign
     * in to confirm your age" (or "Connectez-vous pour confirmer votre \u00e2ge") concerns one video,
     * which is then skipped, and must not stop a whole playlist.
     */
    private static final List<String> BLOCKED_WORDS = List.of("pas un robot", "not a bot",
            "http error 429", "too many requests");
    private static final Pattern DOWNLOAD_PROGRESS = Pattern.compile("\\[download\\]\\s+(\\d+(?:\\.\\d+)?)%");
    private static final Set<String> NOT_AUDIO = Set.of("jpg", "jpeg", "png", "webp", "part", "ytdl", "json", "tmp", "temp");
    /** Empty folder, under the temporary folder, where the programs are started (see {@link ProcessRunner}). */
    static final String PROGRAMS_DIR = "cwd";
    /**
     * Folder, under the temporary folder, where each video is downloaded ({@code cache/<video id>}):
     * kept when a creation fails, is cancelled or is stopped by YouTube, so that the next one takes
     * the videos already there instead of downloading them again. Emptied of the videos put in a
     * pack, and of those untouched for {@link #CACHE_AGE_MILLIS}.
     */
    static final String CACHE_DIR = "cache";
    static final long CACHE_AGE_MILLIS = 3L * 24 * 60 * 60 * 1000;
    private static final int MAX_SPOKEN = TitleVoiceService.MAX_TEXT_LENGTH;
    private static final int KEPT_JOBS = 10;
    /** Consecutive voice failures after which the remaining titles are left silent. */
    static final int MAX_VOICE_FAILURES = 3;

    // -- seams, replaced in tests

    /** Receives the output of a command, one line at a time. */
    public interface LineSink {
        void line(String line, boolean stderr);
    }

    /** Runs a command; throws {@link YoutubePackException} CANCELLED when {@code cancelled} turns true. */
    public interface CommandRunner {
        int run(List<String> command, LineSink sink, Duration timeout, BooleanSupplier cancelled) throws IOException, InterruptedException;
    }

    /** Segments [start, end] (seconds) to cut from a video. */
    public interface SponsorBlock {
        List<double[]> segments(String videoId) throws IOException, InterruptedException;
    }

    /** A spoken text (WAVE); throws {@link TitleVoiceException} when no voice could speak it. */
    public interface Speaker {
        byte[] speak(String text, String engine, String voice);
    }

    /** Waits between two downloads. */
    public interface Sleeper {
        void pause(long millis, BooleanSupplier cancelled) throws InterruptedException;
    }

    /** Where the finished pack goes. */
    public interface Library {
        Path directory();

        boolean add(String name, Path file);
    }

    /** The external programs, as found. */
    public static final class Tools {
        /** Command prefix that runs yt-dlp, or null. */
        public final List<String> ytDlp;
        public final String ytDlpVersion;
        public final String ffmpeg;
        /** {@code name:path} of the JavaScript runtimes yt-dlp may use against YouTube's protections. */
        public final List<String> jsRuntimes;

        Tools(List<String> ytDlp, String ytDlpVersion, String ffmpeg, List<String> jsRuntimes) {
            this.ytDlp = ytDlp;
            this.ytDlpVersion = ytDlpVersion;
            this.ffmpeg = ffmpeg;
            this.jsRuntimes = jsRuntimes;
        }

        public boolean ready() {
            return ytDlp != null && ffmpeg != null;
        }

        /** What is missing, in words, or null. */
        public String problem() {
            if (ready()) {
                return null;
            }
            List<String> missing = new ArrayList<>();
            if (ytDlp == null) {
                missing.add("yt-dlp (install\u00e9 par STUdio, ou dans le PATH, ou avec -D" + YTDLP_PROP
                        + "=\u2026, ou \u00ab pip install yt-dlp \u00bb dans le Python indiqu\u00e9 par " + TitleVoiceService.PYTHON_ENV + ")");
            }
            if (ffmpeg == null) {
                missing.add("ffmpeg (install\u00e9 par STUdio, ou dans le PATH, ou avec -D" + FFMPEG_PROP + "=\u2026)");
            }
            return "Outils manquants : " + String.join(" ; ", missing);
        }

        public JsonObject toJson() {
            return new JsonObject()
                    .put("ready", ready())
                    .put("ytDlp", ytDlp != null)
                    .put("ytDlpVersion", ytDlpVersion)
                    .put("ffmpeg", ffmpeg != null)
                    .put("jsRuntime", !jsRuntimes.isEmpty())
                    .put("message", problem());
        }
    }

    private final CommandRunner runner;
    /** Installs yt-dlp, ffmpeg and Deno in STUdio's folder; null in tests that do not need it. */
    private final YoutubeToolsInstaller installer;
    private final List<String> pythonCandidates;
    private final SponsorBlock sponsorBlock;
    private final Speaker speaker;
    private final Library library;
    private final Path tmpRoot;
    private final Sleeper sleeper;
    private final List<Path> searchDirs;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "youtube-pack");
        t.setDaemon(true);
        return t;
    });

    private final LinkedHashMap<String, YoutubePackJob> jobs = new LinkedHashMap<>();
    /** Held while the programs are probed, which can take seconds: never the service lock itself. */
    private final Object probeLock = new Object();
    private Tools tools;
    private long toolsProbedAt;
    /** Probes started so far: a request that waited for a probe started after it uses its result. */
    private long probesStarted;
    private static final long NEGATIVE_PROBE_TTL_MILLIS = 60_000;

    Duration downloadTimeout = Duration.ofMinutes(Long.getLong("studio.youtube.downloadTimeoutMinutes", 60));
    Duration convertTimeout = Duration.ofMinutes(30);
    long pauseMinMillis = Long.getLong(PAUSE_MIN_PROP, 10) * 1000;
    long pauseMaxMillis = Long.getLong(PAUSE_MAX_PROP, 30) * 1000;
    String language = System.getProperty(LANG_PROP, "fr");
    /** Largest story audio and largest pack STUdio reads back (and so can convert or send). */
    long maxAudioBytes = ArchiveStoryPackReader.DEFAULT_MAX_ENTRY_BYTES;
    long maxPackBytes = ArchiveStoryPackReader.DEFAULT_MAX_TOTAL_BYTES;
    /** Room kept in the pack for story.json and the cover, and for the image and voice of each story. */
    long packReserveBytes = 16L * 1024 * 1024;
    long storyReserveBytes = 2L * 1024 * 1024;

    /** The service STUdio runs: real programs, the given voice service and library. */
    public YoutubePackService(TitleVoiceService voices, LibraryService libraryService, YoutubeToolsInstaller installer) {
        this(new ProcessRunner(defaultTmpRoot().resolve(PROGRAMS_DIR)), TitleVoiceService.defaultPythonCandidates(), new SponsorBlockApi(),
                (text, engine, voice) -> voices.speak(text, engine, voice).wave,
                new Library() {
                    @Override
                    public Path directory() {
                        return Paths.get(libraryService.libraryPath());
                    }

                    @Override
                    public boolean add(String name, Path file) {
                        return libraryService.addPackFile(name, file.toString());
                    }
                },
                defaultTmpRoot(), YoutubePackService::sleep, defaultSearchDirs(), installer);
    }

    public YoutubePackService(CommandRunner runner, List<String> pythonCandidates, SponsorBlock sponsorBlock, Speaker speaker,
                              Library library, Path tmpRoot, Sleeper sleeper, List<Path> searchDirs) {
        this(runner, pythonCandidates, sponsorBlock, speaker, library, tmpRoot, sleeper, searchDirs, null);
    }

    public YoutubePackService(CommandRunner runner, List<String> pythonCandidates, SponsorBlock sponsorBlock, Speaker speaker,
                              Library library, Path tmpRoot, Sleeper sleeper, List<Path> searchDirs, YoutubeToolsInstaller installer) {
        this.runner = runner;
        this.installer = installer;
        this.pythonCandidates = pythonCandidates;
        this.sponsorBlock = sponsorBlock;
        this.speaker = speaker;
        this.library = library;
        this.tmpRoot = tmpRoot.toAbsolutePath();
        this.sleeper = sleeper;
        this.searchDirs = searchDirs;
        // What a creation interrupted by a crash or a forced exit left; on the job thread, so before
        // any new creation and without delaying the start
        executor.submit(this::purgeLeftovers);
    }

    static Path defaultTmpRoot() {
        return Paths.get(System.getProperty(LibraryService.TMP_DIR_PROP, System.getProperty("user.home") + LibraryService.TMP_DIR_PATH),
                "youtube").toAbsolutePath();
    }

    /**
     * A leftover is a job folder untouched for this long. A younger one may belong to a creation
     * under way in another STUdio started meanwhile (a second launch fails on the port only once
     * its services, this purge included, have been built).
     */
    static final long LEFTOVER_AGE_MILLIS = 6L * 60 * 60 * 1000;

    /** Removes the temporary folders of earlier creations, once they are old enough to be leftovers. */
    void purgeLeftovers() {
        if (!Files.isDirectory(tmpRoot)) {
            return;
        }
        List<Path> left;
        try (Stream<Path> children = Files.list(tmpRoot)) {
            long before = System.currentTimeMillis() - LEFTOVER_AGE_MILLIS;
            left = children.filter(p -> !PROGRAMS_DIR.equals(p.getFileName().toString()))
                    .filter(p -> !CACHE_DIR.equals(p.getFileName().toString()))
                    .filter(p -> lastModifiedMillis(p) < before)
                    .collect(Collectors.toList());
        } catch (IOException | java.io.UncheckedIOException e) {
            LOGGER.debug("Could not list " + tmpRoot + ": " + e.getMessage());
            return;
        }
        if (!left.isEmpty()) {
            LOGGER.info("Removing " + left.size() + " temporary folder(s) left by earlier YouTube pack creations in " + tmpRoot);
            left.forEach(YoutubePackService::deleteQuietly);
        }
        Path cache = tmpRoot.resolve(CACHE_DIR);
        if (Files.isDirectory(cache)) {
            List<Path> old;
            try (Stream<Path> children = Files.list(cache)) {
                long before = System.currentTimeMillis() - CACHE_AGE_MILLIS;
                old = children.filter(p -> lastModifiedMillis(p) < before).collect(Collectors.toList());
            } catch (IOException | java.io.UncheckedIOException e) {
                LOGGER.debug("Could not list " + cache + ": " + e.getMessage());
                return;
            }
            if (!old.isEmpty()) {
                LOGGER.info("Removing " + old.size() + " video(s) downloaded more than 3 days ago and never put in a pack");
                old.forEach(YoutubePackService::deleteQuietly);
            }
        }
    }

    /** The folder of the downloads, once nothing is left in it. */
    void removeCacheIfEmpty() {
        Path cache = tmpRoot.resolve(CACHE_DIR);
        try (Stream<Path> children = Files.list(cache)) {
            if (children.findAny().isEmpty()) {
                Files.deleteIfExists(cache);
            }
        } catch (IOException | java.io.UncheckedIOException e) {
            // not there, or in use: left
        }
    }

    /** Where a video is downloaded, kept from one creation to the next until it is in a pack. */
    Path cacheDir(String videoId) {
        return tmpRoot.resolve(CACHE_DIR).resolve(videoId);
    }

    private static long lastModifiedMillis(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return Long.MAX_VALUE;    // unknown: kept
        }
    }

    // -- tools

    static List<Path> defaultSearchDirs() {
        List<Path> dirs = new ArrayList<>();
        String path = Optional.ofNullable(System.getenv("PATH")).orElse("");
        for (String d : path.split(File.pathSeparator)) {
            if (!d.isBlank()) {
                try {
                    dirs.add(Paths.get(d.trim()));
                } catch (RuntimeException e) {
                    // not a path
                }
            }
        }
        return dirs;
    }

    private static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    /**
     * The programs, probed once; a missing one is probed again after a minute, or when {@code refresh}.
     * Probing starts processes and can take seconds: it is done outside the service lock, so that
     * following or cancelling a creation never waits for it.
     */
    public Tools tools(boolean refresh) {
        long startedBefore;
        synchronized (this) {
            long now = System.currentTimeMillis();
            if (tools != null && !refresh && (tools.ready() || now - toolsProbedAt < NEGATIVE_PROBE_TTL_MILLIS)) {
                return tools;
            }
            startedBefore = probesStarted;
        }
        synchronized (probeLock) {
            synchronized (this) {
                // Probed by another request while this one waited: that answer is as fresh
                if (probesStarted > startedBefore && tools != null) {
                    return tools;
                }
                probesStarted++;
            }
            long now = System.currentTimeMillis();
            Tools probed = probeTools();
            synchronized (this) {
                tools = probed;
                toolsProbedAt = now;
            }
            return probed;
        }
    }

    /**
     * Python started with {@code -E} (environment variables ignored) from an empty folder, so that
     * nothing is imported from the current folder, while the packages installed with
     * {@code pip install --user} stay visible (they are not with {@code -I}).
     */
    static final String PYTHON_FLAG = "-E";

    private Tools probeTools() {
        List<String> ytDlp = null;
        String version = null;
        String python = null;
        // STUdio's own copies come first, unless a program is given explicitly
        Path mine = installer == null || System.getProperty(YTDLP_PROP) != null ? null : installer.installed(YoutubeToolsInstaller.Tool.YT_DLP);
        if (mine != null) {
            List<String> out = new ArrayList<>();
            if (probe(List.of(mine.toString(), "--version"), out)) {
                ytDlp = List.of(mine.toString());
                version = out.isEmpty() ? null : out.get(0).trim();
            }
        }
        for (String candidate : ytDlp != null ? List.<String>of() : pythonCandidates) {
            List<String> out = new ArrayList<>();
            if (probe(List.of(candidate, PYTHON_FLAG, "-c", "import yt_dlp.version as v; print(v.__version__)"), out)) {
                ytDlp = List.of(candidate, PYTHON_FLAG, "-m", "yt_dlp");
                version = out.isEmpty() ? null : out.get(0).trim();
                python = candidate;
                break;
            }
        }
        if (ytDlp == null) {
            String exe = TitleVoiceService.unquote(System.getProperty(YTDLP_PROP, "yt-dlp"));
            List<String> out = new ArrayList<>();
            if (probe(List.of(exe, "--version"), out)) {
                ytDlp = List.of(exe);
                version = out.isEmpty() ? null : out.get(0).trim();
            }
        }
        String ffmpeg = null;
        Path myFfmpeg = installer == null || System.getProperty(FFMPEG_PROP) != null ? null : installer.installed(YoutubeToolsInstaller.Tool.FFMPEG);
        if (myFfmpeg != null && probe(List.of(myFfmpeg.toString(), "-version"), new ArrayList<>())) {
            ffmpeg = myFfmpeg.toString();
        }
        if (ffmpeg == null) {
            ffmpeg = TitleVoiceService.unquote(System.getProperty(FFMPEG_PROP, "ffmpeg"));
            if (!probe(List.of(ffmpeg, "-version"), new ArrayList<>())) {
                ffmpeg = null;
            }
        }
        // yt-dlp only enables Deno by default: STUdio's copy, then one beside the Python (as
        // Lunii Pack installed it), then the PATH
        List<Path> dirs = new ArrayList<>();
        Path myDeno = installer == null ? null : installer.installed(YoutubeToolsInstaller.Tool.DENO);
        Path pythonDir = python == null ? null : absoluteParent(python);
        if (pythonDir != null) {
            dirs.add(pythonDir);
        }
        dirs.addAll(searchDirs);
        List<String> js = new ArrayList<>();
        if (myDeno != null) {
            js.add("deno:" + myDeno);
        }
        for (String name : List.of("deno", "node", "bun")) {
            for (Path d : myDeno != null && name.equals("deno") ? List.<Path>of() : dirs) {
                Path exe = d.resolve(windows() ? name + ".exe" : name);
                if (Files.isRegularFile(exe)) {
                    js.add(name + ":" + exe.toAbsolutePath());
                    break;
                }
            }
        }
        Tools found = new Tools(ytDlp, version, ffmpeg, js);
        LOGGER.info("YouTube tools: yt-dlp=" + ytDlp + " (" + version + "), ffmpeg=" + ffmpeg + ", js=" + js);
        return found;
    }

    /** The folder of a program given by an absolute path, or null (bare name, relative or malformed path). */
    static Path absoluteParent(String program) {
        try {
            Path p = Paths.get(program);
            return p.isAbsolute() ? p.getParent() : null;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    static boolean isAbsolutePath(String program) {
        try {
            return Paths.get(program).isAbsolute();
        } catch (InvalidPathException e) {
            return false;
        }
    }

    private boolean probe(List<String> command, List<String> stdout) {
        try {
            return runner.run(command, (line, err) -> {
                if (!err) {
                    stdout.add(line);
                }
            }, Duration.ofSeconds(30), () -> false) == 0;
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("Probe failed: " + command + ": " + e.getMessage());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // -- installation of the tools

    /** The missing programs STUdio can install itself on this system. */
    public Set<YoutubeToolsInstaller.Tool> installable(Tools t) {
        if (installer == null) {
            return Set.of();
        }
        Set<YoutubeToolsInstaller.Tool> missing = new java.util.HashSet<>();
        if (t.ytDlp == null) {
            missing.add(YoutubeToolsInstaller.Tool.YT_DLP);
        }
        if (t.ffmpeg == null) {
            missing.add(YoutubeToolsInstaller.Tool.FFMPEG);
        }
        if (t.jsRuntimes.isEmpty()) {
            missing.add(YoutubeToolsInstaller.Tool.DENO);
        }
        return installer.installable(missing);
    }

    /** {@code {available: ["ytDlp", "ffmpeg", "deno"], running, step, done, total, installed, queued, error}} */
    public JsonObject installStatus(Tools t) {
        JsonArray available = new JsonArray();
        installable(t).forEach(tool -> available.add(tool.id));
        JsonObject status = installer == null ? new JsonObject().put("running", false) : installer.status();
        return status.put("available", available);
    }

    /**
     * Starts installing the given programs (all the missing ones when empty). Refused while a
     * creation or another installation runs: a program in use cannot be replaced on Windows.
     */
    public JsonObject install(Set<YoutubeToolsInstaller.Tool> wanted) {
        if (installer == null) {
            throw new YoutubePackException(YoutubePackException.Code.TOOLS_MISSING, "Installation automatique indisponible");
        }
        ensureIdle();
        Tools t = tools(true);
        Set<YoutubeToolsInstaller.Tool> todo = wanted.isEmpty() ? installable(t) : wanted;
        if (todo.isEmpty() || todo.stream().noneMatch(installer::canInstall)) {
            throw new YoutubePackException(YoutubePackException.Code.INVALID_REQUEST,
                    "Rien \u00e0 installer : les outils sont d\u00e9j\u00e0 l\u00e0, ou ne peuvent pas \u00eatre install\u00e9s automatiquement sur ce syst\u00e8me");
        }
        if (!installer.start(todo)) {
            throw new YoutubePackException(YoutubePackException.Code.BUSY, "Une installation est d\u00e9j\u00e0 en cours");
        }
        return installStatus(t);
    }

    public JsonObject cancelInstall() {
        if (installer != null) {
            installer.cancel();
        }
        return installer == null ? new JsonObject().put("running", false) : installer.status();
    }

    /** Runs {@code yt-dlp -U} on STUdio's copy when it was last checked a week ago or more. */
    private void updateYtDlp(Tools t, YoutubePackJob job) throws InterruptedException {
        if (installer == null || t.ytDlp == null || t.ytDlp.size() != 1 || !installer.updateDue(t.ytDlp.get(0))) {
            return;
        }
        runUpdate(t, job);
    }

    /** Whether yt-dlp is STUdio's own copy, which updates itself with {@code -U}. */
    boolean canUpdateYtDlp(Tools t) {
        return installer != null && t.ytDlp != null && t.ytDlp.size() == 1
                && Optional.ofNullable(installer.installed(YoutubeToolsInstaller.Tool.YT_DLP)).map(Path::toString).orElse("").equals(t.ytDlp.get(0));
    }

    private void runUpdate(Tools t, YoutubePackJob job) throws InterruptedException {
        job.log("Recherche d'une mise \u00e0 jour de yt-dlp\u2026");
        try {
            int code = runner.run(List.of(t.ytDlp.get(0), "-U"), (line, err) -> LOGGER.info("yt-dlp -U: " + line),
                    Duration.ofMinutes(3), () -> job.isCancelRequested());
            if (code != 0) {
                job.log("  mise \u00e0 jour de yt-dlp impossible (code " + code + "), la version actuelle est utilis\u00e9e");
            }
        } catch (YoutubePackException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("yt-dlp update failed: " + e.getMessage());
            job.log("  mise \u00e0 jour de yt-dlp impossible, la version actuelle est utilis\u00e9e");
        }
    }

    // -- jobs

    /** Starts a creation; refused while another one is running, or when a program is missing. */
    public YoutubePackJob start(YoutubePackRequest request) {
        ensureIdle();
        if (installer != null && installer.isRunning()) {
            throw new YoutubePackException(YoutubePackException.Code.BUSY,
                    "Les outils sont en cours d'installation : attendez la fin avant de cr\u00e9er un pack");
        }
        // Outside the lock: probing may take seconds
        Tools t = tools(false);
        if (!t.ready()) {
            t = tools(true);
        }
        if (!t.ready()) {
            throw new YoutubePackException(YoutubePackException.Code.TOOLS_MISSING, t.problem());
        }
        synchronized (this) {
            // Checked again: another creation may have started while the tools were probed
            ensureIdle();
            YoutubePackJob job = new YoutubePackJob(request.analyseOnly ? YoutubePackJob.Kind.PREVIEW : YoutubePackJob.Kind.PACK);
            jobs.put(job.getId(), job);
            while (jobs.size() > KEPT_JOBS) {
                jobs.remove(jobs.keySet().iterator().next());
            }
            Tools used = t;
            executor.submit(() -> execute(job, request, used));
            return job;
        }
    }

    private synchronized void ensureIdle() {
        if (jobs.values().stream().anyMatch(YoutubePackJob::isRunning)) {
            throw new YoutubePackException(YoutubePackException.Code.BUSY, "Un pack est d\u00e9j\u00e0 en cours de cr\u00e9ation");
        }
    }

    public synchronized Optional<YoutubePackJob> job(String id) {
        return Optional.ofNullable(jobs.get(id));
    }

    /** The running creation, or else the last one. */
    public synchronized Optional<YoutubePackJob> current() {
        YoutubePackJob last = null;
        for (YoutubePackJob j : jobs.values()) {
            if (j.isRunning()) {
                return Optional.of(j);
            }
            last = j;
        }
        return Optional.ofNullable(last);
    }

    public synchronized YoutubePackJob cancel(String id) {
        YoutubePackJob job = jobs.get(id);
        if (job == null) {
            throw new YoutubePackException(YoutubePackException.Code.NOT_FOUND, "Cr\u00e9ation inconnue : " + id);
        }
        if (job.isRunning()) {
            job.requestCancel();
            job.log("Annulation demand\u00e9e\u2026");
        }
        return job;
    }

    // -- the creation

    /** A video to put in the pack. */
    static final class Video {
        final String id;
        final String raw;
        final String author;
        final double duration;
        String title;
        String group;
        Path audio;
        Path thumbnail;
        Path converted;
        /** Taken from the pack being updated: neither downloaded nor converted again. */
        boolean reused;
        /** Why the video is not in the pack ({@link Missing}), with the error in words; null while it may be. */
        Missing missing;
        String missingDetail;

        void miss(Missing why, String detail) {
            this.missing = why;
            this.missingDetail = detail;
            this.converted = null;
        }

        Video(String id, String raw, String author, double duration, String group) {
            this.id = id;
            this.raw = raw;
            this.author = author;
            this.duration = duration;
            this.group = group;
            this.title = raw;
        }
    }

    /** Why a video asked for is not in the pack. */
    enum Missing {
        /** YouTube stopped the downloads before or at this video: to fetch later. */
        BLOCKED(true),
        /** Private, removed, age-restricted, for members: trying again will not help. */
        UNAVAILABLE(false),
        /** The download failed, twice: may work another time. */
        DOWNLOAD(true),
        /** Downloaded, but ffmpeg could not convert it. */
        CONVERT(true),
        /** Longer than what STUdio reads back from a pack. */
        TOO_LARGE(false),
        /** The pack would be larger than what STUdio reads back. */
        PACK_FULL(false);

        /** Worth asking for again ("Compléter le pack"). */
        final boolean retry;

        Missing(boolean retry) {
            this.retry = retry;
        }
    }

    private void checkCancel(YoutubePackJob job) {
        if (job.isCancelRequested()) {
            throw new YoutubePackException(YoutubePackException.Code.CANCELLED, "cr\u00e9ation annul\u00e9e");
        }
    }

    void execute(YoutubePackJob job, YoutubePackRequest req, Tools t) {
        Path work = null;
        JsonObject result = null;
        YoutubePackException failure = null;
        try {
            work = Files.createDirectories(tmpRoot).resolve(job.getId());
            Files.createDirectories(work);

            // 1) What the links hold, or the videos chosen in the preview
            job.step(YoutubePackJob.Step.ANALYSING, 0.01);
            updateYtDlp(t, job);
            Analysis analysis = req.videos != null ? chosen(req, job) : analyse(t, req, job);
            if (req.analyseOnly) {
                job.log(analysis.videos.size() + " vid\u00e9o(s) trouv\u00e9e(s) : v\u00e9rifiez les titres puis cr\u00e9ez le pack");
                JsonObject preview = analysis.toJson();
                if (req.replace == null) {
                    // The links of a pack already made: the dialog offers to update it instead
                    sameLinks(packId(req)).ifPresent(same -> {
                        job.log("Un pack fait des m\u00eames liens est d\u00e9j\u00e0 dans la biblioth\u00e8que : " + same.getString("path"));
                        preview.put("existing", same);
                    });
                }
                result = preview;
            } else {
                result = create(job, req, t, work, analysis.videos, analysis.title);
            }
        } catch (YoutubePackException e) {
            failure = e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failure = new YoutubePackException(YoutubePackException.Code.CANCELLED, "cr\u00e9ation interrompue");
        } catch (Exception | Error e) {
            // Errors too (out of memory, AWT without fonts\u2026): a job left RUNNING would refuse every later one
            LOGGER.error("Pack creation from YouTube failed", e);
            failure = new YoutubePackException(YoutubePackException.Code.FAILED, describe(e), e);
        } finally {
            if (work != null) {
                deleteQuietly(work);
            }
            // Finished only once the temporary files are gone
            if (result != null) {
                job.done(result);
            } else {
                job.fail(failure != null ? failure
                        : new YoutubePackException(YoutubePackException.Code.FAILED, "cr\u00e9ation interrompue"));
            }
        }
    }

    /** What the links hold, filtered and titled: the videos of the pack, and its title. */
    static final class Analysis {
        final List<Video> videos;
        final String title;

        Analysis(List<Video> videos, String title) {
            this.videos = videos;
            this.title = title;
        }

        /** The preview the dialog shows: each video with its title, sub-menu and duration. */
        JsonObject toJson() {
            JsonArray list = new JsonArray();
            for (Video v : videos) {
                list.add(new JsonObject()
                        .put("id", v.id)
                        .put("title", v.title)
                        .put("raw", v.raw)
                        .put("group", v.group)
                        .put("duration", v.duration));
            }
            return new JsonObject().put("kind", "preview").put("title", title).put("videos", list);
        }
    }

    Analysis analyse(Tools t, YoutubePackRequest req, YoutubePackJob job) throws IOException, InterruptedException {
        List<List<Video>> blocks = new ArrayList<>();
        String playlistTitle = null;
        int playlists = 0;
        List<Video> singles = new ArrayList<>();
        for (int k = 0; k < req.urls.size(); k++) {
            checkCancel(job);
            String url = req.urls.get(k);
            job.item(k + 1, req.urls.size(), url);
            job.log("Analyse de " + url);
            JsonObject info;
            try {
                info = metadata(t, url, job);
            } catch (IOException e) {
                // A link that does not answer in time (or yt-dlp that cannot start) costs this
                // link only, not the creation
                job.warn("lien ignor\u00e9, yt-dlp n'a pas pu le lire : " + url + " (" + describe(e) + ")");
                continue;
            }
            if (info == null) {
                continue;
            }
            JsonArray entries = info.getJsonArray("entries");
            if (entries != null) {
                playlists++;
                String group = Optional.ofNullable(info.getString("title")).orElse("Playlist");
                playlistTitle = group;
                List<Video> block = new ArrayList<>();
                int others = 0;
                for (Object o : entries) {
                    if (o instanceof JsonObject && isVideoEntry((JsonObject) o)) {
                        block.add(video((JsonObject) o, group));
                    } else {
                        others++;
                    }
                }
                if (block.isEmpty() && others > 0) {
                    // A channel page lists its tabs (Videos, Shorts\u2026), not videos
                    job.warn("lien non pris en charge (cha\u00eene ou onglet) : " + url
                            + ". Collez le lien d'une playlist ou de vid\u00e9os.");
                    continue;
                }
                job.log("  playlist \u00ab " + group + " \u00bb : " + block.size() + " vid\u00e9o(s)");
                blocks.add(block);
            } else if (info.getString("id") != null) {
                Video v = video(info, null);
                job.log("  vid\u00e9o \u00ab " + v.raw + " \u00bb" + (v.duration > 0 ? " (" + hms(v.duration) + ")" : ""));
                singles.add(v);
            }
        }
        if (!singles.isEmpty()) {
            blocks.add(singles);
        }

        // Duration bounds, duplicates, count limit
        Set<String> seen = new LinkedHashSet<>();
        int total = 0;
        for (List<Video> block : blocks) {
            block.removeIf(v -> {
                if (req.minDuration > 0 && v.duration > 0 && v.duration < req.minDuration) {
                    job.log("  - ignor\u00e9e, trop courte (" + hms(v.duration) + ") : " + v.raw);
                    return true;
                }
                if (req.maxDuration > 0 && v.duration > req.maxDuration) {
                    job.log("  - ignor\u00e9e, trop longue (" + hms(v.duration) + ") : " + v.raw);
                    return true;
                }
                return !seen.add(v.id);
            });
        }
        for (List<Video> block : blocks) {
            if (total + block.size() > req.maxVideos) {
                int keep = Math.max(0, req.maxVideos - total);
                job.warn((block.size() - keep) + " vid\u00e9o(s) laiss\u00e9e(s) de c\u00f4t\u00e9 : au plus " + req.maxVideos + " par pack");
                block.subList(keep, block.size()).clear();
            }
            total += block.size();
        }
        blocks.removeIf(List::isEmpty);
        if (total == 0) {
            throw new YoutubePackException(YoutubePackException.Code.NOTHING_DOWNLOADED,
                    "aucune vid\u00e9o \u00e0 t\u00e9l\u00e9charger (lien invalide, vid\u00e9o priv\u00e9e ou filtr\u00e9e par la dur\u00e9e)");
        }

        // Titles: cleaned, series prefix removed, sorted by season
        List<Video> videos = new ArrayList<>();
        for (List<Video> block : blocks) {
            arrangeTitles(block, req, job);
            videos.addAll(block);
        }
        List<String> numbered = YoutubeTitles.numberDuplicates(videos.stream().map(v -> v.title).collect(Collectors.toList()));
        for (int i = 0; i < videos.size(); i++) {
            videos.get(i).title = numbered.get(i);
        }
        String packTitle = req.title != null ? req.title
                : playlists == 1 && singles.isEmpty() ? playlistTitle
                : videos.size() == 1 ? videos.get(0).title
                : "Mes histoires";
        return new Analysis(videos, packTitle);
    }

    /** The videos kept in the preview, with the titles and sub-menus given there. */
    static Analysis chosen(YoutubePackRequest req, YoutubePackJob job) {
        List<Video> videos = new ArrayList<>();
        for (YoutubePackRequest.Chosen c : req.videos) {
            Video v = new Video(c.id, c.title, null, c.duration, c.group);
            videos.add(v);
        }
        List<String> numbered = YoutubeTitles.numberDuplicates(videos.stream().map(v -> v.title).collect(Collectors.toList()));
        for (int i = 0; i < videos.size(); i++) {
            videos.get(i).title = numbered.get(i);
        }
        job.log(videos.size() + " vid\u00e9o(s) choisie(s) dans l'aper\u00e7u");
        String packTitle = req.title != null ? req.title
                : videos.size() == 1 ? videos.get(0).title
                : "Mes histoires";
        return new Analysis(videos, packTitle);
    }

    /** Downloads, converts, voices and adds the pack to the library: its description. */
    private JsonObject create(YoutubePackJob job, YoutubePackRequest req, Tools t, Path work, List<Video> videos, String packTitle)
            throws IOException, InterruptedException {
        // The pack being updated: the stories it already has are taken from it
        Previous previous = req.replace != null ? previous(req.replace) : null;
        int reused = 0;
        if (previous != null) {
            job.log("Mise \u00e0 jour de " + req.replace + " (version " + previous.version + ")");
            for (int i = 0; i < videos.size(); i++) {
                if (previous.reuse(videos.get(i), work.resolve("r" + i))) {
                    reused++;
                }
            }
            job.log(reused + " histoire(s) reprise(s) du pack, " + (videos.size() - reused) + " \u00e0 t\u00e9l\u00e9charger");
        }

        // 2) Downloads, each video converted right after it (3), during the pause before the next one
        job.step(YoutubePackJob.Step.DOWNLOADING, 0.05);
        boolean blocked = false;
        int fetched = 0;
        int downloaded = 0;
        int fromCache = 0;
        // When the last download from YouTube ended: the conversion in between counts in the pause
        long lastDownloadEnd = 0;
        boolean[] ytDlpUpdated = {false};
        for (int i = 0; i < videos.size(); i++) {
            checkCancel(job);
            Video v = videos.get(i);
            if (v.reused) {
                continue;
            }
            if (blocked) {
                v.miss(Missing.BLOCKED, null);
                continue;
            }
            Path dir = cacheDir(v.id);
            boolean cached = cachedAudio(dir) != null;
            if (!cached && fetched++ > 0 && req.pauses && pauseMaxMillis > 0) {
                long ms = pauseMinMillis + (pauseMaxMillis > pauseMinMillis
                        ? ThreadLocalRandom.current().nextLong(pauseMaxMillis - pauseMinMillis + 1) : 0);
                long wait = ms - Math.max(0, System.currentTimeMillis() - lastDownloadEnd);
                if (wait > 0) {
                    job.item(i + 1, videos.size(), v.title);
                    job.log("Pause de " + Math.max(1, Math.round(wait / 1000.0)) + " s (YouTube bloque les rafales de t\u00e9l\u00e9chargements)");
                    sleeper.pause(wait, job::isCancelRequested);
                    checkCancel(job);
                }
            }
            job.item(i + 1, videos.size(), v.title);
            int index = i;
            double slot = 0.8 / videos.size();
            if (cached) {
                job.log("[" + (i + 1) + "/" + videos.size() + "] d\u00e9j\u00e0 t\u00e9l\u00e9charg\u00e9e : " + v.title);
                useCached(v, dir);
                fromCache++;
            } else {
                job.log("[" + (i + 1) + "/" + videos.size() + "] t\u00e9l\u00e9chargement : " + v.title);
                try {
                    downloadWithRetry(t, v, dir, job, frac -> job.progress(0.05 + slot * (index + 0.8 * frac)), ytDlpUpdated);
                } catch (BlockedException e) {
                    blocked = true;
                    v.miss(Missing.BLOCKED, null);
                    job.warn("YouTube bloque les t\u00e9l\u00e9chargements (\u00ab confirmez que vous n'\u00eates pas un robot \u00bb) : "
                            + "arr\u00eat, le pack est cr\u00e9\u00e9 avec les vid\u00e9os d\u00e9j\u00e0 r\u00e9cup\u00e9r\u00e9es. "
                            + "R\u00e9essayez dans quelques heures avec \u00ab Compl\u00e9ter le pack \u00bb.");
                    forgetIfEmpty(dir);
                    continue;
                } catch (IOException e) {
                    v.miss(unavailable(e.getMessage()) ? Missing.UNAVAILABLE : Missing.DOWNLOAD, describe(e));
                    job.warn("\u00e9chec du t\u00e9l\u00e9chargement, vid\u00e9o ignor\u00e9e : " + v.title + " (" + describe(e) + ")");
                    forgetIfEmpty(dir);
                    job.progress(0.05 + slot * (i + 1));
                    continue;
                } finally {
                    lastDownloadEnd = System.currentTimeMillis();
                }
            }
            downloaded++;
            job.progress(0.05 + slot * (i + 0.8));

            // 3) Cuts and conversion
            checkCancel(job);
            List<double[]> keep = req.sponsorBlock ? keptIntervals(v, job) : List.of();
            Path out = work.resolve("c" + i + ".mp3");
            try {
                convert(t, v.audio, out, keep, req.bitrate, job);
                v.converted = out;
                job.log("  converti : " + v.title);
            } catch (IOException e) {
                v.miss(Missing.CONVERT, describe(e));
                job.warn("conversion impossible, vid\u00e9o ignor\u00e9e : " + v.title + " (" + describe(e) + ")");
            }
            job.progress(0.05 + slot * (i + 1));
        }
        if (fromCache > 0) {
            job.log(fromCache + " vid\u00e9o(s) reprise(s) d'une cr\u00e9ation pr\u00e9c\u00e9dente, sans nouveau t\u00e9l\u00e9chargement");
        }
        if (downloaded == 0 && reused == 0) {
            throw blocked
                    ? new YoutubePackException(YoutubePackException.Code.BLOCKED,
                    "YouTube bloque les t\u00e9l\u00e9chargements (\u00ab confirmez que vous n'\u00eates pas un robot \u00bb) : r\u00e9essayez dans quelques heures")
                    : new YoutubePackException(YoutubePackException.Code.NOTHING_DOWNLOADED, "aucune vid\u00e9o n'a pu \u00eatre t\u00e9l\u00e9charg\u00e9e");
        }
        // In the order chosen, the stories taken from the pack among them
        List<Video> converted = videos.stream().filter(v -> v.converted != null).collect(Collectors.toCollection(ArrayList::new));
        keepReadableSizes(converted, job);
        if (converted.isEmpty()) {
            throw new YoutubePackException(YoutubePackException.Code.FAILED, "aucune histoire n'a pu \u00eatre convertie");
        }

        // 4) Voices, images, archive
        job.step(YoutubePackJob.Step.VOICES, 0.85);
        List<YoutubePackBuilder.Story> stories = new ArrayList<>();
        for (Video v : converted) {
            stories.add(new YoutubePackBuilder.Story(v.title, "yt:" + v.id, v.group, v.converted, thumbnail(v.thumbnail),
                    v.thumbnail, v.duration));
        }
        int expectedVoices = stories.size() + 1 + (int) converted.stream().map(v -> v.group).distinct().count();
        Map<String, byte[]> spoken = new HashMap<>();
        int[] done = {0};
        int[] voiceFailures = {0};
        // The cover chosen in the preview
        BufferedImage coverPicture = null;
        byte[] coverFile = null;
        JsonObject coverSource = null;
        if (req.coverVideo != null) {
            Video cv = converted.stream().filter(v -> v.id.equals(req.coverVideo)).findFirst().orElse(null);
            coverPicture = cv == null ? null : thumbnail(cv.thumbnail);
            if (coverPicture != null) {
                coverSource = new JsonObject().put("video", req.coverVideo);
            } else {
                job.warn("miniature introuvable pour la couverture : mosa\u00efque \u00e0 la place");
            }
        } else if (req.coverImage != null) {
            BufferedImage img;
            try {
                img = ImageIO.read(new java.io.ByteArrayInputStream(req.coverImage));
            } catch (IOException | RuntimeException e) {
                img = null;
            }
            if (img != null) {
                coverPicture = YoutubePackBuilder.fit(img, YoutubePackBuilder.WIDTH, YoutubePackBuilder.HEIGHT);
                coverFile = req.coverImage;
            } else {
                job.warn("image de couverture illisible : mosa\u00efque \u00e0 la place");
            }
        }
        String packId = previous != null ? previous.packId : packId(req);
        if (previous == null) {
            Optional<JsonObject> same = sameLinks(packId);
            if (same.isPresent()) {
                // Same links, same identifier: the Lunii would take this pack for the one it may
                // already have, and keep that one
                packId = packId + "-" + Long.toString(System.currentTimeMillis(), 36);
                job.log("Un pack fait des m\u00eames liens est d\u00e9j\u00e0 dans la biblioth\u00e8que ("
                        + same.get().getString("path") + ") : celui-ci aura son propre identifiant, la Lunii pourra avoir les deux");
            }
        }
        // The videos asked for and not in the pack, at their place: "Compléter le pack" asks for them again
        List<YoutubePackBuilder.MissingVideo> missingVideos = new ArrayList<>();
        int before = 0;
        for (Video v : videos) {
            if (v.converted != null) {
                before++;
            } else if (v.missing != null) {
                missingVideos.add(new YoutubePackBuilder.MissingVideo(before, v.id, v.title, v.group, v.duration, v.missing.name()));
            }
        }
        YoutubePackBuilder.Settings settings = new YoutubePackBuilder.Settings(packTitle, req.description,
                packId, req.menuSize, req.autoplayNext, req.imageStyle)
                .withSource(new JsonObject().put("urls", new JsonArray(new ArrayList<>(req.urls))).put("options", req.optionsJson())
                                .put("cover", coverSource),
                        previous != null ? previous.version + 1 : 1)
                .withCover(coverPicture, coverFile, req.coverImageType)
                .withMissing(missingVideos);
        Path packFile = work.resolve("pack.zip");
        YoutubePackBuilder.Result built = YoutubePackBuilder.build(stories, settings, text -> {
            checkCancel(job);
            done[0]++;
            job.item(Math.min(done[0], expectedVoices), expectedVoices, text);
            job.progress(0.85 + 0.12 * Math.min(1.0, (double) done[0] / expectedVoices));
            if (spoken.containsKey(text)) {
                return spoken.get(text);
            }
            // A voice that keeps failing is not asked again for every title
            if (voiceFailures[0] >= MAX_VOICE_FAILURES) {
                return null;
            }
            // Nothing to read aloud (a title made of symbols only): left silent, and not held
            // against the voice
            if (!isSpeakable(text)) {
                spoken.put(text, null);
                return null;
            }
            byte[] wave;
            try {
                wave = speaker.speak(spokenText(text), req.engine, req.voice);
                voiceFailures[0] = 0;
            } catch (TitleVoiceException e) {
                // A text the voice service refuses says nothing about the voice itself
                if (e.getCode() != TitleVoiceException.Code.INVALID_REQUEST) {
                    voiceFailures[0]++;
                }
                job.warn("voix indisponible (" + e.getMessage() + ") : titre sans voix"
                        + (voiceFailures[0] >= MAX_VOICE_FAILURES ? " ; les titres suivants restent sans voix" : ""));
                wave = null;
            }
            checkCancel(job);
            spoken.put(text, wave);
            return wave;
        }, packFile);
        if (built.silentTitles > 0) {
            job.warn(built.silentTitles + " titre(s) sans voix : silencieux sur la Lunii. Vous pouvez les g\u00e9n\u00e9rer dans l'\u00e9diteur.");
        }

        job.step(YoutubePackJob.Step.WRITING, 0.97);
        checkCancel(job);
        // An update takes the place of the pack it updates
        String name = previous != null ? req.replace : libraryName(packTitle);
        if (!library.add(name, packFile)) {
            throw new YoutubePackException(YoutubePackException.Code.FAILED, "le pack n'a pas pu \u00eatre ajout\u00e9 \u00e0 la biblioth\u00e8que");
        }
        job.log("Pack ajout\u00e9 \u00e0 la biblioth\u00e8que : " + name + " (" + built.stories + " histoire(s))");
        // In the pack now: their download is no longer needed
        for (Video v : converted) {
            if (!v.reused) {
                deleteQuietly(cacheDir(v.id));
            }
        }
        removeCacheIfEmpty();
        JsonArray missing = new JsonArray();
        for (Video v : videos) {
            if (v.converted == null && v.missing != null) {
                missing.add(new JsonObject().put("id", v.id).put("title", v.title).put("reason", v.missing.name())
                        .put("retry", v.missing.retry).put("detail", v.missingDetail));
            }
        }
        if (!missing.isEmpty()) {
            job.log(missing.size() + " vid\u00e9o(s) manquante(s)"
                    + (missing.stream().anyMatch(o -> ((JsonObject) o).getBoolean("retry"))
                    ? " : \u00ab Compl\u00e9ter le pack \u00bb les demandera \u00e0 nouveau" : ""));
        }
        return new JsonObject()
                .put("missing", missing)
                .put("path", name)
                .put("uuid", built.uuid)
                .put("title", packTitle)
                .put("stories", built.stories)
                .put("skipped", videos.size() - built.stories)
                .put("silentTitles", built.silentTitles)
                .put("blocked", blocked)
                .put("updated", previous != null)
                .put("reused", reused);
    }

    // -- updating a pack made from YouTube

    /** The library file of a pack, refused when it is not a plain archive name of the library. */
    Path libraryPack(String name) {
        Path dir = library.directory();
        if (dir == null || name == null || !name.toLowerCase(Locale.ROOT).endsWith(".zip")
                || name.contains("/") || name.contains("\\") || name.equals("..") || name.startsWith(".")) {
            throw new YoutubePackException(YoutubePackException.Code.INVALID_REQUEST, "Nom de pack invalide : " + name);
        }
        Path p = dir.resolve(name).normalize();
        if (!p.getParent().equals(dir.normalize()) || !Files.isRegularFile(p)) {
            throw new YoutubePackException(YoutubePackException.Code.NOT_FOUND, "Pack introuvable dans la biblioth\u00e8que : " + name);
        }
        return p;
    }

    private static final int MAX_SOURCE_BYTES = 4 * 1024 * 1024;

    private static byte[] entry(java.util.zip.ZipFile zip, String name, int max) throws IOException {
        java.util.zip.ZipEntry e = zip.getEntry(name);
        if (e == null) {
            return null;
        }
        try (InputStream in = zip.getInputStream(e)) {
            byte[] bytes = in.readNBytes(max + 1);
            if (bytes.length > max) {
                throw new IOException("entr\u00e9e trop grande : " + name);
            }
            return bytes;
        }
    }

    /**
     * What a pack made from YouTube was made from: its links, settings, title, description and
     * videos ({@code id, title, group, duration}), plus its {@code path} and {@code version}.
     */
    public JsonObject source(String name) {
        Path pack = libraryPack(name);
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(pack.toFile(), StandardCharsets.UTF_8)) {
            byte[] raw = entry(zip, YoutubePackBuilder.SOURCE_ENTRY, MAX_SOURCE_BYTES);
            if (raw == null) {
                throw new YoutubePackException(YoutubePackException.Code.NOT_FOUND,
                        "Ce pack n'a pas \u00e9t\u00e9 cr\u00e9\u00e9 depuis YouTube par cette version de STUdio : recr\u00e9ez-le pour pouvoir le modifier");
            }
            JsonObject source = new JsonObject(new String(raw, StandardCharsets.UTF_8));
            byte[] story = entry(zip, "story.json", 64 * 1024 * 1024);
            int version = 1;
            if (story != null) {
                Object v = new JsonObject(new String(story, StandardCharsets.UTF_8)).getValue("version");
                version = v instanceof Number ? ((Number) v).intValue() : 1;
            }
            JsonArray videos = new JsonArray();
            for (Object o : Optional.ofNullable(source.getJsonArray("videos")).orElse(new JsonArray())) {
                if (o instanceof JsonObject) {
                    JsonObject v = (JsonObject) o;
                    JsonObject listed = new JsonObject().put("id", v.getString("id")).put("title", v.getString("title"))
                            .put("group", v.getString("group")).put("duration", v.getValue("duration"));
                    // Asked for when the pack was made, and not in it: why
                    Object missing = v.getValue("missing");
                    if (missing instanceof String && v.getString("audio") == null) {
                        listed.put("missing", missing);
                        listed.put("retry", Arrays.stream(Missing.values()).anyMatch(m -> m.name().equals(missing) && m.retry));
                    }
                    videos.add(listed);
                }
            }
            JsonObject cover = null;
            JsonObject kept = source.getJsonObject("cover");
            if (kept != null && kept.getString("video") != null) {
                cover = new JsonObject().put("video", kept.getString("video"));
            } else if (kept != null && kept.getString("image") != null) {
                byte[] picture = entry(zip, kept.getString("image"), YoutubePackRequest.MAX_COVER_BYTES);
                if (picture != null) {
                    String type = kept.getString("image").endsWith(".png") ? "png" : "jpeg";
                    cover = new JsonObject().put("image", "data:image/" + type + ";base64," + java.util.Base64.getEncoder().encodeToString(picture));
                }
            }
            return new JsonObject()
                    .put("path", pack.getFileName().toString())
                    .put("version", version)
                    .put("cover", cover)
                    .put("title", source.getString("title"))
                    .put("description", source.getString("description"))
                    .put("urls", Optional.ofNullable(source.getJsonArray("urls")).orElse(new JsonArray()))
                    .put("options", Optional.ofNullable(source.getJsonObject("options")).orElse(new JsonObject()))
                    .put("videos", videos);
        } catch (IOException | DecodeException | ClassCastException e) {
            throw new YoutubePackException(YoutubePackException.Code.FAILED, "Pack illisible : " + name + " (" + describe(e) + ")");
        }
    }

    /** The pack being updated: its identity, and where the audio of each of its videos is. */
    final class Previous {
        final Path file;
        final String packId;
        final int version;
        final Map<String, JsonObject> videos = new HashMap<>();

        Previous(Path file, String packId, int version) {
            this.file = file;
            this.packId = packId;
            this.version = version;
        }

        /** Takes the video's audio (and thumbnail) from the pack, when it has them. */
        boolean reuse(Video v, Path dir) throws IOException {
            JsonObject known = videos.get(v.id);
            if (known == null || known.getString("audio") == null) {
                return false;
            }
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(file.toFile(), StandardCharsets.UTF_8)) {
                java.util.zip.ZipEntry audio = zip.getEntry(known.getString("audio"));
                if (audio == null) {
                    return false;
                }
                Files.createDirectories(dir);
                Path mp3 = dir.resolve("audio.mp3");
                try (InputStream in = zip.getInputStream(audio)) {
                    Files.copy(in, mp3, StandardCopyOption.REPLACE_EXISTING);
                }
                String thumb = known.getString("thumbnail");
                java.util.zip.ZipEntry image = thumb == null ? null : zip.getEntry(thumb);
                if (image != null) {
                    Path jpg = dir.resolve("thumbnail.jpg");
                    try (InputStream in = zip.getInputStream(image)) {
                        Files.copy(in, jpg, StandardCopyOption.REPLACE_EXISTING);
                    }
                    v.thumbnail = jpg;
                }
                v.converted = mp3;
                v.reused = true;
                return true;
            }
        }
    }

    Previous previous(String name) throws IOException {
        Path pack = libraryPack(name);
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(pack.toFile(), StandardCharsets.UTF_8)) {
            byte[] raw = entry(zip, YoutubePackBuilder.SOURCE_ENTRY, MAX_SOURCE_BYTES);
            if (raw == null) {
                throw new YoutubePackException(YoutubePackException.Code.INVALID_REQUEST,
                        "Ce pack n'a pas \u00e9t\u00e9 cr\u00e9\u00e9 depuis YouTube : il ne peut pas \u00eatre mis \u00e0 jour ainsi");
            }
            JsonObject source;
            try {
                source = new JsonObject(new String(raw, StandardCharsets.UTF_8));
            } catch (DecodeException e) {
                throw new YoutubePackException(YoutubePackException.Code.FAILED, "Pack illisible : " + name);
            }
            byte[] story = entry(zip, "story.json", 64 * 1024 * 1024);
            int version = 1;
            if (story != null) {
                try {
                    Object v = new JsonObject(new String(story, StandardCharsets.UTF_8)).getValue("version");
                    version = v instanceof Number ? ((Number) v).intValue() : 1;
                } catch (DecodeException e) {
                    version = 1;
                }
            }
            String packId = source.getString("packId");
            if (packId == null || packId.isBlank()) {
                throw new YoutubePackException(YoutubePackException.Code.FAILED, "Pack illisible : " + name + " (identifiant manquant)");
            }
            Previous p = new Previous(pack, packId, version);
            for (Object o : Optional.ofNullable(source.getJsonArray("videos")).orElse(new JsonArray())) {
                if (o instanceof JsonObject && ((JsonObject) o).getString("id") != null) {
                    p.videos.put(((JsonObject) o).getString("id"), (JsonObject) o);
                }
            }
            return p;
        }
    }

    /**
     * A failure in words. A file system error's own message is often the bare path
     * ({@code AccessDeniedException: C:\...}): what happened is added.
     */
    static String describe(Throwable e) {
        if (e instanceof FileSystemException) {
            FileSystemException f = (FileSystemException) e;
            String what = e instanceof AccessDeniedException ? "acc\u00e8s refus\u00e9"
                    : e instanceof NoSuchFileException ? "fichier ou dossier introuvable"
                    : e instanceof FileAlreadyExistsException ? "le fichier existe d\u00e9j\u00e0"
                    : e instanceof DirectoryNotEmptyException ? "dossier non vide"
                    : "erreur de fichier";
            StringBuilder sb = new StringBuilder(what);
            if (f.getFile() != null) {
                sb.append(" : ").append(f.getFile());
            }
            if (f.getOtherFile() != null) {
                sb.append(" \u2192 ").append(f.getOtherFile());
            }
            if (f.getReason() != null && !f.getReason().isBlank()) {
                sb.append(" (").append(f.getReason().trim()).append(')');
            }
            return sb.toString();
        }
        return e.getMessage() != null && !e.getMessage().isBlank() ? e.getMessage() : e.toString();
    }

    /** Whether a text has something to read aloud: a letter or a digit. */
    static boolean isSpeakable(String text) {
        return text != null && text.codePoints().anyMatch(Character::isLetterOrDigit);
    }

    /** The text cut to what the voice service accepts, never in the middle of a character. */
    static String spokenText(String text) {
        if (text.codePointCount(0, text.length()) <= MAX_SPOKEN) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, MAX_SPOKEN));
    }

    /**
     * Leaves out the stories STUdio could not read back from the pack (and so neither convert nor
     * send): an audio larger than {@link ArchiveStoryPackReader#DEFAULT_MAX_ENTRY_BYTES}, or those
     * that would make the pack larger than {@link ArchiveStoryPackReader#DEFAULT_MAX_TOTAL_BYTES}.
     */
    void keepReadableSizes(List<Video> converted, YoutubePackJob job) throws IOException {
        long total = packReserveBytes;
        for (java.util.Iterator<Video> it = converted.iterator(); it.hasNext(); ) {
            Video v = it.next();
            long size = Files.size(v.converted);
            if (size > maxAudioBytes) {
                v.miss(Missing.TOO_LARGE, null);
                job.warn("vid\u00e9o ignor\u00e9e, trop longue pour la Lunii : " + v.title + " (" + megabytes(size)
                        + " Mo une fois convertie, au plus " + megabytes(maxAudioBytes) + " Mo par histoire ; "
                        + "r\u00e9duisez la dur\u00e9e maximale ou le d\u00e9bit)");
                it.remove();
            } else if (total + size + storyReserveBytes > maxPackBytes) {
                v.miss(Missing.PACK_FULL, null);
                job.warn("vid\u00e9o laiss\u00e9e de c\u00f4t\u00e9 : le pack d\u00e9passerait " + megabytes(maxPackBytes)
                        + " Mo, la taille la plus grande que STUdio sait relire : " + v.title);
                it.remove();
            } else {
                total += size + storyReserveBytes;
            }
        }
    }

    private static long megabytes(long bytes) {
        return Math.round(bytes / (1024.0 * 1024.0));
    }

    private static final Pattern VIDEO_ID = Pattern.compile("[A-Za-z0-9_-]{11}");

    /** A playlist entry that is a video, not a channel tab or a nested playlist. */
    static boolean isVideoEntry(JsonObject entry) {
        String id = entry.getString("id");
        String type = entry.getString("_type");
        String ie = entry.getString("ie_key");
        return id != null && VIDEO_ID.matcher(id).matches()
                && (type == null || "url".equals(type) || "video".equals(type))
                && (ie == null || "Youtube".equalsIgnoreCase(ie));
    }

    private static Video video(JsonObject info, String group) {
        String raw = Optional.ofNullable(info.getString("title")).filter(s -> !s.isBlank()).orElse(info.getString("id"));
        String author = Optional.ofNullable(info.getString("channel")).orElse(info.getString("uploader"));
        double duration = info.getValue("duration") instanceof Number ? ((Number) info.getValue("duration")).doubleValue() : 0;
        return new Video(info.getString("id"), raw, author, duration, group);
    }

    /** Lunii Pack's title handling for one playlist, or for the videos linked one by one. */
    static void arrangeTitles(List<Video> block, YoutubePackRequest req, YoutubePackJob job) {
        for (Video v : block) {
            v.title = req.cleanTitles ? YoutubeTitles.clean(v.raw, v.author) : v.raw;
        }
        if (req.cleanTitles) {
            List<String> t = YoutubeTitles.removeCommonPrefix(block.stream().map(v -> v.title).collect(Collectors.toList()));
            for (int i = 0; i < block.size(); i++) {
                block.get(i).title = t.get(i);
            }
        }
        if (req.seasons && block.size() >= 2) {
            YoutubeTitles.SeasonPlan plan = YoutubeTitles.seasonPlan(block.stream().map(v -> v.raw).collect(Collectors.toList()));
            if (plan != null) {
                for (int i = 0; i < block.size(); i++) {
                    if (plan.groups.get(i) != null) {
                        block.get(i).group = plan.groups.get(i);
                    }
                }
                List<Video> sorted = plan.order.stream().map(block::get).collect(Collectors.toList());
                block.clear();
                block.addAll(sorted);
                if (job != null) {
                    job.log("  rangement par saison : " + plan.groups.stream().filter(g -> g != null).distinct().count()
                            + " saison(s), \u00e9pisodes tri\u00e9s dans l'ordre");
                }
            }
        }
    }

    /**
     * The pack identifier, from which node uuids derive: the links asked for, so that two packs of
     * the same title stay two packs. Making the same pack again gives the same uuid (and version 1):
     * the device sees the pack it already has, and does not take the new one in its place; it must be
     * removed from the device first.
     */
    static String packId(YoutubePackRequest req) {
        List<String> urls = new ArrayList<>(req.urls);
        Collections.sort(urls);
        return "yt-" + YoutubePackBuilder.sha1(String.join("\n", urls).getBytes(StandardCharsets.UTF_8)).substring(0, 16);
    }

    /** A file name in the library that no pack has yet. */
    String libraryName(String title) {
        String base = YoutubeTitles.fileName(title);
        Path dir = library.directory();
        String name = base + ".zip";
        for (int k = 2; dir != null && Files.exists(dir.resolve(name)); k++) {
            name = base + " (" + k + ").zip";
        }
        return name;
    }

    // -- yt-dlp

    private List<String> common(Tools t) {
        List<String> c = new ArrayList<>(t.ytDlp);
        c.addAll(List.of("--ignore-config", "--encoding", "utf-8", "--no-playlist",
                // YouTube translates titles to the browser's language: ask for the wanted one
                "--extractor-args", "youtube:lang=" + language,
                "--add-headers", "Accept-Language:" + language + "," + language + "-FR;q=0.9,en;q=0.5"));
        for (String js : t.jsRuntimes) {
            c.add("--js-runtimes");
            c.add(js);
        }
        return c;
    }

    /** {@code yt-dlp -J --flat-playlist}: one video, or a playlist and its entries. Null when unreadable. */
    JsonObject metadata(Tools t, String url, YoutubePackJob job) throws IOException, InterruptedException {
        List<String> cmd = common(t);
        cmd.addAll(List.of("--flat-playlist", "--ignore-errors", "--no-warnings", "-J", "--", url));
        StringBuffer out = new StringBuffer();
        // Filled by the threads reading the program's two outputs
        List<String> errors = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean blocked = new AtomicBoolean();
        int code = runner.run(cmd, (line, err) -> {
            if (err) {
                errors.add(line);
                if (isBlocked(line)) {
                    blocked.set(true);
                }
            } else {
                out.append(line).append('\n');
            }
        }, Duration.ofMinutes(5), job::isCancelRequested);
        if (blocked.get()) {
            throw new YoutubePackException(YoutubePackException.Code.BLOCKED,
                    "YouTube bloque les requ\u00eates (\u00ab confirmez que vous n'\u00eates pas un robot \u00bb) : r\u00e9essayez dans quelques heures");
        }
        String json = out.toString().trim();
        if (json.isEmpty() || "null".equals(json)) {
            job.warn("lien illisible (vid\u00e9o priv\u00e9e, supprim\u00e9e ou lien invalide) : " + url + lastError(errors, code));
            return null;
        }
        try {
            return new JsonObject(json.substring(json.indexOf('{')));
        } catch (DecodeException | StringIndexOutOfBoundsException e) {
            job.warn("r\u00e9ponse de yt-dlp illisible pour " + url + lastError(errors, code));
            return null;
        }
    }

    static boolean isBlocked(String line) {
        String l = line.toLowerCase(Locale.ROOT);
        return BLOCKED_WORDS.stream().anyMatch(l::contains);
    }

    private static String lastError(List<String> lines, int code) {
        List<String> errors;
        synchronized (lines) {
            // A synchronized list: an output thread may still be adding to it
            errors = new ArrayList<>(lines);
        }
        for (int i = errors.size() - 1; i >= 0; i--) {
            String e = errors.get(i).replaceAll("\u001b\\[[0-9;]*m", "").trim();
            if (!e.isEmpty()) {
                e = e.replaceFirst("^ERROR:\\s*", "");
                return " (" + (e.length() > 200 ? e.substring(0, 200) + "\u2026" : e) + ")";
            }
        }
        return code != 0 ? " (code " + code + ")" : "";
    }

    static final class BlockedException extends IOException {
        BlockedException() {
            super("blocked by YouTube");
        }
    }

    interface Progress {
        void fraction(double f);
    }

    /** Downloads the best audio and the thumbnail (as JPEG) of a video into {@code dir}. */
    void download(Tools t, Video v, Path dir, YoutubePackJob job, Progress progress) throws IOException, InterruptedException {
        Files.createDirectories(dir);
        List<String> cmd = common(t);
        cmd.addAll(List.of("--newline", "--no-mtime", "--sleep-requests", "1",
                "-f", "bestaudio/best",
                "-o", outputTemplate(dir),
                "--write-thumbnail", "--convert-thumbnails", "jpg"));
        if (isAbsolutePath(t.ffmpeg)) {
            // A bare "ffmpeg" is found on the PATH by yt-dlp itself; a relative location would not be
            cmd.addAll(List.of("--ffmpeg-location", t.ffmpeg));
        }
        cmd.addAll(List.of("--", "https://www.youtube.com/watch?v=" + v.id));
        // Filled by the threads reading the program's two outputs
        List<String> errors = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean blocked = new AtomicBoolean();
        int code = runner.run(cmd, (line, err) -> {
            Matcher m = DOWNLOAD_PROGRESS.matcher(line);
            if (m.find()) {
                progress.fraction(Math.min(1, Double.parseDouble(m.group(1)) / 100));
            } else if (err) {
                errors.add(line);
            }
            if (isBlocked(line)) {
                blocked.set(true);
            }
        }, downloadTimeout, job::isCancelRequested);
        if (blocked.get()) {
            throw new BlockedException();
        }
        Path audio;
        try (Stream<Path> files = Files.list(dir)) {
            audio = files.filter(p -> isAudioFile(p.getFileName().toString()))
                    .max(Comparator.comparingLong(p -> p.toFile().length()))
                    .orElse(null);
        }
        if (audio == null) {
            String why = lastError(errors, code);
            throw new IOException(why.isEmpty() ? "aucun fichier audio" : why.substring(2, why.length() - 1));
        }
        if (code != 0) {
            // The audio is complete (partial downloads stay ".part"): only a post-processing step,
            // usually the thumbnail conversion, failed
            job.log("  ! yt-dlp a signal\u00e9 une erreur apr\u00e8s le t\u00e9l\u00e9chargement" + lastError(errors, code)
                    + " : l'audio est gard\u00e9");
        }
        v.audio = audio;
        Path thumb = dir.resolve("media.jpg");
        v.thumbnail = Files.isRegularFile(thumb) ? thumb : null;
    }

    /**
     * Downloads a video, and tries once more when that fails for a reason that may not last: after
     * updating yt-dlp (STUdio's copy, once per creation) when YouTube seems to have changed, after a
     * short pause otherwise. A video that is private, removed or restricted is not asked again.
     */
    void downloadWithRetry(Tools t, Video v, Path dir, YoutubePackJob job, Progress progress, boolean[] ytDlpUpdated)
            throws IOException, InterruptedException {
        try {
            download(t, v, dir, job, progress);
            return;
        } catch (BlockedException e) {
            throw e;
        } catch (IOException e) {
            // A download that took the whole time allowed is not started again
            if (unavailable(e.getMessage()) || e instanceof TitleVoiceService.CommandTimeoutException) {
                throw e;
            }
            if (outdated(e.getMessage()) && !ytDlpUpdated[0] && canUpdateYtDlp(t)) {
                ytDlpUpdated[0] = true;
                job.log("  \u00e9chec (" + describe(e) + ") : YouTube a peut-\u00eatre chang\u00e9, mise \u00e0 jour de yt-dlp puis nouvel essai");
                runUpdate(t, job);
            } else {
                long ms = Math.max(RETRY_PAUSE_MIN_MILLIS, pauseMinMillis);
                job.log("  \u00e9chec (" + describe(e) + ") : nouvel essai dans " + Math.round(ms / 1000.0) + " s");
                sleeper.pause(ms, job::isCancelRequested);
            }
            checkCancel(job);
        }
        download(t, v, dir, job, progress);
    }

    /** Shortest pause before trying a failed download again. */
    static final long RETRY_PAUSE_MIN_MILLIS = 5_000;

    /** What yt-dlp says of a video nobody can download this way: trying again will not help. */
    private static final List<String> UNAVAILABLE_WORDS = List.of("private video", "vid\u00e9o priv\u00e9e",
            "video unavailable", "vid\u00e9o non disponible", "has been removed", "been terminated", "confirm your age",
            "confirmer votre \u00e2ge", "members-only", "join this channel", "copyright", "not available in your country",
            "premieres in", "live event will begin", "is not a valid url", "does not exist");
    /** What yt-dlp says when YouTube changed and a newer yt-dlp is needed. */
    private static final List<String> OUTDATED_WORDS = List.of("unable to extract", "failed to extract", "nsig",
            "signature", "requested format is not available", "http error 403", "precondition check failed",
            "please report this issue", "player response", "only images are available");

    static boolean unavailable(String error) {
        String e = error == null ? "" : error.toLowerCase(Locale.ROOT);
        return UNAVAILABLE_WORDS.stream().anyMatch(e::contains);
    }

    static boolean outdated(String error) {
        String e = error == null ? "" : error.toLowerCase(Locale.ROOT);
        return OUTDATED_WORDS.stream().anyMatch(e::contains);
    }

    /** The finished audio download of a video in its folder, or null. */
    static Path cachedAudio(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return null;
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> isAudioFile(p.getFileName().toString()))
                    .filter(p -> p.toFile().length() > 0)
                    .max(Comparator.comparingLong(p -> p.toFile().length()))
                    .orElse(null);
        }
    }

    /** Takes a video downloaded by an earlier creation. */
    static void useCached(Video v, Path dir) throws IOException {
        v.audio = cachedAudio(dir);
        Path thumb = dir.resolve("media.jpg");
        v.thumbnail = Files.isRegularFile(thumb) ? thumb : null;
        // Touched: kept as long as it is in use
        try {
            Files.setLastModifiedTime(dir, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));
        } catch (IOException e) {
            LOGGER.debug("Could not touch " + dir + ": " + e.getMessage());
        }
    }

    /** The folder of a download that brought nothing worth keeping is removed. */
    static void forgetIfEmpty(Path dir) {
        try {
            if (cachedAudio(dir) == null && Files.isDirectory(dir)) {
                try (Stream<Path> files = Files.list(dir)) {
                    // A partial download (.part) is kept: yt-dlp resumes it
                    if (files.noneMatch(p -> p.getFileName().toString().contains(".part"))) {
                        deleteQuietly(dir);
                    }
                }
            }
        } catch (IOException | java.io.UncheckedIOException e) {
            LOGGER.debug("Could not check " + dir + ": " + e.getMessage());
        }
    }

    /**
     * The pack of the library made from the same links as a new pack ({@code {path, title}}): the
     * same identifier, which the Lunii would take for the same pack.
     */
    Optional<JsonObject> sameLinks(String packId) {
        Path dir = library.directory();
        if (dir == null || !Files.isDirectory(dir)) {
            return Optional.empty();
        }
        List<Path> zips;
        try (Stream<Path> files = Files.list(dir)) {
            zips = files.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip"))
                    .filter(Files::isRegularFile)
                    .sorted()
                    .collect(Collectors.toList());
        } catch (IOException | java.io.UncheckedIOException e) {
            LOGGER.debug("Could not list the library: " + e.getMessage());
            return Optional.empty();
        }
        for (Path zipFile : zips) {
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(zipFile.toFile(), StandardCharsets.UTF_8)) {
                byte[] raw = entry(zip, YoutubePackBuilder.SOURCE_ENTRY, MAX_SOURCE_BYTES);
                if (raw == null) {
                    continue;
                }
                JsonObject source = new JsonObject(new String(raw, StandardCharsets.UTF_8));
                if (packId.equals(source.getString("packId"))) {
                    return Optional.of(new JsonObject().put("path", zipFile.getFileName().toString())
                            .put("title", source.getString("title")));
                }
            } catch (IOException | RuntimeException e) {
                // Not a pack made from YouTube, or unreadable: not the one
            }
        }
        return Optional.empty();
    }

    /**
     * yt-dlp's {@code -o} template for {@code dir}: a "%" of the path is doubled, else yt-dlp would
     * read it as a field of the template.
     */
    static String outputTemplate(Path dir) {
        return dir.toString().replace("%", "%%") + File.separator + "media.%(ext)s";
    }

    /**
     * A finished audio download: {@code media.<ext>}, neither the thumbnail nor what yt-dlp leaves
     * from an unfinished download ({@code .part}, {@code .part-Frag3}, {@code .ytdl}, {@code .temp}).
     */
    static boolean isAudioFile(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (!n.startsWith("media.") || n.contains(".part") || n.contains("-frag") || n.contains(".ytdl") || n.contains(".temp.")) {
            return false;
        }
        int dot = n.lastIndexOf('.');
        return dot < n.length() - 1 && !NOT_AUDIO.contains(n.substring(dot + 1));
    }

    /**
     * The thumbnail, already at the size of the device's screen: a full-resolution picture of every
     * video kept in memory until the pack is written would weigh hundreds of megabytes.
     */
    static BufferedImage thumbnail(Path p) {
        if (p == null) {
            return null;
        }
        try {
            BufferedImage img = ImageIO.read(p.toFile());
            return img == null ? null : YoutubePackBuilder.fit(YoutubePackBuilder.trimBars(img),
                    YoutubePackBuilder.WIDTH, YoutubePackBuilder.HEIGHT);
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Unreadable thumbnail " + p + ": " + e.getMessage());
            return null;
        }
    }

    // -- cuts and conversion

    /** The parts of the video to keep once SponsorBlock's segments are removed; empty means all of it. */
    List<double[]> keptIntervals(Video v, YoutubePackJob job) throws InterruptedException {
        List<double[]> cut;
        try {
            cut = sponsorBlock.segments(v.id);
        } catch (IOException e) {
            job.log("  SponsorBlock injoignable (" + e.getMessage() + ") : pas de coupe pour " + v.title);
            return List.of();
        }
        List<double[]> keep = keptIntervals(v.duration, cut);
        if (!keep.isEmpty()) {
            double end = v.duration > 0 ? v.duration : keep.get(keep.size() - 1)[1];
            double removed = end - keep.stream().mapToDouble(k -> Math.min(k[1], end) - k[0]).sum();
            if (removed > 1) {
                job.log("  " + v.title + " : " + hms(removed) + " retir\u00e9es (g\u00e9n\u00e9riques, autopromo)");
            }
        }
        return keep;
    }

    /** Port of Lunii Pack's {@code calculer_coupes}, without manual bounds. */
    static List<double[]> keptIntervals(double duration, List<double[]> cut) {
        if (cut == null || cut.isEmpty()) {
            return List.of();
        }
        double end = duration > 0 ? duration : 1e7;
        List<double[]> keep = new ArrayList<>();
        keep.add(new double[]{0, end});
        List<double[]> sorted = new ArrayList<>(cut);
        sorted.sort(Comparator.comparingDouble(s -> s[0]));
        for (double[] s : sorted) {
            List<double[]> next = new ArrayList<>();
            for (double[] k : keep) {
                if (s[1] <= k[0] || s[0] >= k[1]) {
                    next.add(k);
                } else {
                    if (s[0] > k[0]) {
                        next.add(new double[]{k[0], s[0]});
                    }
                    if (s[1] < k[1]) {
                        next.add(new double[]{s[1], k[1]});
                    }
                }
            }
            keep = next;
        }
        keep.removeIf(k -> k[1] - k[0] <= 0.5);
        // Nothing left: the cuts are ignored rather than an empty story
        return keep;
    }

    static List<String> convertCommand(String ffmpeg, Path in, Path out, List<double[]> keep, int bitrate) {
        List<String> filters = new ArrayList<>();
        if (!keep.isEmpty()) {
            String expr = keep.stream().map(k -> String.format(Locale.ROOT, "between(t,%.3f,%.3f)", k[0], k[1]))
                    .collect(Collectors.joining("+"));
            filters.add("aselect='" + expr + "'");
            filters.add("asetpts=N/SR/TB");
        }
        filters.add("loudnorm=I=-16:TP=-1:LRA=11");
        return List.of(ffmpeg, "-hide_banner", "-nostdin", "-loglevel", "error", "-y", "-i", in.toString(),
                "-vn", "-map_metadata", "-1", "-af", String.join(",", filters),
                "-ac", "1", "-ar", "44100", "-c:a", "libmp3lame", "-b:a", bitrate + "k", out.toString());
    }

    /** Mono MP3 at 44.1 kHz, normalised volume, no metadata, as Lunii Pack makes them. */
    void convert(Tools t, Path in, Path out, List<double[]> keep, int bitrate, YoutubePackJob job) throws IOException, InterruptedException {
        // ffmpeg's two outputs are read by two threads: a plain list would lose lines or break
        List<String> errors = Collections.synchronizedList(new ArrayList<>());
        int code = runner.run(convertCommand(t.ffmpeg, in, out, keep, bitrate), (line, err) -> errors.add(line),
                convertTimeout, job::isCancelRequested);
        if (code != 0 || !Files.isRegularFile(out) || Files.size(out) == 0) {
            String why = lastError(errors, code);
            throw new IOException("fichier audio illisible" + why);
        }
    }

    // -- helpers

    static String hms(double seconds) {
        long s = Math.round(seconds);
        long h = s / 3600;
        long m = (s / 60) % 60;
        return h > 0 ? String.format("%d h %02d", h, m) : String.format("%d min %02d", m, s % 60);
    }

    private static void sleep(long millis, BooleanSupplier cancelled) throws InterruptedException {
        long end = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < end && !cancelled.getAsBoolean()) {
            Thread.sleep(Math.min(200, Math.max(1, end - System.currentTimeMillis())));
        }
    }

    /**
     * Removes the temporary folder. On Windows a file just written or just released can stay
     * locked for a moment (antivirus, indexer, a process being killed): tried again a few times
     * before giving up.
     */
    static void deleteQuietly(Path dir) {
        for (int attempt = 0; attempt < 10 && Files.exists(dir); attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(100L * attempt);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try (Stream<Path> paths = Files.walk(dir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            } catch (IOException | java.io.UncheckedIOException e) {
                LOGGER.debug("Could not walk " + dir + ": " + e.getMessage());
            }
        }
        if (Files.exists(dir)) {
            LOGGER.warn("Could not remove the temporary folder " + dir);
        }
    }

    /** SponsorBlock's public API; 404 means no known segment. */
    static final class SponsorBlockApi implements SponsorBlock {
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

        @Override
        public List<double[]> segments(String videoId) throws IOException, InterruptedException {
            String categories = new JsonArray(SPONSORBLOCK_CATEGORIES).encode();
            URI uri = URI.create("https://sponsor.ajay.app/api/skipSegments?videoID=" + URLEncoder.encode(videoId, StandardCharsets.UTF_8)
                    + "&categories=" + URLEncoder.encode(categories, StandardCharsets.UTF_8));
            HttpResponse<String> resp = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10))
                    .header("User-Agent", "studio-lunii").GET().build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 404) {
                return List.of();
            }
            if (resp.statusCode() != 200) {
                throw new IOException("HTTP " + resp.statusCode());
            }
            return parseSegments(resp.body());
        }
    }

    static List<double[]> parseSegments(String body) throws IOException {
        List<double[]> res = new ArrayList<>();
        try {
            for (Object o : new JsonArray(body)) {
                if (!(o instanceof JsonObject)) {
                    continue;
                }
                JsonObject s = (JsonObject) o;
                JsonArray seg = s.getJsonArray("segment");
                if (!"skip".equals(s.getString("actionType", "skip")) || seg == null || seg.size() < 2) {
                    continue;
                }
                res.add(new double[]{((Number) seg.getValue(0)).doubleValue(), ((Number) seg.getValue(1)).doubleValue()});
            }
        } catch (DecodeException | ClassCastException e) {
            throw new IOException("r\u00e9ponse illisible");
        }
        return res;
    }

    /** Starts the program directly (no shell), reads its output as UTF-8, kills it on timeout or cancel. */
    static final class ProcessRunner implements CommandRunner {
        /**
         * Empty folder the programs start in, or null for STUdio's own. Python puts the current
         * folder first in its module path (with {@code -E}, unlike {@code -I}): a {@code yt_dlp.py}
         * or {@code edge_tts.py} lying in STUdio's folder would be run instead of the package.
         */
        private final Path directory;

        ProcessRunner(Path directory) {
            this.directory = directory;
        }

        @Override
        public int run(List<String> command, LineSink sink, Duration timeout, BooleanSupplier cancelled) throws IOException, InterruptedException {
            ProcessBuilder pb = new ProcessBuilder(command);
            if (directory != null) {
                pb.directory(Files.createDirectories(directory).toFile());
                pb.command(programRelativeToStudio(command));
            }
            pb.redirectInput(ProcessBuilder.Redirect.from(new File(windows() ? "NUL" : "/dev/null")));
            // A standalone yt-dlp writes UTF-8 too (Python with -E ignores this variable, and is given --encoding)
            pb.environment().put("PYTHONIOENCODING", "utf-8");
            Process process = pb.start();
            Thread out = pump(process.getInputStream(), false, sink);
            Thread err = pump(process.getErrorStream(), true, sink);
            long deadline = System.nanoTime() + timeout.toNanos();
            boolean finished = false;
            try {
                while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                    if (cancelled.getAsBoolean()) {
                        throw new YoutubePackException(YoutubePackException.Code.CANCELLED, "cr\u00e9ation annul\u00e9e");
                    }
                    if (System.nanoTime() > deadline) {
                        throw new TitleVoiceService.CommandTimeoutException("d\u00e9lai d\u00e9pass\u00e9 (" + timeout.toMinutes() + " min)");
                    }
                }
                finished = true;
                out.join(5000);
                err.join(5000);
                return process.exitValue();
            } finally {
                if (!finished) {
                    // The children too (ffmpeg started by yt-dlp), and waited for: on Windows a
                    // process still running keeps its files locked, and the temporary folder could
                    // not be removed
                    List<ProcessHandle> children = process.descendants().collect(Collectors.toList());
                    children.forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                    try {
                        process.onExit().get(5, TimeUnit.SECONDS);
                        for (ProcessHandle child : children) {
                            child.onExit().get(5, TimeUnit.SECONDS);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (Exception e) {
                        LOGGER.warn("Process did not exit after being killed: " + command.get(0));
                    }
                    out.join(2000);
                    err.join(2000);
                }
            }
        }

        /** A program given by a relative path ("venv/bin/python") stays relative to STUdio's folder, not to the empty one. */
        static List<String> programRelativeToStudio(List<String> command) {
            String program = command.get(0);
            if (program.indexOf('/') < 0 && program.indexOf('\\') < 0) {
                return command;
            }
            try {
                Path p = Paths.get(program);
                if (p.isAbsolute()) {
                    return command;
                }
                List<String> c = new ArrayList<>(command);
                c.set(0, p.toAbsolutePath().toString());
                return c;
            } catch (InvalidPathException e) {
                return command;
            }
        }

        private static Thread pump(InputStream in, boolean stderr, LineSink sink) {
            Thread t = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        try {
                            sink.line(line, stderr);
                        } catch (RuntimeException e) {
                            LOGGER.debug("Output line handler failed: " + e.getMessage());
                        }
                    }
                } catch (IOException e) {
                    // the process ended or was killed
                }
            }, "youtube-pack-output");
            t.setDaemon(true);
            t.start();
            return t;
        }
    }
}
