/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import {apiFetch, handleJsonOrError} from "../utils/fetch";

/*
 * Packs made from YouTube links (see API.md, "Packs from YouTube"). The creation runs in the
 * backend; the dialog starts it, then polls its state.
 */

// {ready, ytDlp, ytDlpVersion, ffmpeg, jsRuntime, message, install, voices, defaultVoice, bitrates, ...}
export const fetchYoutubeTools = (refresh) => {
    return apiFetch('/api/youtube/tools' + (refresh ? '?refresh=true' : ''))
        .then(handleJsonOrError);
};

// STUdio downloads yt-dlp, ffmpeg and Deno itself: all the missing ones, or the given ones
// ("ytDlp", "ffmpeg", "deno"). Answers the state of the installation, which runs in the backend.
export const installYoutubeTools = (tools) => {
    return apiFetch('/api/youtube/tools/install', {
        method: "POST",
        headers: {"Content-Type": "application/json"},
        body: JSON.stringify(tools ? {tools} : {})
    })
        .then(handleJsonOrError);
};

// {running, step, done, total, installed, queued, error, directory, available}
export const fetchYoutubeToolsInstall = () => {
    return apiFetch('/api/youtube/tools/install')
        .then(handleJsonOrError);
};

export const cancelYoutubeToolsInstall = () => {
    return apiFetch('/api/youtube/tools/install/cancel', {
        method: "POST",
        headers: {"Content-Type": "application/json"},
        body: "{}"
    })
        .then(handleJsonOrError);
};

export const startYoutubePack = (body) => {
    return apiFetch('/api/youtube/jobs', {
        method: "POST",
        headers: {"Content-Type": "application/json"},
        body: JSON.stringify(body)
    })
        .then(handleJsonOrError);
};

export const fetchYoutubeJob = (id) => {
    return apiFetch('/api/youtube/jobs/' + encodeURIComponent(id))
        .then(handleJsonOrError);
};

// The running creation or the last one, or null when there has been none
export const fetchCurrentYoutubeJob = () => {
    return apiFetch('/api/youtube/jobs/current')
        // 204: no creation yet (404 from an older server)
        .then(response => response.status === 204 || response.status === 404 ? null : handleJsonOrError(response));
};

export const cancelYoutubePack = (id) => {
    return apiFetch('/api/youtube/jobs/' + encodeURIComponent(id) + '/cancel', {
        method: "POST",
        headers: {"Content-Type": "application/json"},
        body: "{}"
    })
        .then(handleJsonOrError);
};

// What a pack made from YouTube was made from, to update it: {path, version, title, description,
// urls, options, videos: [{id, title, group, duration}]}
export const fetchYoutubeSource = (path) => {
    return apiFetch('/api/youtube/source?path=' + encodeURIComponent(path))
        .then(handleJsonOrError);
};
