/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package studio.webui.api;

import io.vertx.core.Vertx;
import io.vertx.core.json.Json;
import io.vertx.core.json.JsonObject;
import io.vertx.core.logging.Logger;
import io.vertx.core.logging.LoggerFactory;
import io.vertx.ext.web.Router;
import studio.webui.service.EvergreenService;
import studio.webui.service.SelfUpdateService;

import java.util.function.BooleanSupplier;

public class EvergreenController {

    private static final Logger LOGGER = LoggerFactory.getLogger(EvergreenController.class);
    
    public static Router apiRouter(Vertx vertx, EvergreenService evergreenService) {
        return apiRouter(vertx, evergreenService, null, () -> false);
    }

    /**
     * @param selfUpdate  the one-click update, {@code null} for none
     * @param deviceBusy  whether a device operation is under way: no restart in the middle of it
     */
    public static Router apiRouter(Vertx vertx, EvergreenService evergreenService, SelfUpdateService selfUpdate,
                                   BooleanSupplier deviceBusy) {
        Router router = Router.router(vertx);

        // Unordered: the update check must not wait behind a library conversion or a device transfer
        // in the queue shared by the ordered blocking handlers of the verticle.

        // Current version
        router.get("/infos").blockingHandler(ctx -> {
            evergreenService.infos().onComplete(maybeJson -> {
                if (maybeJson.succeeded()) {
                    ctx.response()
                            .putHeader("content-type", "application/json")
                            .end(Json.encode(maybeJson.result()));
                } else {
                    LOGGER.error("Failed to get current version infos");
                    ctx.fail(500, maybeJson.cause());
                }
            });
        }, false);

        // Latest release
        router.get("/latest").blockingHandler(ctx -> {
            evergreenService.latest().onComplete(maybeJson -> {
                if (maybeJson.succeeded()) {
                    ctx.response()
                            .putHeader("content-type", "application/json")
                            .end(Json.encode(maybeJson.result()));
                } else {
                    LOGGER.error("Failed to get latest release");
                    ctx.fail(500, maybeJson.cause());
                }
            });
        }, false);

        // Announce
        router.get("/announce").blockingHandler(ctx -> {
            evergreenService.announce().setHandler(maybeJson -> {
                if (maybeJson.succeeded()) {
                    ctx.response()
                            .putHeader("content-type", "application/json")
                            .end(Json.encode(maybeJson.result()));
                } else {
                    LOGGER.error("Failed to get announce");
                    ctx.fail(500, maybeJson.cause());
                }
            });
        }, false);

        if (selfUpdate != null) {
            // Where the one-click update stands: {supported, reason, state, version, done, total, error}
            router.get("/update").handler(ctx -> json(ctx, 200, selfUpdate.status()));

            // Downloads the latest release, then STUdio restarts on it by itself
            router.post("/update").handler(ctx -> {
                if (deviceBusy.getAsBoolean()) {
                    refuse(ctx, 409, "DEVICE_BUSY", "Un transfert vers la Lunii est en cours : attendez qu'il soit fini pour mettre STUdio à jour.");
                    return;
                }
                evergreenService.infos().onComplete(infos -> {
                    if (infos.failed()) {
                        refuse(ctx, 500, "UPDATE_FAILED", "Version actuelle illisible : " + infos.cause().getMessage());
                        return;
                    }
                    evergreenService.latest().onComplete(latest -> {
                        if (latest.failed()) {
                            refuse(ctx, 502, "GITHUB_UNREACHABLE", "Impossible de joindre GitHub pour trouver la nouvelle version.");
                            return;
                        }
                        try {
                            selfUpdate.start(latest.result(), infos.result().getString("version"));
                            json(ctx, 202, selfUpdate.status());
                        } catch (IllegalStateException e) {
                            refuse(ctx, 409, "UPDATE_REFUSED", e.getMessage());
                        }
                    });
                });
            });
        }

        return router;
    }

    private static void json(io.vertx.ext.web.RoutingContext ctx, int status, JsonObject body) {
        ctx.response().setStatusCode(status)
                .putHeader("content-type", "application/json")
                .end(body.encode());
    }

    private static void refuse(io.vertx.ext.web.RoutingContext ctx, int status, String code, String message) {
        LOGGER.warn("Update refused: " + message);
        json(ctx, status, new JsonObject().put("success", false).put("error", code).put("message", message));
    }
}
