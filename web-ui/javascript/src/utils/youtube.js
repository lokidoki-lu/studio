/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/*
 * The "from YouTube" dialog, without React: the form, the request it sends, and how a job's state
 * reads. The backend checks everything again (see API.md, "Packs from YouTube").
 */

import {getTitleVoice} from "./titleAssets";

export const BITRATES = [48, 64, 96, 128];

// How the pictures of the pack look (see YoutubeImageStyle on the backend)
export const IMAGE_STYLES = ['color', 'gray', 'drawing', 'negative'];
const LOCAL_STORAGE_IMAGE_STYLE = 'youtubeImageStyle';

// The style chosen last time, or null
export function getImageStyle() {
    try {
        const value = window.localStorage.getItem(LOCAL_STORAGE_IMAGE_STYLE);
        return IMAGE_STYLES.includes(value) ? value : null;
    } catch (e) {
        return null;
    }
}

export function setImageStyle(value) {
    try {
        window.localStorage.setItem(LOCAL_STORAGE_IMAGE_STYLE, value);
    } catch (e) {
        // Not remembered: the default is used next time.
    }
}

// The picture the dialog shows for a style
export function imageStyleSampleUrl(style) {
    return '/api/youtube/image-styles/' + encodeURIComponent(IMAGE_STYLES.includes(style) ? style : 'color') + '.png';
}

// The links pasted in the text area: one per line, blank lines ignored
export function parseLinks(text) {
    return (text || '')
        .split(/\r\n|\r|\n/)
        .map(l => l.trim())
        .filter(l => l.length > 0);
}

// Same defaults as Lunii Pack, or the backend's when it gives them
export function defaultForm(tools) {
    const t = tools || {};
    const styles = Array.isArray(t.imageStyles) ? t.imageStyles.filter(s => IMAGE_STYLES.includes(s)) : IMAGE_STYLES;
    const remembered = getImageStyle();
    return {
        links: '',
        title: '',
        description: '',
        // The voice chosen in the editor when the backend offers it, as titles sound the same everywhere
        voice: (Array.isArray(t.voices) && t.voices.indexOf(getTitleVoice()) !== -1) ? getTitleVoice() : (t.defaultVoice || 'fr-FR-DeniseNeural'),
        cleanTitles: true,
        sponsorBlock: true,
        seasons: true,
        autoplayNext: false,
        pauses: true,
        minMinutes: '',
        maxMinutes: '',
        menuSize: t.defaultMenuSize !== undefined ? t.defaultMenuSize : 10,
        bitrate: t.defaultBitrate || 96,
        maxVideos: t.defaultMaxVideos || 50,
        // The last style chosen, as one makes several packs the same way
        imageStyle: (remembered && styles.includes(remembered)) ? remembered
            : (styles.includes(t.defaultImageStyle) ? t.defaultImageStyle : 'color')
    };
}

function minutes(value) {
    if (value === '' || value === null || value === undefined) {
        return 0;
    }
    const n = Number(String(value).replace(',', '.'));
    return Number.isFinite(n) && n > 0 ? Math.round(n * 60) : 0;
}

function integer(value, fallback) {
    const n = parseInt(value, 10);
    return Number.isFinite(n) ? n : fallback;
}

// What is wrong with the form, as a translation key, or null
export function formProblem(form, maxLinks) {
    const links = parseLinks(form.links);
    if (links.length === 0) {
        return 'youtubePack.problems.noLink';
    }
    if (maxLinks && links.length > maxLinks) {
        return 'youtubePack.problems.tooManyLinks';
    }
    const min = minutes(form.minMinutes);
    const max = minutes(form.maxMinutes);
    if (max > 0 && min > max) {
        return 'youtubePack.problems.durations';
    }
    return null;
}

// The body of POST /api/youtube/jobs
export function buildRequest(form) {
    const body = {
        urls: parseLinks(form.links),
        voice: form.voice || undefined,
        cleanTitles: form.cleanTitles !== false,
        sponsorBlock: form.sponsorBlock !== false,
        seasons: form.seasons !== false,
        autoplayNext: form.autoplayNext === true,
        pauses: form.pauses !== false,
        minDuration: minutes(form.minMinutes),
        maxDuration: minutes(form.maxMinutes),
        menuSize: Math.max(0, integer(form.menuSize, 10)),
        bitrate: BITRATES.includes(integer(form.bitrate, 96)) ? integer(form.bitrate, 96) : 96,
        maxVideos: Math.min(200, Math.max(1, integer(form.maxVideos, 50))),
        imageStyle: IMAGE_STYLES.includes(form.imageStyle) ? form.imageStyle : 'color'
    };
    const title = (form.title || '').trim();
    if (title) {
        body.title = title;
    }
    const description = (form.description || '').trim();
    if (description) {
        body.description = description;
    }
    return body;
}

// The body asking only to read the links, for the preview: the same settings, so that the titles are
// cleaned, filtered and arranged as the pack will have them
export function buildPreviewRequest(form) {
    return {...buildRequest(form), analyseOnly: true};
}

// The preview, as the dialog edits it, from the result of a PREVIEW job: every video kept.
// existing: the pack of the library made from the same links ({path, title}), or null
export function previewFromResult(result) {
    const videos = (result && Array.isArray(result.videos)) ? result.videos : [];
    const existing = result && result.existing && typeof result.existing.path === 'string' ? result.existing : null;
    return {
        title: (result && result.title) || '',
        existing,
        videos: videos
            .filter(v => v && typeof v.id === 'string')
            .map(v => ({
                id: v.id,
                title: v.title || v.raw || v.id,
                raw: v.raw || '',
                group: v.group || null,
                duration: Number(v.duration) || 0,
                keep: true
            }))
    };
}

// The videos the pack will hold: those kept, in the preview's order
export function keptVideos(preview) {
    return preview && Array.isArray(preview.videos) ? preview.videos.filter(v => v.keep !== false) : [];
}

// What prevents making the pack from the preview, as a translation key, or null
export function previewProblem(preview) {
    const kept = keptVideos(preview);
    if (kept.length === 0) {
        return 'youtubePack.preview.noVideo';
    }
    if (kept.some(v => !(v.title || '').trim())) {
        return 'youtubePack.preview.emptyTitle';
    }
    return null;
}

// The body of POST /api/youtube/jobs making the pack from the preview: the links are not read again
export function buildPackRequest(form, preview, replace) {
    const body = buildRequest(form);
    body.videos = keptVideos(preview).map(v => {
        const chosen = {id: v.id, title: v.title.trim().substring(0, 200)};
        if (v.group) {
            chosen.group = v.group;
        }
        if (v.duration > 0) {
            chosen.duration = v.duration;
        }
        return chosen;
    });
    if (replace) {
        body.replace = replace;
    }
    const cover = coverOf(preview);
    if (cover) {
        body.cover = cover;
    }
    return body;
}

// Largest picture accepted for the cover (the backend refuses more)
export const MAX_COVER_BYTES = 5 * 1024 * 1024;

// The cover the pack will have: {video} for a story still kept, {image} for a picture; null: the mosaic
export function coverOf(preview) {
    const cover = preview && preview.cover;
    if (!cover) {
        return null;
    }
    if (cover.video) {
        return keptVideos(preview).some(v => v.id === cover.video) ? {video: cover.video} : null;
    }
    if (typeof cover.image === 'string' && /^data:image\/(png|jpeg|jpg);base64,/.test(cover.image)) {
        return {image: cover.image};
    }
    return null;
}

// -- updating a pack made from YouTube

// The library asks the "from YouTube" dialog to open a pack for updating
export const EDIT_EVENT = 'studio:youtube-edit';

export function requestYoutubeEdit(path) {
    window.dispatchEvent(new CustomEvent(EDIT_EVENT, {detail: {path}}));
}

// The form as the pack was made: its links, title, description and settings
export function formFromSource(source, tools) {
    const base = defaultForm(tools);
    const o = (source && source.options) || {};
    const pick = (name, fallback) => o[name] !== undefined && o[name] !== null ? o[name] : fallback;
    const asMinutes = (seconds) => seconds > 0 ? String(Math.round(seconds / 6) / 10) : '';
    return {
        ...base,
        links: ((source && Array.isArray(source.urls)) ? source.urls : []).join('\n'),
        title: (source && source.title) || '',
        description: (source && source.description) || '',
        voice: pick('voice', base.voice),
        cleanTitles: pick('cleanTitles', base.cleanTitles),
        sponsorBlock: pick('sponsorBlock', base.sponsorBlock),
        seasons: pick('seasons', base.seasons),
        autoplayNext: pick('autoplayNext', base.autoplayNext),
        pauses: pick('pauses', base.pauses),
        minMinutes: asMinutes(o.minDuration),
        maxMinutes: asMinutes(o.maxDuration),
        menuSize: pick('menuSize', base.menuSize),
        bitrate: BITRATES.includes(o.bitrate) ? o.bitrate : base.bitrate,
        maxVideos: pick('maxVideos', base.maxVideos),
        imageStyle: IMAGE_STYLES.includes(o.imageStyle) ? o.imageStyle : base.imageStyle
    };
}

// The stories of the pack, as the preview shows them; inPack: already in the pack, not downloaded again.
// The videos missing from the pack (missing: why) are kept when worth asking for again
export function previewFromSource(source) {
    const listed = (source && Array.isArray(source.videos)) ? source.videos : [];
    const missing = {};
    listed.forEach(v => {
        if (v && typeof v.id === 'string' && typeof v.missing === 'string') {
            missing[v.id] = {missing: v.missing, retry: v.retry === true};
        }
    });
    const preview = previewFromResult({title: source && source.title, videos: listed});
    preview.videos = preview.videos.map(v => missing[v.id]
        ? {...v, inPack: false, missing: missing[v.id].missing, keep: missing[v.id].retry}
        : {...v, inPack: true});
    preview.cover = (source && source.cover) || null;
    return preview;
}

// New stories read from added links, after those of the preview; a video already there is not added twice
export function mergePreview(preview, result) {
    const added = previewFromResult(result).videos;
    const known = new Set(preview.videos.map(v => v.id));
    const fresh = added.filter(v => !known.has(v.id));
    return {preview: {...preview, videos: preview.videos.concat(fresh)}, added: fresh.length, duplicates: added.length - fresh.length};
}

// The links of the form with others after them, each once
export function appendLinks(links, more) {
    const all = parseLinks(links);
    parseLinks(more).forEach(l => {
        if (!all.includes(l)) {
            all.push(l);
        }
    });
    return all.join('\n');
}

// The videos a finished creation could not put in the pack: [{id, title, reason, retry, detail}]
export function missingVideos(result) {
    return result && Array.isArray(result.missing) ? result.missing.filter(m => m && typeof m.id === 'string') : [];
}

// Whether some of them are worth asking for again ("Compléter le pack")
export function canComplete(result) {
    return !!(result && typeof result.path === 'string') && missingVideos(result).some(m => m.retry === true);
}

// The thumbnail YouTube shows for a video
export function thumbnailUrl(id) {
    return 'https://i.ytimg.com/vi/' + encodeURIComponent(id) + '/mqdefault.jpg';
}

// 0:45, 12:03, 1:02:03; empty when unknown
export function formatDuration(seconds) {
    const s = Math.round(Number(seconds) || 0);
    if (s <= 0) {
        return '';
    }
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const r = String(s % 60).padStart(2, '0');
    return h > 0 ? `${h}:${String(m).padStart(2, '0')}:${r}` : `${m}:${r}`;
}

export function isPreviewJob(job) {
    return !!job && job.kind === 'PREVIEW';
}

export function isRunning(job) {
    return !!job && job.state === 'RUNNING';
}

export function isFinished(job) {
    return !!job && ['DONE', 'FAILED', 'CANCELLED'].includes(job.state);
}

// 0 to 100
export function progressPercent(job) {
    if (!job) {
        return 0;
    }
    if (job.state === 'DONE') {
        return 100;
    }
    const p = Number(job.progress);
    return Number.isFinite(p) ? Math.max(0, Math.min(100, Math.round(p * 100))) : 0;
}

// A refusal or a failure of the backend, in the language of the interface: its code when there is a
// translation for it (youtubePack.errors.<CODE>), its message (in French) otherwise
export function errorText(t, code, message) {
    const fallback = message || code || '';
    if (!code) {
        return fallback;
    }
    return t(`youtubePack.errors.${code}`, {message: fallback, defaultValue: fallback});
}

// The creation followed by this tab and not announced yet, kept across a change of view or a reload
// (sessionStorage: per tab). Any storage problem only loses the announcement.
const PENDING_KEY = 'studio.youtubePack.pending';

export function pendingJobId() {
    try {
        const store = window.sessionStorage;
        return store ? store.getItem(PENDING_KEY) : null;
    } catch (e) {
        return null;
    }
}

export function setPendingJobId(id) {
    try {
        const store = window.sessionStorage;
        if (!store) {
            return;
        }
        if (id) {
            store.setItem(PENDING_KEY, String(id));
        } else {
            store.removeItem(PENDING_KEY);
        }
    } catch (e) {
        // Private mode, quota, disabled storage: nothing to remember
    }
}

// The last lines of the job's log, newest last
export function lastLines(job, count) {
    const log = job && Array.isArray(job.log) ? job.log : [];
    return log.slice(Math.max(0, log.length - (count || 8)));
}
