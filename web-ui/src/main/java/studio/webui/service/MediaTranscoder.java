/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package studio.webui.service;

import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;
import studio.driver.StoryTellerException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Turns the sounds and images STUdio cannot read (M4A, FLAC, Opus, WebP...) into MP3 and PNG, with
 * the ffmpeg already used for YouTube packs: STUdio's own copy, or the one of the PATH.
 */
public class MediaTranscoder {

    private static final Logger LOGGER = LoggerFactory.getLogger(MediaTranscoder.class);

    /**
     * What ffmpeg may read, by content. A pack comes from anywhere: playlists and other formats
     * that make ffmpeg open further files or addresses (hls, concat, dash...) are not in the list.
     */
    static final String AUDIO_FORMATS = "mov,mp4,m4a,3gp,3g2,mj2,aac,flac,ogg,wav,w64,mp3,aiff,caf,asf,matroska,webm,amr,ape,wv,ac3,eac3,au";
    static final String IMAGE_FORMATS = "webp_pipe,gif,tiff_pipe,png_pipe,jpeg_pipe,bmp_pipe,mov,mp4,m4a,3gp,3g2,mj2";

    private static final Duration TIMEOUT = Duration.ofMinutes(30);

    private final YoutubeToolsInstaller installer;
    private final YoutubePackService.CommandRunner runner;

    /** @param installer installs ffmpeg when it is missing, or null to only use what is there */
    public MediaTranscoder(YoutubeToolsInstaller installer) {
        this(installer, new YoutubePackService.ProcessRunner(null));
    }

    MediaTranscoder(YoutubeToolsInstaller installer, YoutubePackService.CommandRunner runner) {
        this.installer = installer;
        this.runner = runner;
    }

    /**
     * The ffmpeg to use.
     *
     * @throws StoryTellerException if there is none: says what to do, STUdio having started to
     *                              install it when it can
     */
    public String requireFfmpeg(String file) {
        String given = System.getProperty(YoutubePackService.FFMPEG_PROP);
        if (given == null && installer != null) {
            Path mine = installer.installed(YoutubeToolsInstaller.Tool.FFMPEG);
            if (mine != null && works(mine.toString())) {
                return mine.toString();
            }
        }
        String program = TitleVoiceService.unquote(given == null ? "ffmpeg" : given);
        if (works(program)) {
            return program;
        }
        String why = "« " + file + " » n'est pas dans un format que STUdio lit directement : il faut ffmpeg pour le convertir. ";
        if (installer != null && (installer.start(Set.of(YoutubeToolsInstaller.Tool.FFMPEG)) || installer.isRunning())) {
            throw refused(why + "STUdio l'installe en ce moment (téléchargement unique) : réessayez dans quelques minutes.");
        }
        throw refused(why + "Installez-le (https://ffmpeg.org) et ajoutez-le au PATH, puis réessayez.");
    }

    private boolean works(String program) {
        try {
            return runner.run(List.of(program, "-version"), (line, err) -> { }, Duration.ofSeconds(30), () -> false) == 0;
        } catch (IOException | RuntimeException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** {@code in} as a mono MP3 at 44.1 kHz without metadata, as the Lunii wants it. */
    public void toMp3(Path in, Path out, String name) throws IOException {
        run(name, out, command(requireFfmpeg(name), AUDIO_FORMATS, in, out,
                "-map", "0:a:0", "-vn", "-map_metadata", "-1", "-ac", "1", "-ar", "44100", "-c:a", "libmp3lame", "-b:a", "128k", "-f", "mp3"));
    }

    /** The (first) image of {@code in} as PNG. */
    public void toPng(Path in, Path out, String name) throws IOException {
        run(name, out, command(requireFfmpeg(name), IMAGE_FORMATS, in, out,
                "-map", "0:v:0", "-frames:v", "1", "-c:v", "png", "-f", "image2", "-update", "1"));
    }

    private static List<String> command(String ffmpeg, String formats, Path in, Path out, String... output) {
        List<String> command = new ArrayList<>(List.of(ffmpeg, "-hide_banner", "-nostdin", "-loglevel", "error", "-y",
                "-protocol_whitelist", "file", "-format_whitelist", formats, "-i", in.toString()));
        command.addAll(List.of(output));
        command.add(out.toString());
        return command;
    }

    private void run(String name, Path out, List<String> command) throws IOException {
        // Two threads read ffmpeg's outputs
        List<String> errors = Collections.synchronizedList(new ArrayList<>());
        int code;
        try {
            code = runner.run(command, (line, err) -> errors.add(line), TIMEOUT, () -> false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while converting " + name, e);
        }
        if (code != 0 || !Files.isRegularFile(out) || Files.size(out) == 0) {
            LOGGER.error("ffmpeg could not convert " + name + " (exit " + code + "): " + errors);
            throw refused("« " + name + " » n'a pas pu être converti : le fichier est abîmé, ou dans un format inconnu.");
        }
    }

    private static StoryTellerException refused(String message) {
        return new StoryTellerException(StoryTellerException.Reason.INVALID_REQUEST, message);
    }
}
