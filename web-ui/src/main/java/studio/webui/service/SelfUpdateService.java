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
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Updates STUdio in one click: downloads the zip of the latest GitHub release, checks it, unpacks
 * it next to the settings ({@code ~/.studio/update}), then hands over to a small script and stops.
 * The script waits for this JVM to end (Windows keeps the jars of a running JVM locked), copies the
 * new version over the installation folder (after a backup, put back if the copy fails), and
 * starts STUdio again in the same folder, without opening a new browser tab: the page that asked
 * for the update reloads itself once the new version answers.
 *
 * <p>Only for a STUdio started from the release zip (a launcher next to the jar). Nothing is
 * touched before the download is complete and checked: a failure until then leaves the running
 * version as it is.
 */
public class SelfUpdateService {

    private static final Logger LOGGER = LoggerFactory.getLogger(SelfUpdateService.class);

    /** Where the release zips may come from: the releases of this fork, on GitHub. */
    static final String DOWNLOAD_PREFIX = "https://github.com/" + EvergreenService.GITHUB_REPOSITORY + "/releases/download/";

    static final String[] LAUNCHERS = {"studio-windows.bat", "studio-linux.sh", "studio-macos.sh"};

    /** Leaves the frontend time to see "restarting" before the server goes away. */
    static final long RESTART_DELAY_MS = 1500;

    public enum State { IDLE, DOWNLOADING, EXTRACTING, RESTARTING, FAILED }

    /** Starts the apply script and stops STUdio; replaced in tests. */
    public interface Restarter {
        void launch(Path script, Path log, boolean windows) throws IOException;

        void exit();
    }

    private final Path installDir;
    private final Path workDir;
    private final boolean windows;
    private final boolean mac;
    private final YoutubeToolsInstaller.Downloader downloader;
    private final Restarter restarter;
    private final long pid;

    private State state = State.IDLE;
    private String version;
    private long done;
    private long total = -1;
    private String error;

    public SelfUpdateService() {
        this(detectInstallDir(), Paths.get(System.getProperty("user.home"), ".studio", "update"),
                System.getProperty("os.name", ""), new YoutubeToolsInstaller.HttpDownloader(), new ProcessRestarter(),
                ProcessHandle.current().pid());
    }

    SelfUpdateService(Path installDir, Path workDir, String osName, YoutubeToolsInstaller.Downloader downloader,
                      Restarter restarter, long pid) {
        this.installDir = installDir;
        this.workDir = workDir;
        String os = osName.toLowerCase(Locale.ROOT);
        this.windows = os.contains("win");
        this.mac = os.contains("mac");
        this.downloader = downloader;
        this.restarter = restarter;
        this.pid = pid;
    }

    /**
     * The folder of the release zip STUdio runs from: the one of its jar, when a launcher sits next
     * to it. {@code null} otherwise (started from an IDE or from the sources): no update in place.
     */
    static Path detectInstallDir() {
        try {
            Path jar = Paths.get(SelfUpdateService.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return isInstallDir(jar.getParent()) ? jar.getParent() : null;
        } catch (URISyntaxException | RuntimeException e) {
            LOGGER.debug("Could not locate the installation folder: " + e.getMessage());
            return null;
        }
    }

    static boolean isInstallDir(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return false;
        }
        for (String launcher : LAUNCHERS) {
            if (Files.isRegularFile(dir.resolve(launcher))) {
                return true;
            }
        }
        return false;
    }

    /** Why STUdio cannot update itself here, or {@code null} when it can. */
    public String unsupportedReason() {
        if (installDir == null) {
            return "STUdio n'a pas été lancé depuis le dossier d'une version téléchargée : mettez-le à jour à la main.";
        }
        if (!Files.isWritable(installDir)) {
            return "Le dossier de STUdio (" + installDir + ") n'est pas modifiable : téléchargez la nouvelle version à la main.";
        }
        return null;
    }

    /** {@code {supported, reason, state, version, done, total, error, installDir}} */
    public synchronized JsonObject status() {
        String reason = unsupportedReason();
        return new JsonObject()
                .put("supported", reason == null)
                .put("reason", reason)
                .put("state", state.name())
                .put("version", version)
                .put("done", done)
                .put("total", total)
                .put("error", error)
                .put("installDir", installDir == null ? null : installDir.toString());
    }

    /**
     * Starts the update to {@code release} (a GitHub "latest release" object), in the background.
     *
     * @throws IllegalStateException with a message for people when it cannot start
     */
    public synchronized void start(JsonObject release, String currentVersion) {
        String reason = unsupportedReason();
        if (reason != null) {
            throw new IllegalStateException(reason);
        }
        if (state == State.DOWNLOADING || state == State.EXTRACTING || state == State.RESTARTING) {
            throw new IllegalStateException("Une mise à jour est déjà en cours.");
        }
        String tag = release == null ? null : release.getString("tag_name");
        if (tag == null || tag.isBlank()) {
            throw new IllegalStateException("GitHub n'a pas indiqué de nouvelle version.");
        }
        String target = tag.startsWith("v") ? tag.substring(1) : tag;
        if (target.equals(currentVersion)) {
            throw new IllegalStateException("STUdio est déjà à la version " + target + ".");
        }
        JsonObject asset = distAsset(release);
        if (asset == null) {
            throw new IllegalStateException("La version " + target + " n'a pas encore de fichier à télécharger : réessayez dans quelques minutes.");
        }
        URI url = URI.create(asset.getString("browser_download_url"));
        String sha256 = expectedSha256(asset);
        state = State.DOWNLOADING;
        version = target;
        done = 0;
        total = asset.getLong("size", -1L);
        error = null;
        Thread thread = new Thread(() -> run(url, sha256, target), "studio-self-update");
        thread.setDaemon(true);
        thread.start();
    }

    /** The {@code studio-web-ui-*-dist.zip} of the release, downloaded from this fork only. */
    static JsonObject distAsset(JsonObject release) {
        JsonArray assets = release.getJsonArray("assets");
        if (assets == null) {
            return null;
        }
        for (int i = 0; i < assets.size(); i++) {
            Object o = assets.getValue(i);
            if (!(o instanceof JsonObject)) {
                continue;
            }
            JsonObject a = (JsonObject) o;
            String name = a.getString("name", "");
            String url = a.getString("browser_download_url", "");
            if (name.startsWith("studio-web-ui-") && name.endsWith("-dist.zip") && url.startsWith(DOWNLOAD_PREFIX)) {
                return a;
            }
        }
        return null;
    }

    /** GitHub gives a {@code "digest": "sha256:<hex>"} for the assets of recent releases. */
    static String expectedSha256(JsonObject asset) {
        String digest = asset.getString("digest");
        if (digest != null && digest.toLowerCase(Locale.ROOT).startsWith("sha256:")) {
            String hex = digest.substring("sha256:".length()).toLowerCase(Locale.ROOT);
            if (hex.matches("[0-9a-f]{64}")) {
                return hex;
            }
        }
        return null;
    }

    void run(URI url, String sha256, String target) {
        try {
            Files.createDirectories(workDir);
            Path zip = workDir.resolve("studio-update.zip");
            Path staging = staging();
            YoutubeToolsInstaller.deleteTree(staging);
            try (OutputStream out = Files.newOutputStream(zip)) {
                downloader.download(url, out, (d, t) -> {
                    synchronized (this) {
                        done = d;
                        if (t >= 0) {
                            total = t;
                        }
                    }
                }, () -> false);
            }
            synchronized (this) {
                state = State.EXTRACTING;
            }
            if (sha256 != null) {
                String actual = YoutubeToolsInstaller.sha256(zip);
                if (!sha256.equals(actual)) {
                    throw new IOException("le fichier téléchargé est abîmé (empreinte différente de celle publiée sur GitHub)");
                }
            }
            unzipAll(zip, staging);
            Files.deleteIfExists(zip);
            Path root = releaseRoot(staging);
            Path script = writeScript(root, target);
            synchronized (this) {
                state = State.RESTARTING;
            }
            LOGGER.info("STUdio " + target + " unpacked in " + root + ", restarting to install it in " + installDir);
            Thread.sleep(RESTART_DELAY_MS);
            restarter.launch(script, workDir.resolve("update.log"), windows);
            restarter.exit();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("mise à jour interrompue", null);
        } catch (IOException | RuntimeException e) {
            fail(describe(e), e);
        }
    }

    private void fail(String message, Exception e) {
        LOGGER.warn("Could not update STUdio: " + message, e);
        synchronized (this) {
            state = State.FAILED;
            error = message;
        }
    }

    private static String describe(Exception e) {
        String m = e.getMessage();
        if (e instanceof java.net.UnknownHostException || e instanceof java.net.ConnectException
                || e instanceof java.net.http.HttpConnectTimeoutException) {
            return "GitHub injoignable, vérifiez la connexion à Internet";
        }
        return m == null || m.isBlank() ? e.getClass().getSimpleName() : m;
    }

    /** Unpacks the whole zip under {@code to}; an entry that would land outside of it fails. */
    static void unzipAll(Path zip, Path to) throws IOException {
        Files.createDirectories(to);
        Path base = to.toAbsolutePath().normalize();
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(zip))) {
            ZipEntry e;
            int count = 0;
            while ((e = in.getNextEntry()) != null) {
                Path target = base.resolve(e.getName().replace('\\', '/')).normalize();
                if (!target.startsWith(base) || target.equals(base)) {
                    throw new IOException("archive refusée : chemin inattendu " + e.getName());
                }
                if (e.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                    count++;
                }
            }
            if (count == 0) {
                throw new IOException("archive vide");
            }
        }
    }

    /** The folder of the unpacked release holding the launchers and the jar: the zip's top folder. */
    static Path releaseRoot(Path staging) throws IOException {
        if (isInstallDir(staging)) {
            return checkRelease(staging);
        }
        List<Path> dirs = new ArrayList<>();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(staging)) {
            for (Path c : children) {
                if (Files.isDirectory(c)) {
                    dirs.add(c);
                }
            }
        }
        if (dirs.size() == 1 && isInstallDir(dirs.get(0))) {
            return checkRelease(dirs.get(0));
        }
        throw new IOException("archive inattendue : lanceurs de STUdio introuvables");
    }

    private static Path checkRelease(Path root) throws IOException {
        boolean jar = false;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(root, "studio-web-ui-*.jar")) {
            for (Path f : files) {
                jar = true;
            }
        }
        if (!jar || !Files.isDirectory(root.resolve("lib"))) {
            throw new IOException("archive inattendue : programme de STUdio introuvable");
        }
        return root;
    }

    private Path staging() {
        return workDir.resolve("staging");
    }

    Path writeScript(Path newRelease, String target) throws IOException {
        Path backup = workDir.resolve("version-precedente");
        Path script;
        String text;
        if (windows) {
            script = workDir.resolve("appliquer-mise-a-jour.cmd");
            text = windowsScript(newRelease, staging(), installDir, backup, pid, target);
        } else {
            script = workDir.resolve("appliquer-mise-a-jour.sh");
            text = unixScript(newRelease, staging(), installDir, backup, pid, target, mac ? "studio-macos.sh" : "studio-linux.sh");
        }
        // CRLF for cmd.exe, which can misread LF-only batch files (labels, goto)
        Files.write(script, (windows ? text.replace("\n", "\r\n") : text).getBytes(StandardCharsets.UTF_8));
        if (!windows) {
            script.toFile().setExecutable(true, true);
        }
        return script;
    }

    /** A value for {@code set "NAME=value"}: a {@code %} would start a variable. */
    static String cmdValue(Path p) {
        return p.toAbsolutePath().toString().replace("%", "%%");
    }

    static String windowsScript(Path src, Path staging, Path dst, Path backup, long pid, String target) {
        return "@echo off\n"
                + "chcp 65001 >nul\n"
                + "setlocal\n"
                + "title STUdio - mise à jour\n"
                + "set \"SRC=" + cmdValue(src) + "\"\n"
                + "set \"STAGING=" + cmdValue(staging) + "\"\n"
                + "set \"DST=" + cmdValue(dst) + "\"\n"
                + "set \"BACKUP=" + cmdValue(backup) + "\"\n"
                + "set \"STUDIO_PID=" + pid + "\"\n"
                + "echo.\n"
                + "echo Mise à jour de STUdio vers la version " + target.replace("%", "%%") + "...\n"
                + "echo Ne fermez pas cette fenêtre : STUdio va redémarrer tout seul.\n"
                + "echo.\n"
                // The jars stay locked until the old STUdio has stopped: at most about a minute
                + "set /a WAITED=0\n"
                + ":wait\n"
                + "tasklist /FI \"PID eq %STUDIO_PID%\" /NH 2>nul | find \" %STUDIO_PID% \" >nul\n"
                + "if errorlevel 1 goto stopped\n"
                + "set /a WAITED+=1\n"
                + "if %WAITED% GEQ 60 goto still_running\n"
                + "ping -n 2 127.0.0.1 >nul\n"
                + "goto wait\n"
                + ":stopped\n"
                + "ping -n 3 127.0.0.1 >nul\n"
                // Backup of the current version, put back if anything goes wrong
                + "if exist \"%BACKUP%\" rmdir /s /q \"%BACKUP%\"\n"
                + "robocopy \"%DST%\" \"%BACKUP%\" /E /R:3 /W:1 /NFL /NDL /NJH /NJS /NP >nul\n"
                + "if errorlevel 8 goto backup_failed\n"
                // Old libraries and jar out (two versions of a library on the classpath clash)
                + "robocopy \"%SRC%\\lib\" \"%DST%\\lib\" /MIR /R:3 /W:1 /NFL /NDL /NJH /NJS /NP >nul\n"
                + "if errorlevel 8 goto copy_failed\n"
                + "robocopy \"%SRC%\\agent\" \"%DST%\\agent\" /MIR /R:3 /W:1 /NFL /NDL /NJH /NJS /NP >nul\n"
                + "if errorlevel 8 goto copy_failed\n"
                + "del /q \"%DST%\\studio-web-ui-*.jar\" >nul 2>nul\n"
                + "robocopy \"%SRC%\" \"%DST%\" /E /IS /IT /R:3 /W:1 /NFL /NDL /NJH /NJS /NP >nul\n"
                + "if errorlevel 8 goto copy_failed\n"
                + "rmdir /s /q \"%STAGING%\" >nul 2>nul\n"
                + "echo STUdio est à jour. Démarrage...\n"
                + "echo.\n"
                + "goto start\n"
                + ":copy_failed\n"
                + "echo La copie de la nouvelle version a échoué : retour à la version précédente.\n"
                + "robocopy \"%BACKUP%\" \"%DST%\" /MIR /R:3 /W:1 /NFL /NDL /NJH /NJS /NP >nul\n"
                + "pause\n"
                + "goto start\n"
                + ":backup_failed\n"
                + "echo Impossible de sauvegarder la version actuelle : rien n'a été modifié.\n"
                + "pause\n"
                + "goto start\n"
                + ":still_running\n"
                + "echo L'ancien STUdio ne s'est pas arrêté : rien n'a été modifié.\n"
                + "echo Fermez sa fenêtre puis relancez studio-windows.bat.\n"
                + "pause\n"
                + "exit /b 1\n"
                + ":start\n"
                // The page that asked for the update reloads itself: no new browser tab
                + "set \"JAVA_OPTS=%JAVA_OPTS% -Dstudio.open=false\"\n"
                + "cd /d \"%DST%\"\n"
                + "\"%DST%\\studio-windows.bat\"\n";
    }

    /** A single-quoted shell word. */
    static String shQuote(Path p) {
        return "'" + p.toAbsolutePath().toString().replace("'", "'\\''") + "'";
    }

    static String unixScript(Path src, Path staging, Path dst, Path backup, long pid, String target, String launcher) {
        return "#!/bin/sh\n"
                + "SRC=" + shQuote(src) + "\n"
                + "STAGING=" + shQuote(staging) + "\n"
                + "DST=" + shQuote(dst) + "\n"
                + "BACKUP=" + shQuote(backup) + "\n"
                + "echo \"Mise à jour de STUdio vers la version " + target.replace("\"", "").replace("$", "").replace("`", "") + "...\"\n"
                + "n=0\n"
                + "while kill -0 " + pid + " 2>/dev/null; do\n"
                + "    n=$((n + 1))\n"
                + "    if [ $n -ge 60 ]; then echo \"L'ancien STUdio ne s'est pas arrêté : rien n'a été modifié.\"; exit 1; fi\n"
                + "    sleep 1\n"
                + "done\n"
                + "rm -rf \"$BACKUP\"\n"
                + "if cp -R \"$DST\" \"$BACKUP\"; then\n"
                + "    rm -rf \"$DST/lib\" \"$DST/agent\" \"$DST\"/studio-web-ui-*.jar\n"
                + "    if cp -R \"$SRC\"/. \"$DST\"/; then\n"
                + "        rm -rf \"$STAGING\"\n"
                + "    else\n"
                + "        echo \"La copie de la nouvelle version a échoué : retour à la version précédente.\"\n"
                + "        rm -rf \"$DST/lib\" \"$DST/agent\" \"$DST\"/studio-web-ui-*.jar\n"
                + "        cp -R \"$BACKUP\"/. \"$DST\"/\n"
                + "    fi\n"
                + "else\n"
                + "    echo \"Impossible de sauvegarder la version actuelle : rien n'a été modifié.\"\n"
                + "fi\n"
                + "chmod +x \"$DST\"/*.sh 2>/dev/null\n"
                + "JAVA_OPTS=\"$JAVA_OPTS -Dstudio.open=false\"\n"
                + "export JAVA_OPTS\n"
                + "cd \"$DST\" && exec sh \"$DST/" + launcher + "\"\n";
    }

    /** The real restart: the script in a window (or the background) of its own, then this JVM stops. */
    static final class ProcessRestarter implements Restarter {
        @Override
        public void launch(Path script, Path log, boolean windows) throws IOException {
            ProcessBuilder pb;
            if (windows) {
                // "start" opens a new console that outlives this JVM and its own console
                pb = new ProcessBuilder("cmd.exe", "/c", "start", "", script.toAbsolutePath().toString());
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
            } else {
                pb = new ProcessBuilder("nohup", "sh", script.toAbsolutePath().toString());
                pb.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
            }
            pb.redirectInput(ProcessBuilder.Redirect.from(nullDevice(windows)));
            pb.start();
        }

        private static java.io.File nullDevice(boolean windows) {
            return new java.io.File(windows ? "NUL" : "/dev/null");
        }

        @Override
        public void exit() {
            LOGGER.info("Stopping STUdio for the update");
            System.exit(0);
        }
    }

    // For tests
    synchronized State state() {
        return state;
    }

    synchronized String error() {
        return error;
    }
}
