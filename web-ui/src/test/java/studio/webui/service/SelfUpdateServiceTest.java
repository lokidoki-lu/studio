/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package studio.webui.service;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The one-click update with a stand-in for GitHub and for the restart: no network, no exit. */
class SelfUpdateServiceTest {

    private static final String URL = SelfUpdateService.DOWNLOAD_PREFIX + "0.4.7/studio-web-ui-0.4.7-dist.zip";

    @TempDir
    Path tmp;

    /** A release zip like the CI's: a top folder with the launchers, the jar, lib/ and agent/. */
    private static byte[] releaseZip(String version) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        String top = "studio-web-ui-" + version + "/";
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            put(zip, top + "studio-linux.sh", "#!/bin/sh\necho started " + version + " \"$JAVA_OPTS\" > \"$(dirname \"$0\")/started.txt\"\n");
            put(zip, top + "studio-macos.sh", "#!/bin/sh\n");
            put(zip, top + "studio-windows.bat", "@echo off\n");
            put(zip, top + "studio-web-ui-" + version + ".jar", "jar " + version);
            put(zip, top + "lib/dep-2.0.jar", "dep 2");
            put(zip, top + "agent/studio-agent-" + version + "-jar-with-dependencies.jar", "agent");
        }
        return bytes.toByteArray();
    }

    private static void put(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }

    /** The installation of the running version (0.4.6). */
    private Path install() throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("studio-web-ui-0.4.6"));
        Files.writeString(dir.resolve("studio-linux.sh"), "#!/bin/sh\necho old > \"$(dirname \"$0\")/started.txt\"\n");
        Files.writeString(dir.resolve("studio-windows.bat"), "@echo off\n");
        Files.writeString(dir.resolve("studio-web-ui-0.4.6.jar"), "jar 0.4.6");
        Files.createDirectories(dir.resolve("lib"));
        Files.writeString(dir.resolve("lib/dep-1.0.jar"), "dep 1");
        Files.createDirectories(dir.resolve("agent"));
        Files.writeString(dir.resolve("agent/studio-agent-0.4.6-jar-with-dependencies.jar"), "agent");
        return dir;
    }

    private static JsonObject release(String tag, String url, String digest) {
        JsonObject asset = new JsonObject().put("name", url.substring(url.lastIndexOf('/') + 1))
                .put("browser_download_url", url).put("size", 123);
        if (digest != null) {
            asset.put("digest", digest);
        }
        return new JsonObject().put("tag_name", tag).put("assets", new JsonArray().add(asset));
    }

    private static final class FakeDownloader implements YoutubeToolsInstaller.Downloader {
        final Map<URI, byte[]> files;

        FakeDownloader(Map<URI, byte[]> files) {
            this.files = files;
        }

        @Override
        public String text(URI uri) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void download(URI uri, OutputStream out, YoutubeToolsInstaller.Progress progress, BooleanSupplier cancelled) throws IOException {
            byte[] b = files.get(uri);
            if (b == null) {
                throw new IOException("HTTP 404 pour " + uri);
            }
            out.write(b);
            progress.bytes(b.length, b.length);
        }
    }

    private static final class FakeRestarter implements SelfUpdateService.Restarter {
        final List<Path> scripts = new ArrayList<>();
        boolean exited;

        @Override
        public void launch(Path script, Path log, boolean windows) {
            scripts.add(script);
        }

        @Override
        public void exit() {
            exited = true;
        }
    }

    private static void waitWhileBusy(SelfUpdateService s) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            SelfUpdateService.State st = s.state();
            if (st == SelfUpdateService.State.FAILED || st == SelfUpdateService.State.RESTARTING) {
                // RESTARTING: the restart itself follows after a short delay
                Thread.sleep(SelfUpdateService.RESTART_DELAY_MS + 500);
                return;
            }
            Thread.sleep(50);
        }
    }

    @Test
    void picksTheDistZipOfThisForkOnly() {
        JsonObject release = new JsonObject().put("assets", new JsonArray()
                .add(new JsonObject().put("name", "studio-web-ui-0.4.7-dist.zip")
                        .put("browser_download_url", "https://example.com/studio-web-ui-0.4.7-dist.zip"))
                .add(new JsonObject().put("name", "notes.txt").put("browser_download_url", SelfUpdateService.DOWNLOAD_PREFIX + "0.4.7/notes.txt"))
                .add(new JsonObject().put("name", "studio-web-ui-0.4.7-dist.zip").put("browser_download_url", URL)));
        assertEquals(URL, SelfUpdateService.distAsset(release).getString("browser_download_url"));
        assertNull(SelfUpdateService.distAsset(new JsonObject()));
    }

    @Test
    void readsGithubDigest() {
        String hex = "ab".repeat(32);
        assertEquals(hex, SelfUpdateService.expectedSha256(new JsonObject().put("digest", "sha256:" + hex.toUpperCase())));
        assertNull(SelfUpdateService.expectedSha256(new JsonObject()));
        assertNull(SelfUpdateService.expectedSha256(new JsonObject().put("digest", "md5:abc")));
    }

    @Test
    void refusesWithoutAnInstallationFolder() {
        SelfUpdateService s = new SelfUpdateService(null, tmp, "Windows 11", new FakeDownloader(Map.of()), new FakeRestarter(), 1);
        assertFalse(s.status().getBoolean("supported"));
        assertThrows(IllegalStateException.class, () -> s.start(release("0.4.7", URL, null), "0.4.6"));
    }

    @Test
    void refusesTheSameVersionAndAReleaseWithoutZip() throws IOException {
        SelfUpdateService s = new SelfUpdateService(install(), tmp.resolve("work"), "Windows 11", new FakeDownloader(Map.of()), new FakeRestarter(), 1);
        assertTrue(s.status().getBoolean("supported"));
        assertThrows(IllegalStateException.class, () -> s.start(release("0.4.6", URL, null), "0.4.6"));
        assertThrows(IllegalStateException.class, () -> s.start(new JsonObject().put("tag_name", "0.4.7").put("assets", new JsonArray()), "0.4.6"));
        assertEquals("IDLE", s.status().getString("state"));
    }

    @Test
    void unzipRefusesPathsOutsideTheFolder() throws IOException {
        Path zip = tmp.resolve("evil.zip");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zip))) {
            put(z, "../evil.txt", "x");
        }
        assertThrows(IOException.class, () -> SelfUpdateService.unzipAll(zip, tmp.resolve("out")));
        assertFalse(Files.exists(tmp.resolve("evil.txt")));
    }

    @Test
    void aDamagedDownloadChangesNothing() throws Exception {
        Path dir = install();
        FakeRestarter restarter = new FakeRestarter();
        SelfUpdateService s = new SelfUpdateService(dir, tmp.resolve("work"), "Windows 11",
                new FakeDownloader(Map.of(URI.create(URL), releaseZip("0.4.7"))), restarter, 1);
        s.start(release("0.4.7", URL, "sha256:" + "00".repeat(32)), "0.4.6");
        waitWhileBusy(s);
        assertEquals(SelfUpdateService.State.FAILED, s.state());
        assertTrue(s.error().contains("abîmé"), s.error());
        assertTrue(restarter.scripts.isEmpty());
        assertFalse(restarter.exited);
        assertEquals("jar 0.4.6", Files.readString(dir.resolve("studio-web-ui-0.4.6.jar")));
    }

    @Test
    void windowsUpdateWritesTheScriptThenStops() throws Exception {
        Path dir = install();
        Path work = tmp.resolve("work");
        byte[] zip = releaseZip("0.4.7");
        FakeRestarter restarter = new FakeRestarter();
        SelfUpdateService s = new SelfUpdateService(dir, work, "Windows 11",
                new FakeDownloader(Map.of(URI.create(URL), zip)), restarter, 4242);
        Path zipFile = tmp.resolve("check.zip");
        Files.write(zipFile, zip);
        s.start(release("0.4.7", URL, "sha256:" + YoutubeToolsInstaller.sha256(zipFile)), "0.4.6");
        waitWhileBusy(s);
        assertEquals(SelfUpdateService.State.RESTARTING, s.state(), String.valueOf(s.error()));
        assertTrue(restarter.exited);
        assertEquals(1, restarter.scripts.size());
        String script = Files.readString(restarter.scripts.get(0));
        assertTrue(script.contains("\r\n"), "CRLF line ends for cmd.exe");
        assertTrue(script.contains("set \"STUDIO_PID=4242\""));
        assertTrue(script.contains("set \"DST=" + dir.toAbsolutePath() + "\""));
        assertTrue(script.contains("set \"SRC=" + work.resolve("staging").resolve("studio-web-ui-0.4.7").toAbsolutePath() + "\""));
        assertTrue(script.contains("-Dstudio.open=false"));
        assertTrue(Files.isRegularFile(work.resolve("staging/studio-web-ui-0.4.7/studio-web-ui-0.4.7.jar")));
        // Nothing of the installation is touched by STUdio itself: the script does it once it has stopped
        assertEquals("jar 0.4.6", Files.readString(dir.resolve("studio-web-ui-0.4.6.jar")));
    }

    @Test
    void percentInAPathIsEscapedForCmd() {
        String script = SelfUpdateService.windowsScript(Path.of("/a/100%new"), Path.of("/a"), Path.of("/b"), Path.of("/c"), 1, "0.4.7");
        assertTrue(script.contains("100%%new"));
    }

    /** The shell script really run, against the fake installation: the new version replaces the old one. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void unixScriptReplacesTheVersionAndRestarts() throws Exception {
        Path dir = install();
        Path work = tmp.resolve("work it's");
        byte[] zip = releaseZip("0.4.7");
        FakeRestarter restarter = new FakeRestarter();
        // A pid that is not running: the script does not wait
        Process dead = new ProcessBuilder("true").start();
        dead.waitFor();
        SelfUpdateService s = new SelfUpdateService(dir, work, "Linux",
                new FakeDownloader(Map.of(URI.create(URL), zip)), restarter, dead.pid());
        s.start(release("0.4.7", URL, null), "0.4.6");
        waitWhileBusy(s);
        assertEquals(SelfUpdateService.State.RESTARTING, s.state(), String.valueOf(s.error()));
        assertNotNull(restarter.scripts.get(0));

        Process p = new ProcessBuilder("sh", restarter.scripts.get(0).toString()).redirectErrorStream(true).start();
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.exitValue(), out);

        assertFalse(Files.exists(dir.resolve("studio-web-ui-0.4.6.jar")), "old jar removed");
        assertFalse(Files.exists(dir.resolve("lib/dep-1.0.jar")), "old libraries removed");
        assertEquals("jar 0.4.7", Files.readString(dir.resolve("studio-web-ui-0.4.7.jar")));
        assertEquals("dep 2", Files.readString(dir.resolve("lib/dep-2.0.jar")));
        assertTrue(Files.readString(dir.resolve("started.txt")).contains("started 0.4.7"), "new version started");
        assertTrue(Files.readString(dir.resolve("started.txt")).contains("-Dstudio.open=false"), "no new browser tab");
        assertTrue(Files.isRegularFile(work.resolve("version-precedente/studio-web-ui-0.4.6.jar")), "previous version kept");
        assertFalse(Files.exists(work.resolve("staging")), "unpacked copy cleaned up");
    }
}
