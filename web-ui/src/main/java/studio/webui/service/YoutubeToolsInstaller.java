/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package studio.webui.service;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Downloads the programs a pack from YouTube needs (yt-dlp, ffmpeg, and Deno for YouTube's
 * protections) into STUdio's own folder, {@code ~/.studio/tools}, so that nothing has to be
 * installed by hand: no Python, no PATH to edit.
 *
 * <p>Only the official builds are used, each checked against the SHA-256 published beside it:
 * yt-dlp's standalone program, the ffmpeg builds the yt-dlp project publishes for it (Windows), and
 * Deno's. One installation at a time, in the background; {@link #status()} tells how it goes.
 */
public class YoutubeToolsInstaller {

    private static final Logger LOGGER = LoggerFactory.getLogger(YoutubeToolsInstaller.class);

    public static final String DIR_PROP = "studio.youtube.toolsDir";

    /** STUdio's copy of yt-dlp is updated ({@code yt-dlp -U}) when it was last checked this long ago. */
    static final Duration UPDATE_EVERY = Duration.ofDays(7);
    static final String UPDATE_MARKER = "yt-dlp.checked";

    public enum Tool {
        YT_DLP("ytDlp", "yt-dlp"),
        FFMPEG("ffmpeg", "ffmpeg"),
        DENO("deno", "Deno");

        /** Name in the JSON of the API. */
        public final String id;
        public final String label;

        Tool(String id, String label) {
            this.id = id;
            this.label = label;
        }

        public static Tool fromId(String id) {
            for (Tool t : values()) {
                if (t.id.equals(id)) {
                    return t;
                }
            }
            return null;
        }
    }

    /** Where a program comes from: a file, or a zip holding it, and the list of SHA-256 sums beside it. */
    static final class Source {
        final URI url;
        final URI sums;
        /** File name, looked for in the list of sums. */
        final String asset;
        /** Files taken out of the zip (by name, wherever they are in it), or empty for a plain program. */
        final List<String> fromZip;

        Source(String url, String sums, List<String> fromZip) {
            this.url = URI.create(url);
            this.sums = URI.create(sums);
            this.asset = url.substring(url.lastIndexOf('/') + 1);
            this.fromZip = fromZip;
        }
    }

    /** Downloads, replaced in tests. */
    public interface Downloader {
        String text(URI uri) throws IOException, InterruptedException;

        /** Writes the file to {@code out}, telling {@code progress} the bytes read and the total (-1 when unknown). */
        void download(URI uri, OutputStream out, Progress progress, BooleanSupplier cancelled) throws IOException, InterruptedException;
    }

    public interface Progress {
        void bytes(long done, long total);
    }

    private final Path dir;
    private final boolean windows;
    private final Map<Tool, Source> sources;
    private final Downloader downloader;

    // State of the installation, under this object's lock
    private boolean running;
    private boolean cancelRequested;
    private Tool step;
    private long done;
    private long total = -1;
    private String error;
    private final List<Tool> installed = new ArrayList<>();
    private final List<Tool> queued = new ArrayList<>();

    /** STUdio's installer: {@code ~/.studio/tools}, the programs of this computer, downloaded from GitHub. */
    public YoutubeToolsInstaller() {
        this(defaultDir(), System.getProperty("os.name", ""), System.getProperty("os.arch", ""), new HttpDownloader());
    }

    public YoutubeToolsInstaller(Path dir, String osName, String osArch, Downloader downloader) {
        this.dir = dir.toAbsolutePath();
        this.windows = osName.toLowerCase(Locale.ROOT).startsWith("windows");
        this.sources = sources(osName, osArch);
        this.downloader = downloader;
    }

    static Path defaultDir() {
        String prop = System.getProperty(DIR_PROP);
        if (prop != null && !prop.isBlank()) {
            return Paths.get(prop);
        }
        return Paths.get(System.getProperty("user.home"), ".studio", "tools");
    }

    /** The builds offered on this system; a tool without one must be installed by hand. */
    static Map<Tool, Source> sources(String osName, String osArch) {
        String os = osName.toLowerCase(Locale.ROOT);
        String arch = osArch.toLowerCase(Locale.ROOT);
        boolean x64 = arch.equals("amd64") || arch.equals("x86_64") || arch.equals("x64");
        boolean arm64 = arch.equals("aarch64") || arch.equals("arm64");
        String ytDlp = "https://github.com/yt-dlp/yt-dlp/releases/latest/download/";
        String ytDlpSums = ytDlp + "SHA2-256SUMS";
        String ffmpeg = "https://github.com/yt-dlp/FFmpeg-Builds/releases/download/latest/";
        String ffmpegSums = ffmpeg + "checksums.sha256";
        String deno = "https://github.com/denoland/deno/releases/latest/download/";
        Map<Tool, Source> s = new EnumMap<>(Tool.class);
        if (os.startsWith("windows")) {
            if (x64) {
                s.put(Tool.YT_DLP, new Source(ytDlp + "yt-dlp.exe", ytDlpSums, List.of()));
                s.put(Tool.FFMPEG, new Source(ffmpeg + "ffmpeg-master-latest-win64-gpl.zip", ffmpegSums,
                        List.of("ffmpeg.exe", "ffprobe.exe")));
                s.put(Tool.DENO, denoSource(deno, "x86_64-pc-windows-msvc", "deno.exe"));
            } else if (arm64) {
                s.put(Tool.YT_DLP, new Source(ytDlp + "yt-dlp_arm64.exe", ytDlpSums, List.of()));
            }
        } else if (os.startsWith("mac") || os.startsWith("darwin")) {
            s.put(Tool.YT_DLP, new Source(ytDlp + "yt-dlp_macos", ytDlpSums, List.of()));
            if (x64 || arm64) {
                s.put(Tool.DENO, denoSource(deno, (arm64 ? "aarch64" : "x86_64") + "-apple-darwin", "deno"));
            }
        } else if (os.startsWith("linux")) {
            if (x64 || arm64) {
                s.put(Tool.YT_DLP, new Source(ytDlp + (arm64 ? "yt-dlp_linux_aarch64" : "yt-dlp_linux"), ytDlpSums, List.of()));
                s.put(Tool.DENO, denoSource(deno, (arm64 ? "aarch64" : "x86_64") + "-unknown-linux-gnu", "deno"));
            }
        }
        return s;
    }

    private static Source denoSource(String base, String target, String exe) {
        String zip = "deno-" + target + ".zip";
        return new Source(base + zip, base + zip + ".sha256sum", List.of(exe));
    }

    // -- what is there

    public Path directory() {
        return dir;
    }

    private String exe(String name) {
        return windows ? name + ".exe" : name;
    }

    Path location(Tool tool) {
        switch (tool) {
            case YT_DLP:
                return dir.resolve(exe("yt-dlp"));
            case FFMPEG:
                return dir.resolve("ffmpeg").resolve(exe("ffmpeg"));
            default:
                return dir.resolve("deno").resolve(exe("deno"));
        }
    }

    /** STUdio's copy of the program, or null when it has not been installed. */
    public Path installed(Tool tool) {
        Path p = location(tool);
        return Files.isRegularFile(p) ? p : null;
    }

    public boolean canInstall(Tool tool) {
        return sources.containsKey(tool);
    }

    // -- installation

    /**
     * Starts installing the given programs, in the background. False when an installation is
     * already under way, or when none of them can be installed on this system.
     */
    public synchronized boolean start(Collection<Tool> wanted) {
        if (running) {
            return false;
        }
        List<Tool> todo = new ArrayList<>();
        for (Tool t : Tool.values()) {
            if (wanted.contains(t) && canInstall(t)) {
                todo.add(t);
            }
        }
        if (todo.isEmpty()) {
            return false;
        }
        running = true;
        cancelRequested = false;
        error = null;
        installed.clear();
        queued.clear();
        queued.addAll(todo);
        step = null;
        done = 0;
        total = -1;
        Thread thread = new Thread(() -> run(todo), "youtube-tools-install");
        thread.setDaemon(true);
        thread.start();
        return true;
    }

    public synchronized void cancel() {
        if (running) {
            cancelRequested = true;
        }
    }

    private synchronized boolean cancelled() {
        return cancelRequested;
    }

    public synchronized boolean isRunning() {
        return running;
    }

    /** {@code {running, step, done, total, installed: [...], queued: [...], error}} */
    public synchronized JsonObject status() {
        JsonArray inst = new JsonArray();
        installed.forEach(t -> inst.add(t.id));
        JsonArray q = new JsonArray();
        queued.forEach(t -> q.add(t.id));
        return new JsonObject()
                .put("running", running)
                .put("step", step == null ? null : step.id)
                .put("done", done)
                .put("total", total)
                .put("installed", inst)
                .put("queued", q)
                .put("error", error)
                .put("directory", dir.toString());
    }

    void run(List<Tool> todo) {
        String failure = null;
        try {
            for (Tool t : todo) {
                synchronized (this) {
                    step = t;
                    done = 0;
                    total = -1;
                }
                install(t);
                synchronized (this) {
                    installed.add(t);
                    queued.remove(t);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failure = "installation interrompue";
        } catch (CancelledException e) {
            failure = "installation annulée";
        } catch (IOException | RuntimeException e) {
            Tool t;
            synchronized (this) {
                t = step;
            }
            LOGGER.warn("Could not install " + (t == null ? "the YouTube tools" : t.label), e);
            failure = (t == null ? "" : t.label + " : ") + describe(e);
        } finally {
            synchronized (this) {
                running = false;
                error = failure;
                step = null;
            }
        }
    }

    private static String describe(Exception e) {
        String m = e.getMessage();
        if (e instanceof java.net.UnknownHostException || e instanceof java.net.ConnectException
                || e instanceof java.net.http.HttpConnectTimeoutException) {
            return "GitHub injoignable, vérifiez la connexion à Internet (" + e.getClass().getSimpleName()
                    + (m == null ? "" : " : " + m) + ")";
        }
        return m == null || m.isBlank() ? e.getClass().getSimpleName() : m;
    }

    static final class CancelledException extends IOException {
        CancelledException() {
            super("cancelled");
        }
    }

    /** Downloads one program, checks it, and puts it in place of the previous copy. */
    void install(Tool tool) throws IOException, InterruptedException {
        Source source = sources.get(tool);
        Path work = Files.createDirectories(dir).resolve(".download");
        deleteTree(work);
        Files.createDirectories(work);
        try {
            Path file = work.resolve(source.asset);
            LOGGER.info("Downloading " + source.url + " to " + file);
            try (OutputStream out = Files.newOutputStream(file)) {
                downloader.download(source.url, out, (d, tot) -> {
                    synchronized (this) {
                        done = d;
                        total = tot;
                    }
                }, this::cancelled);
            }
            if (cancelled()) {
                throw new CancelledException();
            }
            String actual = sha256(file);
            String expected = expectedSum(source);
            if (!actual.equalsIgnoreCase(expected)) {
                // A "latest" build being replaced while it was downloaded: its new sum is published with it
                String again = expectedSum(source);
                if (!actual.equalsIgnoreCase(again)) {
                    throw new IOException("le fichier téléchargé ne correspond pas à sa somme de contrôle ("
                            + source.asset + ")");
                }
            }
            Path target = location(tool);
            if (source.fromZip.isEmpty()) {
                makeExecutable(file);
                Files.createDirectories(target.getParent());
                move(file, target);
            } else {
                Path unzipped = Files.createDirectories(work.resolve("unzipped"));
                unzip(file, unzipped, source.fromZip);
                source.fromZip.forEach(n -> makeExecutable(unzipped.resolve(n)));
                // The folder of the program, replaced as a whole
                Path folder = target.getParent();
                Path old = work.resolve("old");
                if (Files.exists(folder)) {
                    move(folder, old);
                }
                try {
                    move(unzipped, folder);
                } catch (IOException e) {
                    if (Files.exists(old) && !Files.exists(folder)) {
                        move(old, folder);
                    }
                    throw e;
                }
            }
            if (tool == Tool.YT_DLP) {
                // Just downloaded: the latest one
                touch(dir.resolve(UPDATE_MARKER));
            }
            LOGGER.info(tool.label + " installed in " + target);
        } finally {
            deleteTree(work);
        }
    }

    private String expectedSum(Source source) throws IOException, InterruptedException {
        String sums = downloader.text(source.sums);
        String sum = findSum(sums, source.asset);
        if (sum == null) {
            throw new IOException("somme de contrôle introuvable pour " + source.asset);
        }
        return sum;
    }

    private static final Pattern HEX64 = Pattern.compile("(?<![0-9A-Fa-f])[0-9A-Fa-f]{64}(?![0-9A-Fa-f])");

    /**
     * The SHA-256 of {@code asset} in a list of sums: a {@code <sum> [*]<name>} line, or, in a file
     * that holds a single sum (Deno's), that one.
     */
    static String findSum(String sums, String asset) {
        List<String> all = new ArrayList<>();
        for (String line : sums.split("\\R")) {
            Matcher m = HEX64.matcher(line);
            if (!m.find()) {
                continue;
            }
            all.add(m.group());
            String rest = line.substring(m.end()).trim();
            if (rest.startsWith("*")) {
                rest = rest.substring(1);
            }
            if (rest.equals(asset)) {
                return m.group().toLowerCase(Locale.ROOT);
            }
        }
        return all.size() == 1 ? all.get(0).toLowerCase(Locale.ROOT) : null;
    }

    static String sha256(Path file) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /** Takes the named files out of the zip, by their name alone (never a path of the zip): nothing lands elsewhere. */
    static void unzip(Path zip, Path to, List<String> names) throws IOException {
        Set<String> wanted = new HashSet<>(names);
        Set<String> found = new HashSet<>();
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                if (e.isDirectory()) {
                    continue;
                }
                String name = e.getName().replace('\\', '/');
                name = name.substring(name.lastIndexOf('/') + 1);
                if (wanted.contains(name) && found.add(name)) {
                    Files.copy(in, to.resolve(name), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        if (!found.containsAll(wanted)) {
            Set<String> missing = new HashSet<>(wanted);
            missing.removeAll(found);
            throw new IOException("fichiers absents de l'archive : " + String.join(", ", missing));
        }
    }

    private void makeExecutable(Path file) {
        if (!windows) {
            file.toFile().setExecutable(true, false);
        }
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void touch(Path file) {
        try {
            Files.write(file, new byte[0]);
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));
        } catch (IOException e) {
            LOGGER.debug("Could not write " + file + ": " + e.getMessage());
        }
    }

    static void deleteTree(Path p) {
        if (!Files.exists(p)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(p)) {
            walk.sorted(Comparator.reverseOrder()).forEach(f -> {
                try {
                    Files.deleteIfExists(f);
                } catch (IOException e) {
                    LOGGER.debug("Could not delete " + f + ": " + e.getMessage());
                }
            });
        } catch (IOException | java.io.UncheckedIOException e) {
            LOGGER.debug("Could not delete " + p + ": " + e.getMessage());
        }
    }

    // -- updates

    /**
     * Whether STUdio's copy of yt-dlp was last checked more than {@link #UPDATE_EVERY} ago (YouTube
     * changes often, and an old yt-dlp soon fails). Marks it checked: asked once per period.
     */
    public boolean updateDue(String ytDlpProgram) {
        Path mine = installed(Tool.YT_DLP);
        if (mine == null || ytDlpProgram == null || !mine.toString().equals(ytDlpProgram)) {
            return false;
        }
        Path marker = dir.resolve(UPDATE_MARKER);
        try {
            if (Files.exists(marker)
                    && System.currentTimeMillis() - Files.getLastModifiedTime(marker).toMillis() < UPDATE_EVERY.toMillis()) {
                return false;
            }
        } catch (IOException e) {
            // checked again below
        }
        touch(marker);
        return true;
    }

    /** The tools of this system that can be installed and are not there: {@code ["ytDlp", ...]}. */
    public Set<Tool> installable(Set<Tool> missing) {
        Set<Tool> s = EnumSet.noneOf(Tool.class);
        for (Tool t : missing) {
            if (canInstall(t)) {
                s.add(t);
            }
        }
        return s;
    }

    // -- HTTP

    static final class HttpDownloader implements Downloader {
        private final HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .proxy(ProxySelector.getDefault())
                .connectTimeout(Duration.ofSeconds(20))
                .build();

        private HttpRequest request(URI uri) {
            return HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(1)).header("User-Agent", "STUdio").GET().build();
        }

        @Override
        public String text(URI uri) throws IOException, InterruptedException {
            HttpResponse<String> r = http.send(request(uri), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (r.statusCode() != 200) {
                throw new IOException("HTTP " + r.statusCode() + " pour " + uri);
            }
            return r.body();
        }

        @Override
        public void download(URI uri, OutputStream out, Progress progress, BooleanSupplier cancelled) throws IOException, InterruptedException {
            HttpResponse<InputStream> r = http.send(request(uri), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = r.body()) {
                if (r.statusCode() != 200) {
                    throw new IOException("HTTP " + r.statusCode() + " pour " + uri);
                }
                long total = r.headers().firstValueAsLong("content-length").orElse(-1);
                byte[] buf = new byte[1 << 16];
                long done = 0;
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancelled.getAsBoolean()) {
                        throw new CancelledException();
                    }
                    out.write(buf, 0, n);
                    done += n;
                    progress.bytes(done, total);
                }
                if (total >= 0 && done != total) {
                    throw new IOException("téléchargement incomplet (" + done + " octets sur " + total + ")");
                }
            }
        }
    }
}
