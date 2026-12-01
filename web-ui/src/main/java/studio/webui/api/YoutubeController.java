/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package studio.webui.api;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import studio.webui.service.TitleVoiceService;
import studio.webui.service.YoutubeImageStyle;
import studio.webui.service.YoutubePackException;
import studio.webui.service.YoutubePackJob;
import studio.webui.service.YoutubePackRequest;
import studio.webui.service.YoutubePackService;
import studio.webui.service.YoutubeToolsInstaller;

import javax.imageio.ImageIO;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.EnumSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Packs made from YouTube links: {@code /api/youtube}. See API.md. */
public class YoutubeController {

    private static final Logger LOGGER = LoggerFactory.getLogger(YoutubeController.class);

    public static Router apiRouter(Vertx vertx, YoutubePackService service) {
        Router router = Router.router(vertx);

        // Whether yt-dlp and ffmpeg are there; probing starts processes, hence blocking
        router.get("/tools").blockingHandler(ctx -> {
            boolean refresh = "true".equalsIgnoreCase(ctx.request().getParam("refresh"));
            YoutubePackService.Tools tools = service.tools(refresh);
            json(ctx, 200, tools.toJson()
                    .put("install", service.installStatus(tools))
                    .put("voices", new JsonArray(TitleVoiceService.SUGGESTED_VOICES))
                    .put("defaultVoice", TitleVoiceService.defaultVoice())
                    .put("bitrates", new JsonArray().add(48).add(64).add(96).add(128))
                    .put("defaultBitrate", YoutubePackRequest.DEFAULT_BITRATE)
                    .put("defaultMenuSize", YoutubePackRequest.DEFAULT_MENU_SIZE)
                    .put("defaultMaxVideos", YoutubePackRequest.DEFAULT_MAX_VIDEOS)
                    .put("maxLinks", YoutubePackRequest.MAX_LINKS)
                    .put("imageStyles", imageStyles())
                    .put("defaultImageStyle", YoutubeImageStyle.DEFAULT.id));
        }, false);

        // STUdio downloads yt-dlp, ffmpeg and Deno itself (into ~/.studio/tools), in the background.
        // Body: {"tools": ["ytDlp", "ffmpeg", "deno"]}, or nothing for all the missing ones.
        router.post("/tools/install").blockingHandler(ctx -> handle(ctx, () -> {
            Set<YoutubeToolsInstaller.Tool> wanted = EnumSet.noneOf(YoutubeToolsInstaller.Tool.class);
            JsonObject body = null;
            try {
                // No body: all the missing tools
                if (ctx.getBody() != null && ctx.getBody().length() > 0) {
                    body = ctx.getBodyAsJson();
                }
            } catch (DecodeException | ClassCastException e) {
                throw new YoutubePackException(YoutubePackException.Code.INVALID_REQUEST, "Le corps de la requ\u00eate n'est pas un objet JSON");
            }
            JsonArray names = body == null ? null : body.getJsonArray("tools");
            if (names != null) {
                for (Object n : names) {
                    YoutubeToolsInstaller.Tool tool = n instanceof String ? YoutubeToolsInstaller.Tool.fromId((String) n) : null;
                    if (tool == null) {
                        throw new YoutubePackException(YoutubePackException.Code.INVALID_REQUEST, "Outil inconnu : " + n);
                    }
                    wanted.add(tool);
                }
            }
            json(ctx, 202, service.install(wanted));
        }), false);

        router.get("/tools/install").blockingHandler(ctx -> handle(ctx, () ->
                json(ctx, 200, service.installStatus(service.tools(false)))), false);

        router.post("/tools/install/cancel").blockingHandler(ctx -> handle(ctx, () ->
                json(ctx, 200, service.cancelInstall())), false);

        // A sample picture in a style, for the dialog's preview. Drawn once per style.
        router.get("/image-styles/:style").blockingHandler(ctx -> {
            String name = ctx.pathParam("style");
            Optional<YoutubeImageStyle> style = YoutubeImageStyle.fromId(name == null ? null : name.replaceFirst("\\.png$", ""));
            if (style.isEmpty()) {
                json(ctx, 404, new JsonObject().put("success", false).put("error", "NOT_FOUND")
                        .put("message", "Style d'image inconnu"));
                return;
            }
            byte[] png;
            try {
                png = SAMPLES.computeIfAbsent(style.get(), YoutubeController::sample);
            } catch (UncheckedIOException e) {
                LOGGER.warn("Image style sample failed: " + e.getMessage());
                json(ctx, 500, new JsonObject().put("success", false).put("error", "INTERNAL")
                        .put("message", "Aper\u00e7u indisponible"));
                return;
            }
            ctx.response().putHeader("content-type", "image/png")
                    // Not kept by the browser: a new version of STUdio may draw them differently
                    .putHeader("cache-control", "no-cache")
                    .end(Buffer.buffer(png));
        }, false);

        // What a pack made from YouTube was made from, to update it: ?path=<library file>
        router.get("/source").blockingHandler(ctx -> handle(ctx, () ->
                json(ctx, 200, service.source(ctx.request().getParam("path")))), false);

        // Start a creation
        router.post("/jobs").blockingHandler(ctx -> handle(ctx, () -> {
            JsonObject body;
            try {
                body = ctx.getBodyAsJson();
            } catch (DecodeException | ClassCastException e) {
                throw new YoutubePackException(YoutubePackException.Code.INVALID_REQUEST, "Le corps de la requ\u00eate n'est pas un objet JSON");
            }
            YoutubePackJob job = service.start(YoutubePackRequest.fromJson(body));
            json(ctx, 202, job.toJson());
        }), false);

        // The running creation, or the last one: the dialog finds it again after being closed.
        // Blocking handlers: they take the service lock, which the event loop must never wait for
        // (the tools are probed outside of it).
        // No creation yet is the usual answer, asked each time the library is shown: 204, not an
        // error (a 404 here filled the browser console)
        router.get("/jobs/current").blockingHandler(ctx -> handle(ctx, () -> {
            Optional<YoutubePackJob> current = service.current();
            if (current.isPresent()) {
                json(ctx, 200, current.get().toJson());
            } else {
                ctx.response().setStatusCode(204).end();
            }
        }), false);

        router.get("/jobs/:id").blockingHandler(ctx -> handle(ctx, () -> {
            String id = ctx.pathParam("id");
            json(ctx, 200, service.job(id).orElseThrow(() -> new YoutubePackException(YoutubePackException.Code.NOT_FOUND,
                    "Cr\u00e9ation inconnue : " + id)).toJson());
        }), false);

        router.post("/jobs/:id/cancel").blockingHandler(ctx -> handle(ctx, () -> json(ctx, 200, service.cancel(ctx.pathParam("id")).toJson())), false);

        return router;
    }

    private static final Map<YoutubeImageStyle, byte[]> SAMPLES = new ConcurrentHashMap<>();

    private static JsonArray imageStyles() {
        JsonArray styles = new JsonArray();
        for (YoutubeImageStyle s : YoutubeImageStyle.values()) {
            styles.add(s.id);
        }
        return styles;
    }

    private static byte[] sample(YoutubeImageStyle style) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!ImageIO.write(style.sample("Titre de l'histoire"), "png", out)) {
                throw new IOException("No PNG writer");
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void handle(RoutingContext ctx, Runnable action) {
        try {
            action.run();
        } catch (YoutubePackException e) {
            // "No creation yet" is the usual answer when the dialog opens: not worth a warning
            if (e.getCode() == YoutubePackException.Code.NOT_FOUND) {
                LOGGER.debug("YouTube pack request: " + e.getMessage());
            } else {
                LOGGER.warn("YouTube pack request refused: " + e.getMessage());
            }
            json(ctx, e.getCode().status, new JsonObject()
                    .put("success", false)
                    .put("error", e.getCode().name())
                    .put("message", e.getMessage()));
        }
    }

    private static void json(RoutingContext ctx, int status, JsonObject body) {
        if (ctx.response().ended()) {
            return;
        }
        ctx.response()
                .setStatusCode(status)
                .putHeader("content-type", "application/json")
                .end(Json.encode(body));
    }
}
