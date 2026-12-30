/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package studio.webui.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import studio.core.v1.model.StageNode;
import studio.core.v1.model.StoryPack;
import studio.core.v1.reader.archive.ArchiveStoryPackReader;
import studio.core.v1.utils.BytesUtils;
import studio.core.v1.utils.StreamingPackConversion;
import studio.core.v1.utils.XXTEACipher;
import studio.driver.StoryTellerException;
import studio.driver.StoryTellerException.Reason;
import studio.metadata.DatabaseMetadataService;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** What enters the library when a ZIP is added: put in STUdio's layout, or refused with the reason. */
@DisplayName("ZIPs added to the library")
class ArchiveImportTest {

    private static final String UUID = "11111111-2222-4333-8444-5555aaaabbbb";
    private static final String OFFICIAL = "c4139d59-872a-4d15-8cf1-76d34cdf38c6";

    @TempDir
    Path root;
    private Path library;
    private LibraryService service;
    private boolean databaseAvailable = true;
    /** Commands given to the stand-in for ffmpeg, which writes {@link #converted}. */
    private final List<List<String>> commands = new ArrayList<>();
    private byte[] converted;
    private final Map<String, String> previousProperties = new HashMap<>();

    @BeforeEach
    void setUp() throws IOException {
        library = Files.createDirectories(root.resolve("library"));
        Files.createDirectories(root.resolve("tmp"));
        Files.createDirectories(root.resolve("db"));
        setProperty(LibraryService.LOCAL_LIBRARY_PROP, library + File.separator);
        setProperty(LibraryService.TMP_DIR_PROP, root.resolve("tmp") + File.separator);
        setProperty(ConversionProvenanceStore.CONVERSIONS_DB_PROP, root.resolve("db").resolve("conversions.json").toString());
        setProperty(DeviceSourcedPackStore.DEVICE_SOURCED_DB_PROP, root.resolve("db").resolve("device-sourced.json").toString());
        setProperty(DatabaseMetadataService.UNOFFICIAL_DB_PROP, root.resolve("db").resolve("unofficial.json").toString());
        converted = blankMp3();
        service = service(new MediaTranscoder(null, (command, sink, timeout, cancelled) -> {
            commands.add(command);
            if (!command.contains("-version")) {
                Files.write(Paths.get(command.get(command.size() - 1)), converted);
            }
            return 0;
        }));
    }

    private LibraryService service(MediaTranscoder transcoder) {
        return new LibraryService(new DatabaseMetadataService(true) {
            @Override
            public boolean isOfficialPack(String uuid) {
                return OFFICIAL.equals(uuid.toLowerCase(Locale.ROOT));
            }

            @Override
            public boolean isOfficialShortId(String shortId) {
                return OFFICIAL.endsWith(shortId.toLowerCase(Locale.ROOT));
            }

            @Override
            public boolean isOfficialDatabaseAvailable() {
                return databaseAvailable;
            }
        }, transcoder);
    }

    @AfterEach
    void tearDown() {
        previousProperties.forEach((key, value) -> {
            if (value == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, value);
            }
        });
    }

    private void setProperty(String key, String value) {
        previousProperties.putIfAbsent(key, System.getProperty(key));
        System.setProperty(key, value);
    }

    // ------------------------------------------------- fixtures

    private static byte[] png() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(320, 240, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }

    private static byte[] blankMp3() {
        return studio.core.v1.writer.fs.FsStoryPackWriter.blankAudio();
    }

    private static byte[] story(String uuid, String audio, String image) {
        return ("{\"format\":\"v1\",\"title\":\"Le été\",\"version\":3,\"inconnu\":{\"a\":null},\"stageNodes\":[{\"uuid\":\"" + uuid + "\",\"image\":"
                + (image == null ? null : "\"" + image + "\"") + ",\"audio\":\"" + audio + "\",\"okTransition\":null,\"homeTransition\":null,"
                + "\"controlSettings\":{\"wheel\":true,\"ok\":true,\"home\":false,\"pause\":false,\"autoplay\":false}}],\"actionNodes\":[]}")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static Map<String, byte[]> studioPack(String prefix) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put(prefix + "story.json", story(UUID, "a.mp3", "b.png"));
        files.put(prefix + "assets/a.mp3", blankMp3());
        files.put(prefix + "assets/b.png", png());
        return files;
    }

    private Path zip(Map<String, byte[]> files) throws IOException {
        Path file = Files.createTempFile(root, "upload", ".zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            for (Map.Entry<String, byte[]> f : files.entrySet()) {
                zip.putNextEntry(new ZipEntry(f.getKey()));
                zip.write(f.getValue());
                zip.closeEntry();
            }
        }
        return file;
    }

    /** A pack as the Lunii stores it, by file path ("ni", "rf/000/00000000"...). */
    private Map<String, byte[]> luniiPack() throws Exception {
        Path folder = StreamingPackConversion.archiveToFs(zip(studioPack("")), Files.createTempDirectory(root, "fs")).getProduced();
        Map<String, byte[]> files = new LinkedHashMap<>();
        try (Stream<Path> paths = Files.walk(folder)) {
            for (Path p : paths.filter(Files::isRegularFile).filter(p -> !p.endsWith(".cleartext")).sorted().collect(Collectors.toList())) {
                files.put(folder.relativize(p).toString().replace('\\', '/'), Files.readAllBytes(p));
            }
        }
        return files;
    }

    private static Map<String, byte[]> under(String prefix, Map<String, byte[]> files) {
        Map<String, byte[]> moved = new LinkedHashMap<>();
        files.forEach((name, content) -> moved.put(prefix + name, content));
        return moved;
    }

    private static byte[] ciphered(byte[] data) {
        byte[] block = Arrays.copyOf(data, Math.min(512, data.length));
        int[] words = XXTEACipher.btea(BytesUtils.toIntArray(block, ByteOrder.LITTLE_ENDIAN), Math.min(128, data.length / 4),
                BytesUtils.toIntArray(XXTEACipher.COMMON_KEY, ByteOrder.BIG_ENDIAN));
        byte[] result = data.clone();
        byte[] bytes = BytesUtils.toByteArray(words, ByteOrder.LITTLE_ENDIAN);
        System.arraycopy(bytes, 0, result, 0, bytes.length);
        return result;
    }

    private StoryPack read(String name) throws IOException {
        try (InputStream in = Files.newInputStream(library.resolve(name))) {
            return new ArchiveStoryPackReader().read(in);
        }
    }

    private StoryTellerException refused(Map<String, byte[]> files, String name, boolean homemade) throws IOException {
        return refused(zip(files), name, homemade);
    }

    private StoryTellerException refused(Path file, String name, boolean homemade) throws IOException {
        StoryTellerException e = assertThrows(StoryTellerException.class, () -> service.addPackFile(name, file.toString(), homemade));
        assertFalse(Files.exists(library.resolve(name)));
        assertNoLeftovers();
        return e;
    }

    private void assertNoLeftovers() throws IOException {
        try (Stream<Path> left = Files.list(root.resolve("tmp"))) {
            assertEquals(List.of(), left.collect(Collectors.toList()));
        }
    }

    // ------------------------------------------------- layout

    @Test
    @DisplayName("an ordinary archive is stored byte for byte")
    void ordinaryArchiveIsUntouched() throws IOException {
        Path file = zip(studioPack(""));
        byte[] before = Files.readAllBytes(file);
        assertTrue(service.addPackFile("p.zip", file.toString()));
        assertArrayEquals(before, Files.readAllBytes(library.resolve("p.zip")));
        assertNoLeftovers();
    }

    @Test
    @DisplayName("a story in a sub-folder is moved to the root, without what macOS adds")
    void subFolder() throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("lisez-moi.txt", new byte[]{1});
        files.putAll(studioPack("Mon pack/été/"));
        files.put("__MACOSX/Mon pack/été/._story.json", new byte[]{1});
        assertTrue(service.addPackFile("p.zip", zip(files).toString()));

        StoryPack pack = read("p.zip");
        assertEquals("Le été", pack.getEnriched().getTitle());
        assertArrayEquals(blankMp3(), pack.getStageNodes().get(0).getAudio().getRawData());
        assertEquals(1, service.packs().size());
        assertTrue(service.addConvertedFsPackFile("p.zip", true).isPresent());
        assertNoLeftovers();
    }

    @Test
    @DisplayName("what cannot be used is refused with the reason")
    void refusals() throws Exception {
        Map<String, byte[]> two = studioPack("a/");
        two.putAll(studioPack("b/"));
        assertTrue(refused(two, "deux.zip", false).getMessage().contains("2 packs"));
        assertTrue(refused(Map.of("pack1.zip", new byte[]{1}), "zips.zip", false).getMessage().contains("d'autres archives"));
        assertTrue(refused(Map.of("photo.jpg", new byte[]{1}), "photos.zip", false).getMessage().contains("ne contient pas d'histoire"));
        assertTrue(refused(Map.of("story.json", "{ cassé".getBytes(StandardCharsets.UTF_8)), "casse.zip", false).getMessage().contains("abîmé"));
        Path garbage = Files.write(root.resolve("garbage"), "pas un zip".getBytes(StandardCharsets.UTF_8));
        StoryTellerException e = refused(garbage, "texte.zip", false);
        assertEquals(Reason.INVALID_REQUEST, e.getReason());
        assertTrue(e.getMessage().contains("n'est pas un ZIP lisible"));
        Map<String, byte[]> twoLunii = under("A1B2C3D4/", luniiPack());
        twoLunii.putAll(under("A1B2C3D5/", luniiPack()));
        assertTrue(refused(twoLunii, "deux.zip", true).getMessage().contains("un ZIP par pack"));
    }

    // ------------------------------------------------- Lunii's format

    @Test
    @DisplayName("a pack in the Lunii's format is converted once confirmed, and can then be converted back and sent")
    void luniiFormat() throws Exception {
        Map<String, byte[]> files = under("11111111222243338444" + "5555AAAABBBB/", luniiPack());
        Path file = zip(files);
        StoryTellerException e = assertThrows(StoryTellerException.class, () -> service.addPackFile("Le_loup.zip", file.toString()));
        assertEquals(Reason.HOMEMADE_CONFIRMATION_REQUIRED, e.getReason());
        assertEquals(409, ApiErrors.statusOf(e.getReason()));
        assertFalse(Files.exists(library.resolve("Le_loup.zip")));

        assertTrue(service.addPackFile("Le_loup.zip", file.toString(), true));
        StoryPack pack = read("Le_loup.zip");
        assertEquals(UUID, pack.getUuid());
        assertEquals("Le loup", pack.getEnriched().getTitle());
        assertEquals(3, pack.getVersion());
        StageNode node = pack.getStageNodes().get(0);
        assertArrayEquals(files.get("111111112222433384445555AAAABBBB/sf/000/00000000"), node.getAudio().getRawData());
        assertArrayEquals(files.get("111111112222433384445555AAAABBBB/rf/000/00000000"), node.getImage().getRawData());
        assertTrue(service.isKnownHomemadePack(UUID));

        String fs = service.addConvertedFsPackFile("Le_loup.zip", true).orElseThrow().toString();
        assertArrayEquals(files.get("111111112222433384445555AAAABBBB/ni"), Files.readAllBytes(library.resolve(fs).resolve("ni")));
        assertNoLeftovers();
    }

    @Test
    @DisplayName("ciphered with the common key, exported in the clear by Lunii Qt, or at the root: read the same")
    void luniiVariants() throws Exception {
        Map<String, byte[]> clear = luniiPack();
        Map<String, byte[]> ciphered = new LinkedHashMap<>();
        clear.forEach((name, content) -> ciphered.put("A1B2C3D4/" + name, name.equals("ni") ? content : ciphered(content)));
        assertTrue(service.addPackFile("v2.zip", zip(ciphered).toString(), true));
        assertEquals("00000000-0000-4000-8000-0000a1b2c3d4", read("v2.zip").getUuid());
        assertArrayEquals(clear.get("sf/000/00000000"), read("v2.zip").getStageNodes().get(0).getAudio().getRawData());

        Map<String, byte[]> plain = new LinkedHashMap<>();
        clear.forEach((name, content) -> plain.put(name.startsWith("rf/") ? name + ".bmp" : name.startsWith("sf/") ? name + ".mp3"
                : name.matches("[lrs]i") ? name + ".plain" : name, content));
        plain.put("uuid.bin", new byte[]{0x11, 0x11, 0x11, 0x11, 0x22, 0x22, 0x43, 0x33, (byte) 0x84, 0x44, 0x55, 0x55, (byte) 0xaa, (byte) 0xaa, (byte) 0xbb, (byte) 0xbb});
        assertTrue(service.addPackFile("plain.zip", zip(plain).toString(), true));
        assertEquals(UUID, read("plain.zip").getUuid());

        assertTrue(service.addPackFile("sans-id.zip", zip(clear).toString(), true));
        assertTrue(service.addPackFile("encore.zip", zip(clear).toString(), true));
        assertEquals(read("sans-id.zip").getUuid(), read("encore.zip").getUuid());
    }

    @Test
    @DisplayName("an official pack, a V3 copy, a broken pack, or no official database: refused, even confirmed")
    void luniiRefusals() throws Exception {
        Map<String, byte[]> files = luniiPack();
        assertTrue(refused(under(OFFICIAL + "/", files), "o.zip", true).getMessage().contains("officiel"));
        assertTrue(refused(under("4CDF38C6/", files), "o.zip", true).getMessage().contains("officiel"));
        assertTrue(refused(files, OFFICIAL + ".zip", true).getMessage().contains("officiel"));

        Map<String, byte[]> v3 = new LinkedHashMap<>(files);
        v3.put("si", new byte[]{5, 4, 3, 2, 1, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16});
        assertTrue(refused(v3, "v3.zip", true).getMessage().contains("chiffré"));

        Map<String, byte[]> broken = new LinkedHashMap<>(files);
        broken.remove("sf/000/00000000");
        assertTrue(refused(broken, "b.zip", true).getMessage().contains("incomplet"));

        databaseAvailable = false;
        assertTrue(refused(files, "hors-ligne.zip", true).getMessage().contains("base des packs officiels"));
    }

    @Test
    @DisplayName("the title comes from the name of the ZIP")
    void titles() {
        assertEquals("Le loup", ArchiveImport.titleOf("Le_loup.zip"));
        assertEquals("Le loup", ArchiveImport.titleOf("Le loup.4CDF38C6.zip"));
        assertEquals("Le loup", ArchiveImport.titleOf("Le loup - " + UUID + ".ZIP"));
        assertEquals(UUID, ArchiveImport.titleOf(UUID + ".zip"));
    }

    // ------------------------------------------------- sounds and images

    @Test
    @DisplayName("a sound STUdio cannot read is converted, under a free name, and the rest is kept")
    void unsupportedSound() throws IOException {
        Map<String, byte[]> files = studioPack("");
        files.put("story.json", story(UUID, "a.m4a", "b.png"));
        files.put("assets/a.m4a", new byte[]{1, 2, 3});
        assertTrue(service.addPackFile("p.zip", zip(files).toString()));

        StageNode node = read("p.zip").getStageNodes().get(0);
        assertEquals("a-2.mp3", node.getAudio().getName());
        assertArrayEquals(converted, node.getAudio().getRawData());
        assertArrayEquals(png(), node.getImage().getRawData());
        String story = new String(service.readArchivePackEntry("p.zip", "story.json").orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(story.contains("\"inconnu\":{\"a\":null}") && story.contains("Le été"), story);
        assertFalse(service.readArchivePackEntry("p.zip", "assets/a.m4a").isPresent());
        assertNoLeftovers();
    }

    @Test
    @DisplayName("a sound whose extension lies is converted too, and an older pack is when it is sent")
    void mislabelledSoundInAnOlderPack() throws IOException {
        Map<String, byte[]> files = studioPack("");
        files.put("assets/a.mp3", "....ftypM4A ".getBytes(StandardCharsets.UTF_8));
        Files.move(zip(files), library.resolve("ancien.zip"));
        String fs = service.addConvertedFsPackFile("ancien.zip", true).orElseThrow().toString();
        assertEquals(2, commands.size());
        assertTrue(Files.size(library.resolve(fs).resolve("sf").resolve("000").resolve("00000000")) > 100);
        assertNoLeftovers();
    }

    @Test
    @DisplayName("without ffmpeg, or when it fails, the pack is refused and says what to do")
    void withoutFfmpeg() throws IOException {
        Map<String, byte[]> files = studioPack("");
        files.put("story.json", story(UUID, "a.m4a", null));
        files.put("assets/a.m4a", new byte[]{1, 2, 3});
        service = service(new MediaTranscoder(null, (command, sink, timeout, cancelled) -> {
            throw new IOException("not found");
        }));
        assertTrue(refused(files, "p.zip", false).getMessage().contains("https://ffmpeg.org"));
        service = service(new MediaTranscoder(null, (command, sink, timeout, cancelled) -> command.contains("-version") ? 0 : 1));
        assertTrue(refused(files, "p.zip", false).getMessage().contains("a.m4a"));
    }

    @Test
    @DisplayName("the real ffmpeg converts M4A, FLAC, Opus and WebP, and does not follow a playlist")
    void realFfmpeg() throws Exception {
        assumeTrue(ffmpeg("-version") == 0, "ffmpeg is not installed");
        service = service(new MediaTranscoder(null));
        for (String sound : List.of("m4a", "flac", "opus")) {
            Path source = root.resolve("s." + sound);
            assertEquals(0, ffmpeg("-f", "lavfi", "-i", "sine=duration=1", "-ar", "48000", source.toString()));
            Path image = root.resolve(sound + ".webp");
            assertEquals(0, ffmpeg("-f", "lavfi", "-i", "color=red:s=500x500", "-frames:v", "1", image.toString()));
            Map<String, byte[]> files = new LinkedHashMap<>();
            files.put("story.json", story(UUID, "s." + sound, "i.webp"));
            files.put("assets/s." + sound, Files.readAllBytes(source));
            files.put("assets/i.webp", Files.readAllBytes(image));
            assertTrue(service.addPackFile(sound + ".zip", zip(files).toString()));
            StageNode node = read(sound + ".zip").getStageNodes().get(0);
            assertEquals("s.mp3", node.getAudio().getName());
            assertEquals("i.png", node.getImage().getName());
            String fs = service.addConvertedFsPackFile(sound + ".zip", true).orElseThrow().toString();
            assertTrue(Files.size(library.resolve(fs).resolve("sf").resolve("000").resolve("00000000")) > 8000);
        }
        Map<String, byte[]> playlist = new LinkedHashMap<>();
        playlist.put("story.json", story(UUID, "s.m3u8", null));
        playlist.put("assets/s.m3u8", ("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\n" + root.resolve("s.m4a") + "\n#EXT-X-ENDLIST\n").getBytes(StandardCharsets.UTF_8));
        assertTrue(refused(playlist, "p.zip", false).getMessage().contains("s.m3u8"));
    }

    private static int ffmpeg(String... arguments) throws InterruptedException {
        List<String> command = new ArrayList<>(List.of("ffmpeg", "-loglevel", "error", "-y"));
        command.addAll(List.of(arguments));
        try {
            return new YoutubePackService.ProcessRunner(null).run(command, (line, err) -> { }, Duration.ofMinutes(1), () -> false);
        } catch (IOException e) {
            return -1;
        }
    }
}
