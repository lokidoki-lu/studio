/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package studio.webui.service;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import studio.webui.service.YoutubeToolsInstaller.Tool;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The installer with a stand-in for GitHub: no network. */
class YoutubeToolsInstallerTest {

    @TempDir
    Path tmp;

    /** What the stand-in serves, by URL. */
    private final Map<String, byte[]> files = new HashMap<>();
    private final List<String> fetched = new ArrayList<>();

    private final YoutubeToolsInstaller.Downloader fake = new YoutubeToolsInstaller.Downloader() {
        @Override
        public String text(URI uri) throws IOException {
            return new String(get(uri), StandardCharsets.UTF_8);
        }

        @Override
        public void download(URI uri, OutputStream out, YoutubeToolsInstaller.Progress progress, BooleanSupplier cancelled) throws IOException {
            byte[] b = get(uri);
            out.write(b);
            progress.bytes(b.length, b.length);
        }

        private byte[] get(URI uri) throws IOException {
            fetched.add(uri.toString());
            byte[] b = files.get(uri.toString());
            if (b == null) {
                throw new IOException("HTTP 404 pour " + uri);
            }
            return b;
        }
    };

    private YoutubeToolsInstaller windows() {
        return new YoutubeToolsInstaller(tmp.resolve("tools"), "Windows 10", "amd64", fake);
    }

    private static final String YTDLP = "https://github.com/yt-dlp/yt-dlp/releases/latest/download/";
    private static final String FFMPEG = "https://github.com/yt-dlp/FFmpeg-Builds/releases/download/latest/";
    private static final String DENO = "https://github.com/denoland/deno/releases/latest/download/";

    private static byte[] zip(Map<String, String> entries) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(b)) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        return b.toByteArray();
    }

    private String sum(byte[] b) throws IOException {
        Path f = Files.write(tmp.resolve("sum-" + System.nanoTime()), b);
        return YoutubeToolsInstaller.sha256(f);
    }

    private void serveWindowsTools() throws IOException {
        byte[] yt = "yt-dlp program".getBytes(StandardCharsets.UTF_8);
        files.put(YTDLP + "yt-dlp.exe", yt);
        files.put(YTDLP + "SHA2-256SUMS", ("0000000000000000000000000000000000000000000000000000000000000000  yt-dlp\n"
                + sum(yt) + "  yt-dlp.exe\n").getBytes(StandardCharsets.UTF_8));
        Map<String, String> ff = new java.util.LinkedHashMap<>();
        ff.put("ffmpeg-master-latest-win64-gpl/bin/ffmpeg.exe", "ffmpeg program");
        ff.put("ffmpeg-master-latest-win64-gpl/bin/ffprobe.exe", "ffprobe program");
        ff.put("ffmpeg-master-latest-win64-gpl/bin/ffplay.exe", "not wanted");
        ff.put("ffmpeg-master-latest-win64-gpl/doc/readme.txt", "doc");
        byte[] ffzip = zip(ff);
        files.put(FFMPEG + "ffmpeg-master-latest-win64-gpl.zip", ffzip);
        files.put(FFMPEG + "checksums.sha256", (sum(ffzip) + "  ffmpeg-master-latest-win64-gpl.zip\n").getBytes(StandardCharsets.UTF_8));
        byte[] denozip = zip(Map.of("deno.exe", "deno program"));
        files.put(DENO + "deno-x86_64-pc-windows-msvc.zip", denozip);
        // Deno's sums are PowerShell's Get-FileHash output, upper case
        files.put(DENO + "deno-x86_64-pc-windows-msvc.zip.sha256sum", ("\r\nAlgorithm : SHA256\r\nHash      : "
                + sum(denozip).toUpperCase() + "\r\nPath      : C:\\a\\deno\\deno-x86_64-pc-windows-msvc.zip\r\n").getBytes(StandardCharsets.UTF_8));
    }

    private static void waitFor(YoutubeToolsInstaller installer) throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (installer.isRunning()) {
            assertTrue(System.nanoTime() < end, "installation still running");
            Thread.sleep(20);
        }
    }

    @Test
    void installsTheThreeProgramsOnWindows() throws Exception {
        serveWindowsTools();
        YoutubeToolsInstaller installer = windows();
        assertNull(installer.installed(Tool.YT_DLP));
        assertTrue(installer.start(Set.of(Tool.YT_DLP, Tool.FFMPEG, Tool.DENO)));
        waitFor(installer);
        JsonObject status = installer.status();
        assertNull(status.getString("error"), status.encode());
        assertEquals(3, status.getJsonArray("installed").size());

        Path tools = tmp.resolve("tools");
        assertEquals(tools.resolve("yt-dlp.exe"), installer.installed(Tool.YT_DLP));
        assertEquals("yt-dlp program", Files.readString(tools.resolve("yt-dlp.exe")));
        assertEquals("ffmpeg program", Files.readString(tools.resolve("ffmpeg/ffmpeg.exe")));
        assertEquals("ffprobe program", Files.readString(tools.resolve("ffmpeg/ffprobe.exe")));
        assertFalse(Files.exists(tools.resolve("ffmpeg/ffplay.exe")), "only what is needed is taken out of the zip");
        assertEquals("deno program", Files.readString(tools.resolve("deno/deno.exe")));
        assertFalse(Files.exists(tools.resolve(".download")), "the downloads are removed");
        assertTrue(Files.exists(tools.resolve(YoutubeToolsInstaller.UPDATE_MARKER)));
    }

    @Test
    void refusesAFileThatDoesNotMatchItsSum() throws Exception {
        serveWindowsTools();
        files.put(YTDLP + "yt-dlp.exe", "tampered".getBytes(StandardCharsets.UTF_8));
        YoutubeToolsInstaller installer = windows();
        assertTrue(installer.start(Set.of(Tool.YT_DLP)));
        waitFor(installer);
        String error = installer.status().getString("error");
        assertNotNull(error);
        assertTrue(error.contains("somme de contr\u00f4le"), error);
        assertNull(installer.installed(Tool.YT_DLP), "nothing is put in place");
        // The sums are read again once: a "latest" build may have been replaced meanwhile
        assertEquals(2, fetched.stream().filter(u -> u.endsWith("SHA2-256SUMS")).count());
    }

    @Test
    void replacesAnEarlierCopy() throws Exception {
        serveWindowsTools();
        Path old = Files.createDirectories(tmp.resolve("tools/ffmpeg"));
        Files.writeString(old.resolve("ffmpeg.exe"), "old");
        Files.writeString(old.resolve("leftover.dll"), "old");
        YoutubeToolsInstaller installer = windows();
        assertTrue(installer.start(Set.of(Tool.FFMPEG)));
        waitFor(installer);
        assertNull(installer.status().getString("error"));
        assertEquals("ffmpeg program", Files.readString(old.resolve("ffmpeg.exe")));
        assertFalse(Files.exists(old.resolve("leftover.dll")));
    }

    @Test
    void reportsAMissingDownload() throws Exception {
        YoutubeToolsInstaller installer = windows();
        assertTrue(installer.start(Set.of(Tool.YT_DLP)));
        waitFor(installer);
        String error = installer.status().getString("error");
        assertTrue(error.startsWith("yt-dlp : HTTP 404"), error);
    }

    @Test
    void offersWhatEachSystemHas() {
        assertEquals(Set.of(Tool.YT_DLP, Tool.FFMPEG, Tool.DENO), YoutubeToolsInstaller.sources("Windows 11", "amd64").keySet());
        // No ffmpeg build to download outside Windows: the system's package manager has one
        assertEquals(Set.of(Tool.YT_DLP, Tool.DENO), YoutubeToolsInstaller.sources("Linux", "amd64").keySet());
        assertEquals(Set.of(Tool.YT_DLP, Tool.DENO), YoutubeToolsInstaller.sources("Mac OS X", "aarch64").keySet());
        assertEquals(Set.of(Tool.YT_DLP), YoutubeToolsInstaller.sources("Windows 11", "aarch64").keySet());
        assertTrue(YoutubeToolsInstaller.sources("FreeBSD", "amd64").isEmpty());

        YoutubeToolsInstaller linux = new YoutubeToolsInstaller(tmp, "Linux", "amd64", fake);
        assertFalse(linux.start(Set.of(Tool.FFMPEG)), "nothing to install");
    }

    @Test
    void findsSums() {
        String sums = "aaaa  short\n"
                + "1111111111111111111111111111111111111111111111111111111111111111  yt-dlp\n"
                + "2222222222222222222222222222222222222222222222222222222222222222 *yt-dlp.exe\n";
        assertEquals("2222222222222222222222222222222222222222222222222222222222222222", YoutubeToolsInstaller.findSum(sums, "yt-dlp.exe"));
        assertEquals("1111111111111111111111111111111111111111111111111111111111111111", YoutubeToolsInstaller.findSum(sums, "yt-dlp"));
        assertNull(YoutubeToolsInstaller.findSum(sums, "yt-dlp_macos"));
    }

    @Test
    void zipEntriesNeverLandOutsideTheFolder() throws Exception {
        Path zip = Files.write(tmp.resolve("evil.zip"), zip(Map.of("../../ffmpeg.exe", "x", "bin/ffprobe.exe", "y")));
        Path to = Files.createDirectories(tmp.resolve("out/inner"));
        YoutubeToolsInstaller.unzip(zip, to, List.of("ffmpeg.exe", "ffprobe.exe"));
        assertEquals("x", Files.readString(to.resolve("ffmpeg.exe")));
        assertFalse(Files.exists(tmp.resolve("ffmpeg.exe")));
        IOException e = assertThrows(IOException.class, () -> YoutubeToolsInstaller.unzip(zip, to, List.of("deno.exe")));
        assertTrue(e.getMessage().contains("deno.exe"));
    }

    @Test
    void asksForAnUpdateOncePerWeek() throws Exception {
        serveWindowsTools();
        YoutubeToolsInstaller installer = windows();
        assertFalse(installer.updateDue("C:\\yt-dlp.exe"), "not STUdio's copy");
        assertTrue(installer.start(Set.of(Tool.YT_DLP)));
        waitFor(installer);
        String mine = installer.installed(Tool.YT_DLP).toString();
        assertFalse(installer.updateDue(mine), "just downloaded");
        Path marker = tmp.resolve("tools").resolve(YoutubeToolsInstaller.UPDATE_MARKER);
        Files.setLastModifiedTime(marker, FileTime.fromMillis(System.currentTimeMillis() - Duration.ofDays(8).toMillis()));
        assertTrue(installer.updateDue(mine));
        assertFalse(installer.updateDue(mine), "asked once");
    }
}
