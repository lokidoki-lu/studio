/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package studio.webui.service;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import studio.core.v1.model.StoryPack;
import studio.core.v1.reader.archive.ArchiveStoryPackReader;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The whole creation with stand-ins for yt-dlp, ffmpeg, SponsorBlock and the voice: no network. */
class YoutubePackServiceTest {

    @TempDir
    Path tmp;

    private Path libraryDir;
    private final List<List<String>> commands = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, JsonObject> metadata = new HashMap<>();
    private final Set<String> failing = new HashSet<>();
    private final Set<String> blocking = new HashSet<>();
    private final Set<String> ageRestricted = new HashSet<>();
    private final Set<String> fragmentsOnly = new HashSet<>();
    private final Set<String> metadataTimesOut = new HashSet<>();
    /** Videos whose download fails this many more times, then works. */
    private final Map<String, Integer> flaky = new HashMap<>();
    private final List<String> spokenTexts = Collections.synchronizedList(new ArrayList<>());
    private boolean voiceRefusesText = false;
    private final Map<String, List<double[]>> segments = new HashMap<>();
    private boolean ytDlpInstalled = true;
    private boolean ffmpegInstalled = true;
    private boolean voiceWorks = true;
    private int[] voiceCalls = {0};
    private YoutubePackService.Sleeper sleeper = (ms, cancelled) -> { };

    @BeforeEach
    void setUp() throws IOException {
        libraryDir = Files.createDirectories(tmp.resolve("library"));
    }

    /** Plays yt-dlp and ffmpeg from their arguments. */
    private int fakeRun(List<String> cmd, YoutubePackService.LineSink sink, Duration timeout, java.util.function.BooleanSupplier cancelled) throws IOException {
        commands.add(cmd);
        if (cmd.contains("-c")) {
            sink.line("2026.11.23", false);
            return ytDlpInstalled ? 0 : 1;
        }
        if (cmd.get(0).equals("yt-dlp")) {
            return 1;
        }
        if (cmd.get(0).equals("ffmpeg") && cmd.contains("-version")) {
            return ffmpegInstalled ? 0 : 1;
        }
        String url = cmd.get(cmd.size() - 1);
        if (cmd.contains("-J")) {
            if (metadataTimesOut.contains(url)) {
                throw new TitleVoiceService.CommandTimeoutException("d\u00e9lai d\u00e9pass\u00e9 (5 min)");
            }
            JsonObject info = metadata.get(url);
            if (info == null) {
                sink.line("ERROR: [youtube] xxxxxxxxxxx: Video unavailable", true);
                sink.line("null", false);
                return 1;
            }
            sink.line(info.encode(), false);
            return 0;
        }
        if (cmd.contains("--write-thumbnail")) {
            String id = url.substring(url.indexOf("v=") + 2);
            if (blocking.contains(id)) {
                sink.line("ERROR: [youtube] " + id + ": Sign in to confirm you\u2019re not a bot", true);
                return 1;
            }
            if (ageRestricted.contains(id)) {
                sink.line("ERROR: [youtube] " + id + ": Sign in to confirm your age. This video may be inappropriate for some users.", true);
                return 1;
            }
            if (fragmentsOnly.contains(id)) {
                Path out = Paths.get(cmd.get(cmd.indexOf("-o") + 1)).getParent();
                Files.write(out.resolve("media.webm.part-Frag3"), "fragment".getBytes(StandardCharsets.UTF_8));
                sink.line("ERROR: [download] Got error: The read operation timed out", true);
                return 1;
            }
            if (failing.contains(id)) {
                sink.line("ERROR: [youtube] " + id + ": Private video", true);
                return 1;
            }
            if (flaky.getOrDefault(id, 0) > 0) {
                flaky.merge(id, -1, Integer::sum);
                sink.line("ERROR: [download] Got error: Connection reset by peer", true);
                return 1;
            }
            Path out = Paths.get(cmd.get(cmd.indexOf("-o") + 1)).getParent();
            sink.line("[download]  50.0% of 1.00MiB", false);
            Files.write(out.resolve("media.webm"), ("audio " + id).getBytes(StandardCharsets.UTF_8));
            ImageIO.write(YoutubePackBuilderTest.picture(640, 360, Color.BLUE), "jpg", out.resolve("media.jpg").toFile());
            sink.line("[download] 100.0% of 1.00MiB", false);
            return 0;
        }
        if (cmd.get(0).equals("ffmpeg")) {
            String in = cmd.get(cmd.indexOf("-i") + 1);
            Files.write(Paths.get(url), ("mp3 of " + Files.readString(Paths.get(in))).getBytes(StandardCharsets.UTF_8));
            return 0;
        }
        throw new IOException("unexpected command " + cmd);
    }

    private YoutubePackService service() {
        return service(this::fakeRun, List.of("python"));
    }

    private YoutubePackService service(YoutubePackService.CommandRunner runner, List<String> pythons) {
        YoutubePackService s = new YoutubePackService(runner, pythons,
                id -> segments.getOrDefault(id, List.of()),
                (text, engine, voice) -> {
                    voiceCalls[0]++;
                    spokenTexts.add(text);
                    if (voiceRefusesText) {
                        throw new TitleVoiceException(TitleVoiceException.Code.INVALID_REQUEST, "texte refus\u00e9");
                    }
                    if (!voiceWorks) {
                        throw new TitleVoiceException(TitleVoiceException.Code.TTS_UNAVAILABLE, "aucune voix");
                    }
                    try {
                        return TitleVoiceServiceTest.wave(32000, 1);
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                },
                new YoutubePackService.Library() {
                    @Override
                    public Path directory() {
                        return libraryDir;
                    }

                    @Override
                    public boolean add(String name, Path file) {
                        try {
                            Files.move(file, libraryDir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
                            return true;
                        } catch (IOException e) {
                            return false;
                        }
                    }
                },
                tmp.resolve("work"), (ms, cancelled) -> sleeper.pause(ms, cancelled), List.of());
        // The sleeper is a stand-in: no real wait. Long enough that the conversion made meanwhile
        // never takes the whole pause, which would then be skipped (and the tests that cancel or
        // hold a creation from the sleeper would never get the chance)
        s.pauseMinMillis = 60_000;
        s.pauseMaxMillis = 60_000;
        return s;
    }

    private static JsonObject entry(String id, String title, int duration) {
        return new JsonObject().put("id", id).put("title", title).put("duration", duration).put("channel", "Dalton TV");
    }

    private void playlist(String url, String title, JsonObject... entries) {
        metadata.put(url, new JsonObject().put("_type", "playlist").put("title", title).put("entries", new JsonArray(List.of((Object[]) entries))));
    }

    private static YoutubePackJob await(YoutubePackJob job) throws InterruptedException {
        long end = System.currentTimeMillis() + 20_000;
        while (job.isRunning() && System.currentTimeMillis() < end) {
            Thread.sleep(20);
        }
        assertFalse(job.isRunning(), "job still running: " + job.toJson().encodePrettily());
        return job;
    }

    private static YoutubePackRequest request(JsonObject body) {
        return YoutubePackRequest.fromJson(body);
    }

    private static final String PLAYLIST = "https://www.youtube.com/playlist?list=PL123";

    @Test
    void aPlaylistBecomesAPackInTheLibrary() throws Exception {
        playlist(PLAYLIST, "Les Dalton",
                entry("aaaaaaaaaa1", "Les Dalton - Le toutou (S01E02) | Dalton TV", 600),
                entry("aaaaaaaaaa2", "Les Dalton - Le magot (S01E01) [HD]", 610),
                entry("aaaaaaaaaa3", "Les Dalton - Ma Dalton (S02E01)", 620),
                entry("aaaaaaaaaa4", "Les Dalton - Bande-annonce", 20));
        segments.put("aaaaaaaaaa2", List.of(new double[]{0, 12.5}, new double[]{590, 610}));
        YoutubePackService service = service();
        YoutubePackJob job = await(service.start(request(new JsonObject()
                .put("urls", PLAYLIST + "\n").put("minDuration", 60).put("pauses", false))));

        JsonObject state = job.toJson();
        assertEquals("DONE", state.getString("state"), state.encodePrettily());
        // Finished means the temporary files are already gone
        try (java.util.stream.Stream<Path> left = Files.list(tmp.resolve("work"))) {
            assertEquals(0, left.count());
        }
        JsonObject result = state.getJsonObject("result");
        assertEquals("Les Dalton.zip", result.getString("path"));
        assertEquals("Les Dalton", result.getString("title"));
        assertEquals(3, result.getInteger("stories"));
        assertEquals(1.0, state.getDouble("progress"));

        Path pack = libraryDir.resolve("Les Dalton.zip");
        StoryPack read;
        try (InputStream in = Files.newInputStream(pack)) {
            read = new ArchiveStoryPackReader().read(in);
        }
        assertEquals(7, read.getStageNodes().size());
        JsonObject story;
        try (ZipFile z = new ZipFile(pack.toFile()); InputStream in = z.getInputStream(z.getEntry("story.json"))) {
            story = new JsonObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        // Cleaned, prefix removed, sorted by season and episode; the short video is filtered out
        List<String> titles = story.getJsonArray("stageNodes").stream().map(o -> ((JsonObject) o).getString("name"))
                .filter(n -> !n.startsWith("Histoire - ") && !n.equals("Couverture")).collect(Collectors.toList());
        assertEquals(List.of("Le magot", "Le toutou", "Ma Dalton"), titles);

        // SponsorBlock: credits cut out of the second video only
        List<List<String>> conversions = commands.stream().filter(c -> c.get(0).equals("ffmpeg") && c.contains("-i")).collect(Collectors.toList());
        assertEquals(3, conversions.size());
        String filters = conversions.get(0).get(conversions.get(0).indexOf("-af") + 1);
        assertEquals("aselect='between(t,12.500,590.000)',asetpts=N/SR/TB,loudnorm=I=-16:TP=-1:LRA=11", filters);
        assertEquals("loudnorm=I=-16:TP=-1:LRA=11", conversions.get(1).get(conversions.get(1).indexOf("-af") + 1));
        assertTrue(conversions.get(0).contains("96k"));

        // Arguments: no shell, the link after "--", the language asked for
        List<String> meta = commands.stream().filter(c -> c.contains("-J")).findFirst().get();
        assertEquals(List.of("python", "-E", "-m", "yt_dlp"), meta.subList(0, 4));
        assertEquals("--", meta.get(meta.size() - 2));
        assertTrue(meta.contains("youtube:lang=fr"));
        assertTrue(state.getJsonArray("log").encode().contains("rangement par saison"));

        // A second pack of the same name does not replace the first one
        YoutubePackJob again = await(service.start(request(new JsonObject().put("urls", new JsonArray().add(PLAYLIST)).put("pauses", false))));
        assertEquals("Les Dalton (2).zip", again.toJson().getJsonObject("result").getString("path"));
    }

    @Test
    void videosLinkedOneByOneMakeOnePack() throws Exception {
        metadata.put("https://www.youtube.com/watch?v=bbbbbbbbbb1", entry("bbbbbbbbbb1", "Conte du soir - La lune", 300));
        metadata.put("https://youtu.be/bbbbbbbbbb2", entry("bbbbbbbbbb2", "Conte du soir - Le soleil", 300));
        failing.add("bbbbbbbbbb2");
        List<Long> pauses = new ArrayList<>();
        sleeper = (ms, cancelled) -> pauses.add(ms);
        YoutubePackService s = service();
        s.pauseMinMillis = 60_000;
        s.pauseMaxMillis = 60_000;
        YoutubePackJob job = await(s.start(request(new JsonObject()
                .put("urls", new JsonArray().add("https://www.youtube.com/watch?v=bbbbbbbbbb1").add("youtu.be/bbbbbbbbbb2"))
                .put("title", "Mes contes").put("sponsorBlock", false).put("bitrate", 64))));
        JsonObject state = job.toJson();
        assertEquals("DONE", state.getString("state"), state.encodePrettily());
        assertEquals(1, state.getJsonObject("result").getInteger("stories"));
        assertEquals(1, state.getJsonObject("result").getInteger("skipped"));
        assertTrue(state.getInteger("warnings") >= 1);
        assertTrue(state.getJsonArray("log").encode().contains("Private video"));
        // One pause between the two downloads, shortened by the conversion of the first video made meanwhile
        assertEquals(1, pauses.size());
        assertTrue(pauses.get(0) > 50_000 && pauses.get(0) <= 60_000, "pause " + pauses);
        assertTrue(Files.isRegularFile(libraryDir.resolve("Mes contes.zip")));
        // A private video: not asked twice, listed as missing for good
        assertEquals(1, commands.stream().filter(c -> c.contains("--write-thumbnail") && c.get(c.size() - 1).endsWith("bbbbbbbbbb2")).count());
        JsonObject missing = state.getJsonObject("result").getJsonArray("missing").getJsonObject(0);
        assertEquals("bbbbbbbbbb2", missing.getString("id"));
        assertEquals("UNAVAILABLE", missing.getString("reason"));
        assertFalse(missing.getBoolean("retry"));
        assertTrue(commands.stream().anyMatch(c -> c.contains("64k")));
    }

    @Test
    void thePreviewReadsTheLinksWithoutDownloading() throws Exception {
        playlist(PLAYLIST, "Les Dalton",
                entry("aaaaaaaaaa1", "Les Dalton - Le toutou (S01E02) | Dalton TV", 600),
                entry("aaaaaaaaaa2", "Les Dalton - Le magot (S01E01) [HD]", 610),
                entry("aaaaaaaaaa4", "Les Dalton - Bande-annonce", 20));
        YoutubePackJob job = await(service().start(request(new JsonObject()
                .put("urls", PLAYLIST).put("minDuration", 60).put("analyseOnly", true))));
        JsonObject state = job.toJson();
        assertEquals("DONE", state.getString("state"), state.encodePrettily());
        assertEquals("PREVIEW", state.getString("kind"));
        JsonObject result = state.getJsonObject("result");
        assertEquals("preview", result.getString("kind"));
        assertEquals("Les Dalton", result.getString("title"));
        JsonArray videos = result.getJsonArray("videos");
        // Cleaned and sorted as the pack would have them; the short video filtered out
        assertEquals(2, videos.size());
        assertEquals("aaaaaaaaaa2", videos.getJsonObject(0).getString("id"));
        assertEquals("Le magot", videos.getJsonObject(0).getString("title"));
        assertEquals("Les Dalton - Le magot (S01E01) [HD]", videos.getJsonObject(0).getString("raw"));
        assertEquals(610.0, videos.getJsonObject(0).getDouble("duration"));
        // Nothing downloaded, converted, spoken nor added
        assertTrue(commands.stream().noneMatch(c -> c.contains("bestaudio/best") || c.contains("-i")), commands.toString());
        assertEquals(0, voiceCalls[0]);
        try (java.util.stream.Stream<Path> files = Files.list(libraryDir)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void thePackIsMadeFromTheVideosChosenInThePreview() throws Exception {
        playlist(PLAYLIST, "Les Dalton", entry("aaaaaaaaaa1", "Un", 600), entry("aaaaaaaaaa2", "Deux", 600));
        YoutubePackJob job = await(service().start(request(new JsonObject()
                .put("urls", PLAYLIST).put("pauses", false).put("title", "Mes Dalton")
                .put("videos", new JsonArray()
                        .add(new JsonObject().put("id", "aaaaaaaaaa2").put("title", "Le magot"))
                        .add(new JsonObject().put("id", "aaaaaaaaaa1").put("title", "Le toutou").put("group", "Saison 1"))))));
        JsonObject state = job.toJson();
        assertEquals("DONE", state.getString("state"), state.encodePrettily());
        assertEquals("PACK", state.getString("kind"));
        assertEquals(2, state.getJsonObject("result").getInteger("stories"));
        // The links are not read again; the titles are the edited ones, in the chosen order
        assertTrue(commands.stream().noneMatch(c -> c.contains("-J")), commands.toString());
        assertTrue(spokenTexts.contains("Le magot"));
        assertTrue(spokenTexts.contains("Le toutou"));
        assertTrue(spokenTexts.contains("Mes Dalton"));
        List<String> downloads = commands.stream().filter(c -> c.contains("bestaudio/best"))
                .map(c -> c.get(c.size() - 1)).collect(Collectors.toList());
        assertEquals(List.of("https://www.youtube.com/watch?v=aaaaaaaaaa2", "https://www.youtube.com/watch?v=aaaaaaaaaa1"), downloads);
        assertTrue(Files.isRegularFile(libraryDir.resolve("Mes Dalton.zip")));
    }

    @Test
    void aPackMadeFromYoutubeIsUpdatedWithoutDownloadingItsStoriesAgain() throws Exception {
        playlist(PLAYLIST, "Les Dalton", entry("aaaaaaaaaa1", "Un", 600), entry("aaaaaaaaaa2", "Deux", 600));
        YoutubePackService service = service();
        YoutubePackJob made = await(service.start(request(new JsonObject()
                .put("urls", PLAYLIST).put("pauses", false).put("title", "Mes Dalton").put("bitrate", 64)
                .put("videos", new JsonArray()
                        .add(new JsonObject().put("id", "aaaaaaaaaa1").put("title", "Le magot").put("duration", 600))
                        .add(new JsonObject().put("id", "aaaaaaaaaa2").put("title", "Le toutou"))))));
        assertEquals("DONE", made.toJson().getString("state"), made.toJson().encodePrettily());
        String uuid = made.toJson().getJsonObject("result").getString("uuid");

        // What it was made from, kept in the pack
        JsonObject source = service.source("Mes Dalton.zip");
        assertEquals("Mes Dalton", source.getString("title"));
        assertEquals(1, source.getInteger("version"));
        assertEquals(List.of(PLAYLIST), source.getJsonArray("urls").getList());
        assertEquals(64, source.getJsonObject("options").getInteger("bitrate"));
        assertEquals("Le magot", source.getJsonArray("videos").getJsonObject(0).getString("title"));
        assertEquals(600.0, source.getJsonArray("videos").getJsonObject(0).getDouble("duration"));

        // Updated: a title changed, a story removed, a new video added
        commands.clear();
        spokenTexts.clear();
        YoutubePackJob updated = await(service.start(request(new JsonObject()
                .put("urls", new JsonArray().add(PLAYLIST).add("https://youtu.be/bbbbbbbbbb1"))
                .put("pauses", false).put("title", "Mes Dalton").put("replace", "Mes Dalton.zip")
                .put("videos", new JsonArray()
                        .add(new JsonObject().put("id", "bbbbbbbbbb1").put("title", "Le nouveau"))
                        .add(new JsonObject().put("id", "aaaaaaaaaa1").put("title", "Le magot d'or"))))));
        JsonObject state = updated.toJson();
        assertEquals("DONE", state.getString("state"), state.encodePrettily());
        JsonObject result = state.getJsonObject("result");
        assertEquals("Mes Dalton.zip", result.getString("path"));
        assertEquals(uuid, result.getString("uuid"));
        assertTrue(result.getBoolean("updated"));
        assertEquals(1, result.getInteger("reused"));
        assertEquals(2, result.getInteger("stories"));
        // Only the new video downloaded and converted
        List<String> downloads = commands.stream().filter(c -> c.contains("bestaudio/best"))
                .map(c -> c.get(c.size() - 1)).collect(Collectors.toList());
        assertEquals(List.of("https://www.youtube.com/watch?v=bbbbbbbbbb1"), downloads);
        assertEquals(1, commands.stream().filter(c -> c.get(0).equals("ffmpeg") && c.contains("-i")).count());
        assertTrue(spokenTexts.contains("Le magot d'or"));

        // Replaced in place: one file, version 2, the reused audio is the one of the first pack
        try (java.util.stream.Stream<Path> files = Files.list(libraryDir)) {
            assertEquals(List.of("Mes Dalton.zip"), files.map(p -> p.getFileName().toString()).collect(Collectors.toList()));
        }
        JsonObject again = service.source("Mes Dalton.zip");
        assertEquals(2, again.getInteger("version"));
        assertEquals(List.of("bbbbbbbbbb1", "aaaaaaaaaa1"), again.getJsonArray("videos").stream()
                .map(o -> ((JsonObject) o).getString("id")).collect(Collectors.toList()));
        try (ZipFile z = new ZipFile(libraryDir.resolve("Mes Dalton.zip").toFile())) {
            JsonObject kept = new JsonObject(new String(z.getInputStream(z.getEntry("youtube.json")).readAllBytes(), StandardCharsets.UTF_8));
            String audio = kept.getJsonArray("videos").getJsonObject(1).getString("audio");
            assertEquals("mp3 of audio aaaaaaaaaa1", new String(z.getInputStream(z.getEntry(audio)).readAllBytes(), StandardCharsets.UTF_8));
            assertNotNull(z.getEntry(kept.getJsonArray("videos").getJsonObject(1).getString("thumbnail")));
        }

        // A pack that does not come from YouTube, or a name outside the library, is refused
        Files.write(libraryDir.resolve("autre.zip"), new byte[]{'P', 'K', 5, 6, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
        assertEquals(YoutubePackException.Code.NOT_FOUND, assertThrows(YoutubePackException.class, () -> service.source("autre.zip")).getCode());
        assertEquals(YoutubePackException.Code.INVALID_REQUEST, assertThrows(YoutubePackException.class, () -> service.source("../Mes Dalton.zip")).getCode());
        assertEquals(YoutubePackException.Code.NOT_FOUND, assertThrows(YoutubePackException.class, () -> service.source("absent.zip")).getCode());
    }

    @Test
    void theCoverIsTheThumbnailOrThePictureChosen() throws Exception {
        playlist(PLAYLIST, "Les Dalton", entry("aaaaaaaaaa1", "Un", 600), entry("aaaaaaaaaa2", "Deux", 600));
        YoutubePackService service = service();
        JsonArray videos = new JsonArray()
                .add(new JsonObject().put("id", "aaaaaaaaaa1").put("title", "Le magot"))
                .add(new JsonObject().put("id", "aaaaaaaaaa2").put("title", "Le toutou"));
        YoutubePackJob byVideo = await(service.start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false)
                .put("title", "Par video").put("videos", videos).put("cover", new JsonObject().put("video", "aaaaaaaaaa2")))));
        assertEquals("DONE", byVideo.toJson().getString("state"), byVideo.toJson().encodePrettily());
        assertEquals(new JsonObject().put("video", "aaaaaaaaaa2"), service.source("Par video.zip").getJsonObject("cover"));

        java.io.ByteArrayOutputStream png = new java.io.ByteArrayOutputStream();
        ImageIO.write(YoutubePackBuilderTest.picture(400, 300, Color.RED), "png", png);
        String dataUrl = "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(png.toByteArray());
        YoutubePackJob byImage = await(service.start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false)
                .put("title", "Par image").put("videos", videos).put("cover", new JsonObject().put("image", dataUrl)))));
        assertEquals("DONE", byImage.toJson().getString("state"), byImage.toJson().encodePrettily());
        assertEquals(dataUrl, service.source("Par image.zip").getJsonObject("cover").getString("image"));
        // The cover of the pack is the red picture (with the title band across the middle)
        try (ZipFile z = new ZipFile(libraryDir.resolve("Par image.zip").toFile())) {
            java.awt.image.BufferedImage cover = ImageIO.read(z.getInputStream(z.getEntry("thumbnail.png")));
            Color corner = new Color(cover.getRGB(5, 5));
            assertTrue(corner.getRed() > 200 && corner.getBlue() < 60, corner.toString());
        }
        // Without a choice: no cover in the source
        YoutubePackJob auto = await(service.start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false)
                .put("title", "Auto").put("videos", videos))));
        assertEquals("DONE", auto.toJson().getString("state"));
        assertEquals(null, service.source("Auto.zip").getValue("cover"));

        assertThrows(YoutubePackException.class, () -> request(new JsonObject().put("urls", PLAYLIST)
                .put("cover", new JsonObject().put("image", "data:text/html;base64,PGI+"))));
    }

    @Test
    void stopsDownloadingWhenYoutubeBlocks() throws Exception {
        playlist(PLAYLIST, "Bloqu\u00e9e", entry("ccccccccccc", "Un", 100), entry("ccccccccccd", "Deux", 100), entry("cccccccccce", "Trois", 100));
        blocking.add("ccccccccccd");
        YoutubePackJob job = await(service().start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false))));
        JsonObject state = job.toJson();
        assertEquals("DONE", state.getString("state"));
        assertEquals(1, state.getJsonObject("result").getInteger("stories"));
        assertTrue(state.getJsonObject("result").getBoolean("blocked"));
        // The third video was never asked for
        assertFalse(commands.stream().anyMatch(c -> c.get(c.size() - 1).endsWith("cccccccccce")));

        blocking.add("ccccccccccc");
        commands.clear();
        YoutubePackJob failed = await(service().start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false))));
        assertEquals("FAILED", failed.toJson().getString("state"));
        assertEquals("BLOCKED", failed.toJson().getString("error"));
    }

    @Test
    void aPackStoppedByYoutubeIsCompletedLater() throws Exception {
        playlist(PLAYLIST, "Bloqu\u00e9e", entry("mmmmmmmmmm1", "Un", 100), entry("mmmmmmmmmm2", "Deux", 100), entry("mmmmmmmmmm3", "Trois", 100));
        blocking.add("mmmmmmmmmm2");
        YoutubePackService service = service();
        JsonObject state = await(service.start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false)))).toJson();
        assertEquals("DONE", state.getString("state"), state.encodePrettily());
        JsonObject result = state.getJsonObject("result");
        assertEquals(1, result.getInteger("stories"));
        assertEquals(List.of("BLOCKED", "BLOCKED"), result.getJsonArray("missing").stream()
                .map(o -> ((JsonObject) o).getString("reason")).collect(Collectors.toList()));
        assertTrue(result.getJsonArray("missing").getJsonObject(0).getBoolean("retry"));

        // The pack remembers them, at their place
        JsonObject source = service.source(result.getString("path"));
        JsonArray videos = source.getJsonArray("videos");
        assertEquals(List.of("mmmmmmmmmm1", "mmmmmmmmmm2", "mmmmmmmmmm3"), videos.stream()
                .map(o -> ((JsonObject) o).getString("id")).collect(Collectors.toList()));
        assertEquals(null, videos.getJsonObject(0).getString("missing"));
        assertEquals("BLOCKED", videos.getJsonObject(1).getString("missing"));
        assertTrue(videos.getJsonObject(2).getBoolean("retry"));

        // "Compléter le pack": the update downloads only the missing ones
        blocking.clear();
        commands.clear();
        JsonArray chosen = new JsonArray();
        videos.forEach(o -> chosen.add(new JsonObject().put("id", ((JsonObject) o).getString("id")).put("title", ((JsonObject) o).getString("title"))));
        JsonObject completed = await(service.start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false)
                .put("replace", result.getString("path")).put("videos", chosen)))).toJson();
        assertEquals("DONE", completed.getString("state"), completed.encodePrettily());
        assertEquals(3, completed.getJsonObject("result").getInteger("stories"));
        assertEquals(1, completed.getJsonObject("result").getInteger("reused"));
        assertTrue(completed.getJsonObject("result").getJsonArray("missing").isEmpty());
        assertEquals(List.of("https://www.youtube.com/watch?v=mmmmmmmmmm2", "https://www.youtube.com/watch?v=mmmmmmmmmm3"),
                commands.stream().filter(c -> c.contains("bestaudio/best")).map(c -> c.get(c.size() - 1)).collect(Collectors.toList()));
        assertTrue(service.source(result.getString("path")).getJsonArray("videos").stream()
                .noneMatch(o -> ((JsonObject) o).containsKey("missing")));
    }

    @Test
    void videosDownloadedBeforeACancellationAreNotDownloadedAgain() throws Exception {
        playlist(PLAYLIST, "Reprise", entry("nnnnnnnnnn1", "Un", 100), entry("nnnnnnnnnn2", "Deux", 100));
        YoutubePackService service = service();
        AtomicReference<YoutubePackJob> started = new AtomicReference<>();
        CountDownLatch known = new CountDownLatch(1);
        sleeper = (ms, cancelled) -> {
            known.await(5, TimeUnit.SECONDS);
            service.cancel(started.get().getId());
        };
        started.set(service.start(request(new JsonObject().put("urls", PLAYLIST))));
        known.countDown();
        assertEquals("CANCELLED", await(started.get()).toJson().getString("state"));
        assertTrue(Files.isDirectory(tmp.resolve("work").resolve(YoutubePackService.CACHE_DIR).resolve("nnnnnnnnnn1")));

        sleeper = (ms, cancelled) -> { };
        commands.clear();
        JsonObject state = await(service.start(request(new JsonObject().put("urls", PLAYLIST)))).toJson();
        assertEquals("DONE", state.getString("state"), state.encodePrettily());
        assertEquals(2, state.getJsonObject("result").getInteger("stories"));
        assertEquals(List.of("https://www.youtube.com/watch?v=nnnnnnnnnn2"),
                commands.stream().filter(c -> c.contains("bestaudio/best")).map(c -> c.get(c.size() - 1)).collect(Collectors.toList()));
        assertTrue(state.getJsonArray("log").encode().contains("reprise(s) d'une cr\u00e9ation pr\u00e9c\u00e9dente"));
        // In the pack: the downloads are removed
        assertFalse(Files.exists(tmp.resolve("work").resolve(YoutubePackService.CACHE_DIR)));
    }

    @Test
    void aFailedDownloadIsTriedOnceMore() throws Exception {
        playlist(PLAYLIST, "Fragile", entry("ooooooooo01", "Un", 100), entry("ooooooooo02", "Deux", 100));
        flaky.put("ooooooooo01", 1);
        flaky.put("ooooooooo02", 5);
        JsonObject state = await(service().start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false)))).toJson();
        assertEquals("DONE", state.getString("state"), state.encodePrettily());
        JsonObject result = state.getJsonObject("result");
        assertEquals(1, result.getInteger("stories"));
        assertEquals(2, commands.stream().filter(c -> c.contains("bestaudio/best") && c.get(c.size() - 1).endsWith("ooooooooo01")).count());
        assertEquals(2, commands.stream().filter(c -> c.contains("bestaudio/best") && c.get(c.size() - 1).endsWith("ooooooooo02")).count());
        assertTrue(state.getJsonArray("log").encode().contains("nouvel essai"));
        JsonObject missing = result.getJsonArray("missing").getJsonObject(0);
        assertEquals("DOWNLOAD", missing.getString("reason"));
        assertTrue(missing.getBoolean("retry"));
        assertTrue(missing.getString("detail").contains("Connection reset"));
    }

    @Test
    void whatYtDlpSaysTellsWhetherToTryAgain() {
        assertTrue(YoutubePackService.unavailable("[youtube] abc: Private video. Sign in if you've been granted access"));
        assertTrue(YoutubePackService.unavailable("Sign in to confirm your age. This video may be inappropriate"));
        assertTrue(YoutubePackService.unavailable("Join this channel to get access to members-only content"));
        assertFalse(YoutubePackService.unavailable("Got error: Connection reset by peer"));
        assertTrue(YoutubePackService.outdated("[youtube] abc: Unable to extract nsig function code"));
        assertTrue(YoutubePackService.outdated("Requested format is not available. Use --list-formats"));
        assertTrue(YoutubePackService.outdated("unable to download video data: HTTP Error 403: Forbidden"));
        assertFalse(YoutubePackService.outdated("Got error: The read operation timed out"));
        assertFalse(YoutubePackService.outdated(null));
    }

    @Test
    void aPackMadeAgainFromTheSameLinksIsANewPackForTheLunii() throws Exception {
        playlist(PLAYLIST, "Doublon", entry("ppppppppp01", "Un", 100), entry("ppppppppp02", "Deux", 100));
        YoutubePackService service = service();
        JsonObject first = await(service.start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false)))).toJson();
        assertEquals("DONE", first.getString("state"), first.encodePrettily());

        // The preview says which pack of the library has the same links
        JsonObject preview = await(service.start(request(new JsonObject().put("urls", PLAYLIST).put("analyseOnly", true)))).toJson();
        JsonObject existing = preview.getJsonObject("result").getJsonObject("existing");
        assertNotNull(existing, preview.encodePrettily());
        assertEquals("Doublon.zip", existing.getString("path"));
        assertEquals("Doublon", existing.getString("title"));

        // Made anyway: another identifier, so the Lunii keeps both
        JsonObject second = await(service.start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false)))).toJson();
        assertEquals("DONE", second.getString("state"), second.encodePrettily());
        assertFalse(first.getJsonObject("result").getString("uuid").equals(second.getJsonObject("result").getString("uuid")));
        assertTrue(second.getJsonArray("log").encode().contains("son propre identifiant"));
    }

    @Test
    void nothingToDownload() throws Exception {
        YoutubePackJob job = await(service().start(request(new JsonObject().put("urls", "https://www.youtube.com/watch?v=zzzzzzzzzzz"))));
        assertEquals("NOTHING_DOWNLOADED", job.toJson().getString("error"));
        assertTrue(job.toJson().getJsonArray("log").encode().contains("Video unavailable"));
        try (java.util.stream.Stream<Path> left = Files.list(tmp.resolve("work"))) {
            assertEquals(0, left.count(), "temporary files are removed");
        }
    }

    @Test
    void cancelledBetweenTwoDownloads() throws Exception {
        playlist(PLAYLIST, "Longue", entry("ddddddddddd", "Un", 100), entry("dddddddddde", "Deux", 100));
        YoutubePackService service = service();
        AtomicReference<YoutubePackJob> started = new AtomicReference<>();
        CountDownLatch known = new CountDownLatch(1);
        sleeper = (ms, cancelled) -> {
            known.await(5, TimeUnit.SECONDS);
            service.cancel(started.get().getId());
            assertTrue(cancelled.getAsBoolean());
        };
        started.set(service.start(request(new JsonObject().put("urls", PLAYLIST))));
        known.countDown();
        YoutubePackJob job = await(started.get());
        assertEquals("CANCELLED", job.toJson().getString("state"));
        assertEquals("CANCELLED", job.toJson().getString("error"));
        assertEquals(0, Files.list(libraryDir).count());
    }

    @Test
    void oneCreationAtATime() throws Exception {
        playlist(PLAYLIST, "Longue", entry("eeeeeeeeeee", "Un", 100), entry("eeeeeeeeeef", "Deux", 100));
        CountDownLatch release = new CountDownLatch(1);
        sleeper = (ms, cancelled) -> release.await(10, TimeUnit.SECONDS);
        YoutubePackService service = service();
        YoutubePackJob first = service.start(request(new JsonObject().put("urls", PLAYLIST)));
        YoutubePackException busy = assertThrows(YoutubePackException.class,
                () -> service.start(request(new JsonObject().put("urls", PLAYLIST))));
        assertEquals(YoutubePackException.Code.BUSY, busy.getCode());
        assertEquals(first.getId(), service.current().get().getId());
        release.countDown();
        await(first);
        assertEquals(first, service.job(first.getId()).get());
        assertEquals(YoutubePackException.Code.NOT_FOUND,
                assertThrows(YoutubePackException.class, () -> service.cancel("inconnu")).getCode());
    }

    @Test
    void missingToolsAreReported() {
        ffmpegInstalled = false;
        YoutubePackService service = service();
        YoutubePackException e = assertThrows(YoutubePackException.class,
                () -> service.start(request(new JsonObject().put("urls", PLAYLIST))));
        assertEquals(YoutubePackException.Code.TOOLS_MISSING, e.getCode());
        assertTrue(e.getMessage().contains("ffmpeg"));
        JsonObject tools = service.tools(false).toJson();
        assertFalse(tools.getBoolean("ready"));
        assertTrue(tools.getBoolean("ytDlp"));
        assertEquals("2026.11.23", tools.getString("ytDlpVersion"));

        ytDlpInstalled = false;
        ffmpegInstalled = true;
        JsonObject again = service.tools(true).toJson();
        assertFalse(again.getBoolean("ytDlp"));
        assertTrue(again.getString("message").contains("yt-dlp"));
    }

    @Test
    void studiosOwnCopiesOfTheToolsComeFirst() throws Exception {
        Path toolsDir = tmp.resolve("tools");
        YoutubeToolsInstaller installer = new YoutubeToolsInstaller(toolsDir, "Windows 11", "amd64",
                new YoutubeToolsInstaller.Downloader() {
                    @Override
                    public String text(java.net.URI uri) throws IOException {
                        throw new IOException("offline");
                    }

                    @Override
                    public void download(java.net.URI uri, java.io.OutputStream out, YoutubeToolsInstaller.Progress progress,
                                         java.util.function.BooleanSupplier cancelled) throws IOException {
                        throw new IOException("offline");
                    }
                });
        String myYtDlp = toolsDir.resolve("yt-dlp.exe").toString();
        String myFfmpeg = toolsDir.resolve("ffmpeg").resolve("ffmpeg.exe").toString();
        YoutubePackService.CommandRunner runner = (cmd, sink, timeout, cancelled) -> {
            commands.add(cmd);
            if (cmd.get(0).equals(myYtDlp) && cmd.contains("--version")) {
                sink.line("2026.12.01", false);
                return 0;
            }
            if (cmd.get(0).equals(myFfmpeg) && cmd.contains("-version")) {
                return 0;
            }
            return 1;    // no Python, nothing on the PATH
        };
        YoutubePackService service = new YoutubePackService(runner, List.of("python"), id -> List.of(), (t, e, v) -> null,
                null, tmp.resolve("work"), (ms, c) -> { }, List.of(), installer);

        YoutubePackService.Tools none = service.tools(true);
        assertFalse(none.ready());
        assertFalse(none.problem().contains("Lunii Pack"), none.problem());
        JsonObject install = service.installStatus(none);
        assertEquals(new JsonArray().add("ytDlp").add("ffmpeg").add("deno"), install.getJsonArray("available"));
        assertFalse(install.getBoolean("running"));

        Files.createDirectories(toolsDir.resolve("ffmpeg"));
        Files.writeString(Paths.get(myYtDlp), "exe");
        Files.writeString(Paths.get(myFfmpeg), "exe");
        YoutubePackService.Tools mine = service.tools(true);
        assertTrue(mine.ready());
        assertEquals(List.of(myYtDlp), mine.ytDlp);
        assertEquals("2026.12.01", mine.ytDlpVersion);
        assertEquals(myFfmpeg, mine.ffmpeg);
        assertTrue(commands.stream().noneMatch(c -> c.contains("-c") && commands.indexOf(c) > 3),
                "Python is not asked once STUdio's yt-dlp answers");
        assertEquals(new JsonArray().add("deno"), service.installStatus(mine).getJsonArray("available"));

        Files.createDirectories(toolsDir.resolve("deno"));
        Files.writeString(toolsDir.resolve("deno").resolve("deno.exe"), "exe");
        YoutubePackService.Tools withDeno = service.tools(true);
        assertEquals(List.of("deno:" + toolsDir.resolve("deno").resolve("deno.exe")), withDeno.jsRuntimes);
        assertTrue(service.installStatus(withDeno).getJsonArray("available").isEmpty());
        YoutubePackException nothing = assertThrows(YoutubePackException.class, () -> service.install(Set.of()));
        assertEquals(YoutubePackException.Code.INVALID_REQUEST, nothing.getCode());
    }

    @Test
    void packWithoutVoicesWhenNoneWorks() throws Exception {
        voiceWorks = false;
        metadata.put("https://www.youtube.com/watch?v=fffffffffff", entry("fffffffffff", "Seule", 100));
        YoutubePackJob job = await(service().start(request(new JsonObject().put("urls", "fffffffffff"))));
        JsonObject state = job.toJson();
        assertEquals("DONE", state.getString("state"));
        assertEquals("Seule", state.getJsonObject("result").getString("title"));
        assertEquals(2, state.getJsonObject("result").getInteger("silentTitles"));
        assertNotNull(new ArchiveStoryPackReader().readMetadata(libraryDir.resolve("Seule.zip")));
    }

    @Test
    void channelTabsAreNotVideos() throws Exception {
        String channel = "https://www.youtube.com/@Blender";
        metadata.put(channel, new JsonObject().put("_type", "playlist").put("title", "Blender").put("entries", new JsonArray()
                .add(new JsonObject().put("_type", "url").put("ie_key", "YoutubeTab").put("id", "UCSMOQeBJ2RAnuFungnQOxLg").put("title", "Blender - Videos"))));
        YoutubePackJob job = await(service().start(request(new JsonObject().put("urls", channel))));
        assertEquals("NOTHING_DOWNLOADED", job.toJson().getString("error"));
        assertTrue(job.toJson().getJsonArray("log").encode().contains("cha\u00eene"));
        assertFalse(commands.stream().anyMatch(c -> c.contains("--write-thumbnail")));
        assertTrue(YoutubePackService.isVideoEntry(entry("aaaaaaaaaa1", "x", 1)));
    }

    @Test
    void audioKeptWhenOnlyPostProcessingFails() throws Exception {
        metadata.put("https://www.youtube.com/watch?v=ggggggggggg", entry("ggggggggggg", "Miniature cass\u00e9e", 100));
        YoutubePackService.CommandRunner real = this::fakeRun;
        YoutubePackService s = new YoutubePackService((cmd, sink, timeout, cancelled) -> {
            int code = real.run(cmd, sink, timeout, cancelled);
            if (cmd.contains("--write-thumbnail")) {
                sink.line("ERROR: Postprocessing: thumbnail conversion failed", true);
                return 1;
            }
            return code;
        }, List.of("python"), id -> List.of(), (t, e, v) -> null, new YoutubePackService.Library() {
            @Override
            public Path directory() {
                return libraryDir;
            }

            @Override
            public boolean add(String name, Path file) {
                return file.toFile().renameTo(libraryDir.resolve(name).toFile());
            }
        }, tmp.resolve("work"), (ms, c) -> { }, List.of());
        YoutubePackJob job = await(s.start(request(new JsonObject().put("urls", "ggggggggggg"))));
        assertEquals("DONE", job.toJson().getString("state"), job.toJson().encodePrettily());
        assertEquals(1, job.toJson().getJsonObject("result").getInteger("stories"));
    }

    @Test
    void packIdentifierComesFromTheLinks() {
        YoutubePackRequest a = request(new JsonObject().put("urls", "aaaaaaaaaa1\nbbbbbbbbbb1").put("title", "Mes histoires"));
        YoutubePackRequest b = request(new JsonObject().put("urls", "bbbbbbbbbb1\naaaaaaaaaa1"));
        YoutubePackRequest c = request(new JsonObject().put("urls", "ccccccccccc").put("title", "Mes histoires"));
        assertEquals(YoutubePackService.packId(a), YoutubePackService.packId(b));
        assertFalse(YoutubePackService.packId(a).equals(YoutubePackService.packId(c)));
    }

    @Test
    void aFailingVoiceIsNotAskedForEveryTitle() throws Exception {
        voiceWorks = false;
        playlist(PLAYLIST, "Muette", entry("hhhhhhhhhh1", "Un", 100), entry("hhhhhhhhhh2", "Deux", 100),
                entry("hhhhhhhhhh3", "Trois", 100), entry("hhhhhhhhhh4", "Quatre", 100), entry("hhhhhhhhhh5", "Cinq", 100));
        int[] calls = {0};
        voiceCalls = calls;
        YoutubePackJob job = await(service().start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false))));
        assertEquals("DONE", job.toJson().getString("state"));
        assertEquals(YoutubePackService.MAX_VOICE_FAILURES, calls[0]);
        assertEquals(6, job.toJson().getJsonObject("result").getInteger("silentTitles"));
    }

    @Test
    void keptIntervalsAfterCuts() {
        assertEquals(List.of(), YoutubePackService.keptIntervals(100, List.of()));
        List<double[]> k = YoutubePackService.keptIntervals(100, List.of(new double[]{90, 100}, new double[]{0, 5}, new double[]{40, 50}));
        assertEquals("5.0-40.0,50.0-90.0", k.stream().map(i -> i[0] + "-" + i[1]).collect(Collectors.joining(",")));
        // Everything cut: no cut at all rather than an empty story
        assertEquals(List.of(), YoutubePackService.keptIntervals(10, List.of(new double[]{0, 10})));
    }

    @Test
    void sponsorBlockAnswers() throws IOException {
        List<double[]> s = YoutubePackService.parseSegments("[{\"segment\":[1.5,9],\"actionType\":\"skip\"},{\"segment\":[20,30],\"actionType\":\"mute\"}]");
        assertEquals(1, s.size());
        assertEquals(9.0, s.get(0)[1]);
        assertThrows(IOException.class, () -> YoutubePackService.parseSegments("<html>"));
    }

    @Test
    void blockingMessages() {
        assertTrue(YoutubePackService.isBlocked("ERROR: [youtube] x: Sign in to confirm you're not a bot"));
        assertTrue(YoutubePackService.isBlocked("HTTP Error 429: Too Many Requests"));
        assertFalse(YoutubePackService.isBlocked("ERROR: Private video"));
        // The age check concerns one video, not the whole playlist
        assertFalse(YoutubePackService.isBlocked("ERROR: [youtube] x: Sign in to confirm your age. This video may be inappropriate for some users."));
        assertFalse(YoutubePackService.isBlocked("ERROR: [youtube] x: Connectez-vous pour confirmer votre \u00e2ge"));
        assertTrue(YoutubePackService.isBlocked("ERROR: [youtube] x: Connectez-vous pour confirmer que vous n'\u00eates pas un robot"));
    }

    @Test
    void anAgeRestrictedVideoIsSkippedWithoutStoppingThePlaylist() throws Exception {
        playlist(PLAYLIST, "Ages", entry("iiiiiiiiii1", "Un", 100), entry("iiiiiiiiii2", "Deux", 100), entry("iiiiiiiiii3", "Trois", 100));
        ageRestricted.add("iiiiiiiiii2");
        JsonObject state = await(service().start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false)))).toJson();
        assertEquals("DONE", state.getString("state"), state.encodePrettily());
        assertEquals(2, state.getJsonObject("result").getInteger("stories"));
        assertFalse(state.getJsonObject("result").getBoolean("blocked"));
        assertTrue(state.getJsonArray("log").encode().contains("confirm your age"));
        assertTrue(commands.stream().anyMatch(c -> c.get(c.size() - 1).endsWith("iiiiiiiiii3")));
    }

    @Test
    void aLinkThatDoesNotAnswerCostsOnlyThatLink() throws Exception {
        metadataTimesOut.add("https://www.youtube.com/watch?v=jjjjjjjjjj1");
        metadata.put("https://www.youtube.com/watch?v=jjjjjjjjjj2", entry("jjjjjjjjjj2", "Rapide", 100));
        JsonObject state = await(service().start(request(new JsonObject()
                .put("urls", new JsonArray().add("jjjjjjjjjj1").add("jjjjjjjjjj2")).put("pauses", false)))).toJson();
        assertEquals("DONE", state.getString("state"), state.encodePrettily());
        assertEquals(1, state.getJsonObject("result").getInteger("stories"));
        String log = state.getJsonArray("log").encode();
        assertTrue(log.contains("lien ignor\u00e9") && log.contains("d\u00e9lai d\u00e9pass\u00e9"), log);
    }

    @Test
    void anUnfinishedDownloadIsNotTakenForTheAudio() throws Exception {
        metadata.put("https://www.youtube.com/watch?v=kkkkkkkkkk1", entry("kkkkkkkkkk1", "Coup\u00e9e", 100));
        metadata.put("https://www.youtube.com/watch?v=kkkkkkkkkk2", entry("kkkkkkkkkk2", "Enti\u00e8re", 100));
        fragmentsOnly.add("kkkkkkkkkk1");
        JsonObject state = await(service().start(request(new JsonObject()
                .put("urls", new JsonArray().add("kkkkkkkkkk1").add("kkkkkkkkkk2")).put("pauses", false)))).toJson();
        assertEquals("DONE", state.getString("state"), state.encodePrettily());
        assertEquals(1, state.getJsonObject("result").getInteger("stories"));
        assertEquals(1, state.getJsonObject("result").getInteger("skipped"));

        assertTrue(YoutubePackService.isAudioFile("media.webm"));
        assertTrue(YoutubePackService.isAudioFile("media.M4A"));
        assertFalse(YoutubePackService.isAudioFile("media.jpg"));
        assertFalse(YoutubePackService.isAudioFile("media.webm.part"));
        assertFalse(YoutubePackService.isAudioFile("media.webm.part-Frag12"));
        assertFalse(YoutubePackService.isAudioFile("media.f251.webm.ytdl"));
        assertFalse(YoutubePackService.isAudioFile("media.temp.m4a"));
        assertFalse(YoutubePackService.isAudioFile("media."));
        assertFalse(YoutubePackService.isAudioFile("autre.webm"));
    }

    @Test
    void aPercentInTheTemporaryFolderIsNotATemplateField() {
        Path dir = tmp.resolve("100% s\u00fbr").resolve("v0");
        String template = YoutubePackService.outputTemplate(dir);
        assertTrue(template.contains("100%% s\u00fbr"), template);
        assertTrue(template.endsWith(java.io.File.separator + "media.%(ext)s"), template);
    }

    @Test
    void thumbnailsAreKeptAtTheScreenSize() throws Exception {
        Path jpg = tmp.resolve("big.jpg");
        ImageIO.write(YoutubePackBuilderTest.picture(1920, 1080, Color.GREEN), "jpg", jpg.toFile());
        java.awt.image.BufferedImage img = YoutubePackService.thumbnail(jpg);
        assertEquals(YoutubePackBuilder.WIDTH, img.getWidth());
        assertEquals(YoutubePackBuilder.HEIGHT, img.getHeight());
        Path broken = tmp.resolve("broken.jpg");
        Files.writeString(broken, "pas une image");
        assertEquals(null, YoutubePackService.thumbnail(broken));
        assertEquals(null, YoutubePackService.thumbnail(null));
    }

    @Test
    void followingACreationNeverWaitsForTheProgramsToBeProbed() throws Exception {
        CountDownLatch probing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        YoutubePackService s = service((cmd, sink, timeout, cancelled) -> {
            if (cmd.contains("-c")) {
                probing.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return fakeRun(cmd, sink, timeout, cancelled);
        }, List.of("python"));
        CompletableFuture<YoutubePackService.Tools> probe = CompletableFuture.supplyAsync(() -> s.tools(true));
        try {
            assertTrue(probing.await(5, TimeUnit.SECONDS));
            // Answered while the probe is still running
            assertTrue(CompletableFuture.supplyAsync(s::current).get(2, TimeUnit.SECONDS).isEmpty());
            assertEquals(YoutubePackException.Code.NOT_FOUND, CompletableFuture.supplyAsync(() -> {
                try {
                    s.cancel("inconnu");
                    return null;
                } catch (YoutubePackException e) {
                    return e.getCode();
                }
            }).get(2, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        assertTrue(probe.get(10, TimeUnit.SECONDS).ready());
        // A request that waited for that probe uses its answer
        int probes = (int) commands.stream().filter(c -> c.contains("-c")).count();
        s.tools(false);
        assertEquals(probes, (int) commands.stream().filter(c -> c.contains("-c")).count());
    }

    @Test
    void malformedProgramLocationsAreNotAServerError() {
        String old = System.getProperty(YoutubePackService.FFMPEG_PROP);
        // Written with quotes, as Windows users do
        System.setProperty(YoutubePackService.FFMPEG_PROP, " \"ffmpeg\" ");
        try {
            // A location no path can hold (a NUL character, a quote on Windows)
            YoutubePackService s = service(this::fakeRun, List.of("C:\\py\u0000thon"));
            YoutubePackService.Tools t = s.tools(true);
            assertTrue(t.ready(), t.toJson().encode());
            assertEquals("ffmpeg", t.ffmpeg);
        } finally {
            if (old == null) {
                System.clearProperty(YoutubePackService.FFMPEG_PROP);
            } else {
                System.setProperty(YoutubePackService.FFMPEG_PROP, old);
            }
        }
        assertFalse(YoutubePackService.isAbsolutePath("\"C:\\Program Files\\ffmpeg\\ffmpeg.exe\""));
        assertEquals(null, YoutubePackService.absoluteParent("C:\\py\u0000thon"));
    }

    @Test
    void leftoversOfEarlierCreationsAreRemovedAtStart() throws Exception {
        Path work = tmp.resolve("work");
        Path old = Files.createDirectories(work.resolve("0c6f6a2e-old"));
        Files.writeString(old.resolve("media.webm"), "reste");
        Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.fromMillis(
                System.currentTimeMillis() - YoutubePackService.LEFTOVER_AGE_MILLIS - 60_000));
        // A recent folder may be the creation under way of another STUdio: kept
        Path recent = Files.createDirectories(work.resolve("5d1e2f3a-recent"));
        Path programs = Files.createDirectories(work.resolve(YoutubePackService.PROGRAMS_DIR));
        service();
        long end = System.currentTimeMillis() + 10_000;
        while (Files.exists(old) && System.currentTimeMillis() < end) {
            Thread.sleep(20);
        }
        assertFalse(Files.exists(old));
        assertTrue(Files.isDirectory(recent));
        assertTrue(Files.isDirectory(programs));
    }

    @Test
    void storiesTooLargeForStudioAreLeftOut() throws Exception {
        playlist(PLAYLIST, "Grande", entry("lllllllllll", "Un", 100), entry("llllllllll2", "Deux", 100), entry("llllllllll3", "Trois", 100));
        // Each converted file of the stand-in ffmpeg: "mp3 of audio <id>", 24 bytes
        YoutubePackService s = service();
        s.packReserveBytes = 0;
        s.storyReserveBytes = 0;
        s.maxPackBytes = 50;
        JsonObject state = await(s.start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false)))).toJson();
        assertEquals("DONE", state.getString("state"), state.encodePrettily());
        assertEquals(2, state.getJsonObject("result").getInteger("stories"));
        assertTrue(state.getJsonArray("log").encode().contains("d\u00e9passerait"));

        YoutubePackService tiny = service();
        tiny.maxAudioBytes = 10;
        JsonObject failed = await(tiny.start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false)))).toJson();
        assertEquals("FAILED", failed.getString("state"));
        assertTrue(failed.getJsonArray("log").encode().contains("trop longue"));
    }

    @Test
    void titlesWithNothingToSayAreNotSentToTheVoice() throws Exception {
        playlist(PLAYLIST, "Symboles", entry("mmmmmmmmmm1", "\ud83c\udfb5\ud83c\udfb6", 100), entry("mmmmmmmmmm2", "Deux", 100));
        JsonObject state = await(service().start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false)))).toJson();
        assertEquals("DONE", state.getString("state"), state.encodePrettily());
        assertTrue(spokenTexts.contains("Deux"));
        assertTrue(spokenTexts.stream().allMatch(YoutubePackService::isSpeakable), spokenTexts.toString());
        assertEquals(1, state.getJsonObject("result").getInteger("silentTitles"));
    }

    @Test
    void aRefusedTextDoesNotSilenceTheFollowingTitles() throws Exception {
        voiceRefusesText = true;
        playlist(PLAYLIST, "Refus", entry("nnnnnnnnnn1", "Un", 100), entry("nnnnnnnnnn2", "Deux", 100),
                entry("nnnnnnnnnn3", "Trois", 100), entry("nnnnnnnnnn4", "Quatre", 100), entry("nnnnnnnnnn5", "Cinq", 100));
        JsonObject state = await(service().start(request(new JsonObject().put("urls", PLAYLIST).put("pauses", false)))).toJson();
        assertEquals("DONE", state.getString("state"));
        // The pack title and the five titles, each asked for: the voice itself is not given up on
        assertEquals(6, voiceCalls[0]);
    }

    @Test
    void failuresInWords() {
        String denied = YoutubePackService.describe(new java.nio.file.AccessDeniedException("C:\\biblio\\pack.zip"));
        assertTrue(denied.startsWith("acc\u00e8s refus\u00e9") && denied.contains("C:\\biblio\\pack.zip"), denied);
        assertTrue(YoutubePackService.describe(new java.nio.file.FileSystemException("a.zip", null, "fichier utilis\u00e9"))
                .endsWith("(fichier utilis\u00e9)"));
        assertEquals("boom", YoutubePackService.describe(new IOException("boom")));
        assertEquals("java.lang.IllegalStateException", YoutubePackService.describe(new IllegalStateException()));
        // Cut to the voice service's limit, never inside a character
        String spoken = YoutubePackService.spokenText("\ud835\udc00".repeat(600));
        assertEquals(TitleVoiceService.MAX_TEXT_LENGTH, spoken.codePointCount(0, spoken.length()));
        assertEquals(2 * TitleVoiceService.MAX_TEXT_LENGTH, spoken.length());
    }

    @Test
    void theRealRunnerStartsProgramsInItsOwnEmptyFolder() throws Exception {
        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        Path dir = tmp.resolve("cwd");
        List<String> out = Collections.synchronizedList(new ArrayList<>());
        int code = new YoutubePackService.ProcessRunner(dir).run(List.of(java, "-cp", TitleVoiceServiceTest.absoluteClassPath(),
                PrintUserDir.class.getName()), (line, err) -> {
            if (!err) {
                out.add(line);
            }
        }, Duration.ofSeconds(30), () -> false);
        assertEquals(0, code);
        assertEquals(dir.toRealPath(), Paths.get(out.get(0)).toRealPath());
        assertTrue(Paths.get(YoutubePackService.ProcessRunner.programRelativeToStudio(List.of("venv/bin/python", "-E")).get(0)).isAbsolute());
        assertEquals(List.of("python", "-E"), YoutubePackService.ProcessRunner.programRelativeToStudio(List.of("python", "-E")));
    }

    public static class PrintUserDir {
        public static void main(String[] args) {
            System.out.println(System.getProperty("user.dir"));
        }
    }
}
