/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/*
 * The "from YouTube" button, rendered in jsdom with fake timers and the YouTube services replaced:
 * how it follows a creation, and what it does when the creation ends while it is not shown, when
 * the backend stops answering, or when two checks of the tools cross.
 */

import React from 'react';
import ReactDOM from 'react-dom';
import {act} from 'react-dom/test-utils';
import {toast} from 'react-toastify';

import {YoutubePack, MAX_POLL_FAILURES} from './YoutubePack';
import {fetchYoutubeTools, fetchYoutubeJob, fetchCurrentYoutubeJob, startYoutubePack, fetchYoutubeSource,
    installYoutubeTools, fetchYoutubeToolsInstall} from '../services/youtube';
import {requestYoutubeEdit} from '../utils/youtube';
import {speakTitle} from '../utils/titleAssets';

jest.mock('react-toastify', () => ({toast: {success: jest.fn(), error: jest.fn(), info: jest.fn(), warning: jest.fn()}}));
jest.mock('../actions', () => ({actionRefreshLibrary: () => ({type: 'TEST'})}));
jest.mock('../services/youtube', () => ({
    fetchYoutubeTools: jest.fn(),
    installYoutubeTools: jest.fn(),
    fetchYoutubeToolsInstall: jest.fn(),
    cancelYoutubeToolsInstall: jest.fn(),
    startYoutubePack: jest.fn(),
    fetchYoutubeJob: jest.fn(),
    fetchCurrentYoutubeJob: jest.fn(),
    cancelYoutubePack: jest.fn(),
    fetchYoutubeSource: jest.fn()
}));
jest.mock('../utils/titleAssets', () => ({
    ...jest.requireActual('../utils/titleAssets'),
    speakTitle: jest.fn()
}));

const t = (key, values) => (values && values.defaultValue !== undefined && !KNOWN.includes(key))
    ? values.defaultValue
    : (values ? `${key} ${JSON.stringify(values)}` : key);
// The translations the tests pretend to have
const KNOWN = ['youtubePack.errors.BUSY'];

const running = (id = 'job-1') => ({id, state: 'RUNNING', step: 'DOWNLOADING', progress: 0.5, current: 1, total: 2, log: []});
const done = (id = 'job-1') => ({id, state: 'DONE', step: 'FINISHED', progress: 1, log: [], result: {title: 'Pack', stories: 2}});

let container;

beforeEach(() => {
    jest.useFakeTimers();
    container = document.createElement('div');
    document.body.appendChild(container);
    window.sessionStorage.clear();
    jest.spyOn(console, 'error').mockImplementation(() => {});
    toast.success.mockClear();
    toast.error.mockClear();
    fetchYoutubeTools.mockReset();
    fetchYoutubeJob.mockReset();
    fetchCurrentYoutubeJob.mockReset();
    startYoutubePack.mockReset();
    fetchYoutubeSource.mockReset();
    installYoutubeTools.mockReset();
    fetchYoutubeToolsInstall.mockReset();
    speakTitle.mockReset();
});

afterEach(() => {
    ReactDOM.unmountComponentAtNode(container);
    container.remove();
    console.error.mockRestore();
    jest.useRealTimers();
});

const flush = () => act(async () => {
    for (let i = 0; i < 5; i++) {
        await Promise.resolve();
    }
});

async function tick() {
    act(() => { jest.advanceTimersByTime(1000); });
    await flush();
}

async function mount(props = {}) {
    const refreshLibrary = jest.fn();
    let ref;
    act(() => {
        ReactDOM.render(<YoutubePack t={t} refreshLibrary={refreshLibrary} ref={r => { ref = r; }} {...props}/>, container);
    });
    await flush();
    return {refreshLibrary, component: () => ref};
}

describe('YouTube button', () => {

    it('stops following the creation once it is gone, without touching its state', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(running());
        let answer;
        fetchYoutubeJob.mockImplementation(() => new Promise(resolve => { answer = resolve; }));
        await mount();
        await tick();
        expect(fetchYoutubeJob).toHaveBeenCalledTimes(1);

        act(() => { ReactDOM.unmountComponentAtNode(container); });
        answer(running());
        await flush();
        act(() => { jest.advanceTimersByTime(10000); });
        await flush();

        expect(fetchYoutubeJob).toHaveBeenCalledTimes(1);
        expect(console.error).not.toHaveBeenCalledWith(expect.stringContaining('unmounted component'), expect.anything(), expect.anything());
    });

    it('announces a creation that ended while the button was not shown, once', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(running());
        fetchYoutubeJob.mockResolvedValue(running());
        await mount();
        await tick();
        act(() => { ReactDOM.unmountComponentAtNode(container); });

        fetchCurrentYoutubeJob.mockResolvedValue(done());
        const first = await mount();
        expect(first.refreshLibrary).toHaveBeenCalledTimes(1);
        expect(toast.success).toHaveBeenCalledTimes(1);

        act(() => { ReactDOM.unmountComponentAtNode(container); });
        const second = await mount();
        expect(second.refreshLibrary).not.toHaveBeenCalled();
        expect(toast.success).toHaveBeenCalledTimes(1);
    });

    it('does not announce an old creation this tab did not follow', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(done('old'));
        const {refreshLibrary} = await mount();
        expect(refreshLibrary).not.toHaveBeenCalled();
        expect(toast.success).not.toHaveBeenCalled();
    });

    it('gives up after successive network failures, and says so', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(running());
        fetchYoutubeJob.mockRejectedValue(new TypeError('Failed to fetch'));
        const {component} = await mount();
        for (let i = 0; i < MAX_POLL_FAILURES + 3; i++) {
            await tick();
        }
        expect(fetchYoutubeJob).toHaveBeenCalledTimes(MAX_POLL_FAILURES);
        expect(component().state.job).toBeNull();
        expect(toast.error).toHaveBeenCalledWith('youtubePack.toasts.unreachable', expect.anything());
    });

    it('keeps following after a failure followed by an answer', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(running());
        let calls = 0;
        fetchYoutubeJob.mockImplementation(() => (++calls % (MAX_POLL_FAILURES - 1) === 0)
            ? Promise.resolve(running()) : Promise.reject(new TypeError('Failed to fetch')));
        const {component} = await mount();
        for (let i = 0; i < MAX_POLL_FAILURES * 2; i++) {
            await tick();
        }
        expect(component().state.job).not.toBeNull();
        expect(toast.error).not.toHaveBeenCalled();
    });

    it('says the creation was interrupted when the backend no longer knows it', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(running());
        fetchYoutubeJob.mockRejectedValue(Object.assign(new Error('gone'), {status: 404}));
        const {component} = await mount();
        await tick();
        expect(component().state.job).toBeNull();
        expect(toast.error).toHaveBeenCalledWith('youtubePack.toasts.interrupted', expect.anything());
        await tick();
        expect(fetchYoutubeJob).toHaveBeenCalledTimes(1);
    });

    it('shows only the answer to the last check of the tools', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(null);
        const answers = [];
        fetchYoutubeTools.mockImplementation(() => new Promise(resolve => answers.push(resolve)));
        const {component} = await mount();
        act(() => { component().checkTools(false); });
        act(() => { component().checkTools(true); });
        answers[1]({ready: true, maxLinks: 20});
        await flush();
        answers[0]({ready: false});
        await flush();
        expect(component().state.tools).toEqual({ready: true, maxLinks: 20});
        expect(component().state.checking).toBe(false);
    });

    it('offers to check again when the check of the tools failed', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(null);
        fetchYoutubeTools.mockRejectedValue(new Error('STUdio ne répond pas'));
        await mount();
        act(() => { container.querySelector('.youtube-pack-button').click(); });
        await flush();
        const recheck = Array.from(container.querySelectorAll('.youtube-pack-error button'))
            .find(b => b.textContent === 'youtubePack.recheck');
        expect(recheck).toBeDefined();
        fetchYoutubeTools.mockResolvedValue({ready: true});
        act(() => { recheck.click(); });
        await flush();
        expect(fetchYoutubeTools).toHaveBeenLastCalledWith(true);
        expect(container.querySelector('.youtube-pack-error')).toBeNull();
    });

    it('previews the chosen picture style and remembers it', async () => {
        window.localStorage.clear();
        fetchCurrentYoutubeJob.mockResolvedValue(null);
        fetchYoutubeTools.mockResolvedValue({ready: true, jsRuntime: true, imageStyles: ['color', 'gray', 'drawing', 'negative']});
        await mount();
        act(() => { container.querySelector('.youtube-pack-button').click(); });
        await flush();
        const select = document.getElementById('youtube-pack-image-style');
        const preview = () => document.querySelector('.youtube-pack-image-style img').getAttribute('src');
        expect(select.value).toBe('color');
        expect(preview()).toBe('/api/youtube/image-styles/color.png');
        expect(Array.from(select.options).map(o => o.textContent)).toContain('youtubePack.imageStyles.drawing');
        act(() => {
            select.value = 'drawing';
            select.dispatchEvent(new Event('change', {bubbles: true}));
        });
        expect(preview()).toBe('/api/youtube/image-styles/drawing.png');
        expect(window.localStorage.getItem('youtubeImageStyle')).toBe('drawing');
        window.localStorage.clear();
    });

    it('translates the refusals it knows, and shows the message of the others', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(null);
        const {component} = await mount();
        expect(component().errorOf(Object.assign(new Error('Un pack est déjà en cours'), {code: 'BUSY'})))
            .toContain('youtubePack.errors.BUSY');
        expect(component().errorOf(Object.assign(new Error('lien invalide'), {code: 'INVALID_REQUEST'})))
            .toBe('lien invalide');
    });

    it('shows the stories found before making the pack, with titles to correct and to listen to', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(null);
        fetchYoutubeTools.mockResolvedValue({ready: true, jsRuntime: true, voices: ['fr-FR-DeniseNeural'], maxLinks: 20});
        const {component} = await mount();
        act(() => { container.querySelector('.youtube-pack-button').click(); });
        await flush();
        const type = (element, value) => act(() => {
            const proto = element.tagName === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
            Object.getOwnPropertyDescriptor(proto, 'value').set.call(element, value);
            element.dispatchEvent(new Event('input', {bubbles: true}));
        });
        type(document.getElementById('youtube-pack-links'), 'https://youtu.be/aaaaaaaaaa1');
        const button = (label) => Array.from(document.querySelectorAll('.modal-footer button')).find(b => b.textContent.startsWith(label));

        // 1) The links are read only: nothing is made yet
        startYoutubePack.mockResolvedValue({id: 'p1', kind: 'PREVIEW', state: 'RUNNING', step: 'ANALYSING', progress: 0, log: []});
        act(() => { button('youtubePack.preview.analyse').click(); });
        await flush();
        expect(startYoutubePack.mock.calls[0][0]).toMatchObject({urls: ['https://youtu.be/aaaaaaaaaa1'], analyseOnly: true});
        fetchYoutubeJob.mockResolvedValue({id: 'p1', kind: 'PREVIEW', state: 'DONE', step: 'FINISHED', progress: 1, log: [],
            result: {kind: 'preview', title: 'Les Dalton', videos: [
                {id: 'aaaaaaaaaa1', title: 'Le magot', raw: 'Les Dalton - Le magot [HD]', group: null, duration: 610},
                {id: 'aaaaaaaaaa2', title: 'Le toutou', raw: 'Les Dalton - Le toutou', group: null, duration: 65}
            ]}});
        await tick();
        // A preview is not a creation to announce after a reload
        expect(window.sessionStorage.getItem('studio.youtubePack.pending')).toBeNull();

        // 2) The preview: the pack title suggested, each story with its thumbnail and duration
        expect(document.getElementById('youtube-pack-title').value).toBe('Les Dalton');
        const rows = () => Array.from(document.querySelectorAll('.youtube-pack-preview-table tbody tr'));
        expect(rows()).toHaveLength(2);
        expect(rows()[0].querySelector('img').getAttribute('src')).toBe('https://i.ytimg.com/vi/aaaaaaaaaa1/mqdefault.jpg');
        expect(rows()[0].querySelector('td.youtube-pack-duration').textContent).toBe('10:10');
        expect(rows()[0].querySelector('.youtube-pack-raw').textContent).toBe('Les Dalton - Le magot [HD]');

        // A title corrected, then listened to with the voice of the pack
        type(rows()[0].querySelector('input'), 'Le magot des Dalton');
        const play = jest.fn().mockResolvedValue(undefined);
        const savedAudio = window.Audio;
        window.Audio = jest.fn().mockImplementation(() => ({play, pause: jest.fn()}));
        speakTitle.mockResolvedValue({dataUrl: 'data:audio/wav;base64,AAAA'});
        act(() => { rows()[0].querySelector('.youtube-pack-listen').click(); });
        await flush();
        expect(speakTitle).toHaveBeenCalledWith('Le magot des Dalton', 'fr-FR-DeniseNeural', '');
        expect(play).toHaveBeenCalled();
        expect(component().state.speaking).toBe('aaaaaaaaaa1');

        // The second story left out
        const remove = Array.from(rows()[1].querySelectorAll('button')).find(b => b.title === 'youtubePack.preview.remove');
        act(() => { remove.click(); });
        expect(rows()[1].className).toBe('removed');

        // 3) The pack is made from what the preview kept
        startYoutubePack.mockResolvedValue(running('j2'));
        fetchYoutubeJob.mockResolvedValue(running('j2'));
        act(() => { button('youtubePack.preview.create').click(); });
        await flush();
        const body = startYoutubePack.mock.calls[1][0];
        expect(body.analyseOnly).toBeUndefined();
        expect(body.title).toBe('Les Dalton');
        expect(body.videos).toEqual([{id: 'aaaaaaaaaa1', title: 'Le magot des Dalton', duration: 610}]);
        expect(component().state.job.id).toBe('j2');
        expect(component().state.speaking).toBeNull();
        window.Audio = savedAudio;
    });

    it('updates a pack made from YouTube: its stories, then links added, then the same file', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(null);
        fetchYoutubeTools.mockResolvedValue({ready: true, jsRuntime: true, voices: ['fr-FR-DeniseNeural'], maxLinks: 20});
        fetchYoutubeSource.mockResolvedValue({path: 'Mes Dalton.zip', version: 2, title: 'Mes Dalton', description: 'Le soir',
            urls: ['https://www.youtube.com/playlist?list=PL1'], options: {bitrate: 64, imageStyle: 'drawing', sponsorBlock: false},
            videos: [{id: 'aaaaaaaaaa1', title: 'Le magot', group: null, duration: 600}]});
        const {component} = await mount();
        act(() => { requestYoutubeEdit('Mes Dalton.zip'); });
        await flush();
        expect(fetchYoutubeSource).toHaveBeenCalledWith('Mes Dalton.zip');
        expect(component().state.editing).toEqual({path: 'Mes Dalton.zip', version: 2});
        expect(component().state.form).toMatchObject({title: 'Mes Dalton', description: 'Le soir', bitrate: 64,
            imageStyle: 'drawing', sponsorBlock: false, links: 'https://www.youtube.com/playlist?list=PL1'});
        const rows = () => Array.from(document.querySelectorAll('.youtube-pack-preview-table tbody tr'));
        expect(rows()).toHaveLength(1);
        expect(document.querySelector('.youtube-pack-editing').textContent).toContain('Mes Dalton.zip');

        // Links added: their stories come after, a video already there is not added twice
        const more = document.getElementById('youtube-pack-more');
        act(() => {
            Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set.call(more, 'https://youtu.be/bbbbbbbbbb1');
            more.dispatchEvent(new Event('input', {bubbles: true}));
        });
        startYoutubePack.mockResolvedValue({id: 'p2', kind: 'PREVIEW', state: 'RUNNING', step: 'ANALYSING', progress: 0, log: []});
        const add = Array.from(document.querySelectorAll('.youtube-pack-add button'))[0];
        act(() => { add.click(); });
        await flush();
        expect(startYoutubePack.mock.calls[0][0]).toMatchObject({urls: ['https://youtu.be/bbbbbbbbbb1'], analyseOnly: true, bitrate: 64});
        fetchYoutubeJob.mockResolvedValue({id: 'p2', kind: 'PREVIEW', state: 'DONE', step: 'FINISHED', progress: 1, log: [],
            result: {kind: 'preview', title: 'X', videos: [
                {id: 'aaaaaaaaaa1', title: 'Le magot', duration: 600},
                {id: 'bbbbbbbbbb1', title: 'Le nouveau', duration: 300}
            ]}});
        await tick();
        expect(rows()).toHaveLength(2);
        expect(rows()[1].querySelector('.youtube-pack-new')).not.toBeNull();
        expect(rows()[0].querySelector('.youtube-pack-new')).toBeNull();
        // The pack title is kept, the links are those of the pack and the added ones
        expect(component().state.form.title).toBe('Mes Dalton');
        expect(component().state.form.links).toBe('https://www.youtube.com/playlist?list=PL1\nhttps://youtu.be/bbbbbbbbbb1');

        // Updated in place
        startYoutubePack.mockResolvedValue(running('j3'));
        fetchYoutubeJob.mockResolvedValue(running('j3'));
        const update = Array.from(document.querySelectorAll('.modal-footer button')).find(b => b.textContent.startsWith('youtubePack.edit.update'));
        act(() => { update.click(); });
        await flush();
        const body = startYoutubePack.mock.calls[1][0];
        expect(body.replace).toBe('Mes Dalton.zip');
        expect(body.urls).toEqual(['https://www.youtube.com/playlist?list=PL1', 'https://youtu.be/bbbbbbbbbb1']);
        expect(body.videos).toEqual([{id: 'aaaaaaaaaa1', title: 'Le magot', duration: 600}, {id: 'bbbbbbbbbb1', title: 'Le nouveau', duration: 300}]);
    });

    it('lists the videos left out, and completes the pack with those worth asking again', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(running('j4'));
        fetchYoutubeTools.mockResolvedValue({ready: true, jsRuntime: true, voices: ['fr-FR-DeniseNeural'], maxLinks: 20});
        fetchYoutubeJob.mockResolvedValue({id: 'j4', state: 'DONE', step: 'FINISHED', progress: 1, log: [],
            result: {path: 'Bloquee.zip', title: 'Bloquée', stories: 1, blocked: true, missing: [
                {id: 'aaaaaaaaaa2', title: 'Deux', reason: 'BLOCKED', retry: true},
                {id: 'aaaaaaaaaa3', title: 'Trois', reason: 'UNAVAILABLE', retry: false, detail: 'Private video'}
            ]}});
        const {component} = await mount();
        act(() => { container.querySelector('.youtube-pack-button').click(); });
        await flush();
        await tick();
        const items = Array.from(document.querySelectorAll('.youtube-pack-missing li'));
        // (the test translation gives the default value: the reason's code)
        expect(items.map(li => li.textContent)).toEqual(['Deux (BLOCKED)', 'Trois (UNAVAILABLE)']);
        expect(items[1].title).toBe('Private video');

        // The pack opened for updating: the missing video worth it is kept, the other left out
        fetchYoutubeSource.mockResolvedValue({path: 'Bloquee.zip', version: 1, title: 'Bloquée', urls: ['PL'], options: {},
            videos: [{id: 'aaaaaaaaaa1', title: 'Un'}, {id: 'aaaaaaaaaa2', title: 'Deux', missing: 'BLOCKED', retry: true},
                {id: 'aaaaaaaaaa3', title: 'Trois', missing: 'UNAVAILABLE', retry: false}]});
        act(() => { document.querySelector('.youtube-pack-complete').click(); });
        await flush();
        expect(fetchYoutubeSource).toHaveBeenCalledWith('Bloquee.zip');
        expect(component().state.editing).toEqual({path: 'Bloquee.zip', version: 1});
        const rows = Array.from(document.querySelectorAll('.youtube-pack-preview-table tbody tr'));
        expect(rows.map(r => r.className)).toEqual(['', '', 'removed']);
        expect(rows[1].querySelector('.youtube-pack-new.missing')).not.toBeNull();
    });

    it('offers to update the pack already made from the same links', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(null);
        fetchYoutubeTools.mockResolvedValue({ready: true, jsRuntime: true, voices: ['fr-FR-DeniseNeural'], maxLinks: 20});
        const {component} = await mount();
        act(() => { container.querySelector('.youtube-pack-button').click(); });
        await flush();
        startYoutubePack.mockResolvedValue({id: 'p5', kind: 'PREVIEW', state: 'RUNNING', step: 'ANALYSING', progress: 0, log: []});
        act(() => { component().submit({urls: ['PL'], analyseOnly: true}); });
        await flush();
        fetchYoutubeJob.mockResolvedValue({id: 'p5', kind: 'PREVIEW', state: 'DONE', step: 'FINISHED', progress: 1, log: [],
            result: {kind: 'preview', title: 'Doublon', videos: [{id: 'aaaaaaaaaa1', title: 'Un'}],
                existing: {path: 'Doublon.zip', title: 'Doublon'}}});
        await tick();
        const notice = document.querySelector('.youtube-pack-existing');
        expect(notice.textContent).toContain('Doublon.zip');
        fetchYoutubeSource.mockResolvedValue({path: 'Doublon.zip', version: 1, title: 'Doublon', urls: ['PL'], options: {},
            videos: [{id: 'aaaaaaaaaa1', title: 'Un'}]});
        act(() => { notice.querySelector('button').click(); });
        await flush();
        expect(fetchYoutubeSource).toHaveBeenCalledWith('Doublon.zip');
        expect(component().state.editing).toEqual({path: 'Doublon.zip', version: 1});
        expect(document.querySelector('.youtube-pack-existing')).toBeNull();
    });

    it('says so when a pack cannot be opened for editing', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(null);
        fetchYoutubeTools.mockResolvedValue({ready: true});
        fetchYoutubeSource.mockRejectedValue(Object.assign(new Error('pas un pack YouTube'), {code: 'NOT_FOUND'}));
        const {component} = await mount();
        act(() => { requestYoutubeEdit('autre.zip'); });
        await flush();
        expect(component().state.open).toBe(false);
        expect(component().state.editing).toBeNull();
        expect(toast.error).toHaveBeenCalledWith(expect.stringContaining('youtubePack.edit.failed'), expect.anything());
    });

    it('keeps the preview when adding links is refused because another job runs', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(null);
        fetchYoutubeTools.mockResolvedValue({ready: true, maxLinks: 20});
        fetchYoutubeSource.mockResolvedValue({path: 'Mes Dalton.zip', version: 1, title: 'Mes Dalton', urls: ['PL1'], options: {},
            videos: [{id: 'aaaaaaaaaa1', title: 'Le magot', duration: 600}]});
        const {component} = await mount();
        act(() => { requestYoutubeEdit('Mes Dalton.zip'); });
        await flush();
        startYoutubePack.mockRejectedValue(Object.assign(new Error('Un pack est déjà en cours de création'), {code: 'BUSY'}));
        act(() => { component().setState({moreLinks: 'https://youtu.be/bbbbbbbbbb1'}); });
        act(() => { component().onAddLinks(); });
        await flush();
        expect(component().merging).toBe(false);
        expect(component().state.preview.videos.map(v => v.id)).toEqual(['aaaaaaaaaa1']);
        // The other tab's job is not followed: its result would replace the preview being edited
        expect(fetchCurrentYoutubeJob).toHaveBeenCalledTimes(1);
        expect(component().state.startError).toContain('youtubePack.errors.BUSY');
    });

    it('installs the missing tools itself when the dialog opens, and shows how it goes', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(null);
        const missing = {ready: false, ytDlp: false, ffmpeg: false, install: {running: false, available: ['ytDlp', 'ffmpeg', 'deno']}};
        fetchYoutubeTools.mockResolvedValue(missing);
        installYoutubeTools.mockResolvedValue({running: true, step: 'ytDlp', done: 0, total: -1});
        fetchYoutubeToolsInstall.mockResolvedValue({running: true, step: 'ffmpeg', done: 100 * 1024 * 1024, total: 200 * 1024 * 1024});
        const {component} = await mount();
        act(() => { container.querySelector('.youtube-pack-button').click(); });
        await flush();
        expect(installYoutubeTools).toHaveBeenCalledWith(null);
        await tick();
        const install = container.querySelector('.youtube-pack-install');
        expect(install.textContent).toContain('youtubePack.install.running {"tool":"ffmpeg"}');
        expect(install.querySelector('[role="progressbar"]').getAttribute('aria-valuenow')).toBe('50');

        fetchYoutubeToolsInstall.mockResolvedValue({running: false, installed: ['ytDlp', 'ffmpeg', 'deno'], error: null});
        fetchYoutubeTools.mockResolvedValue({ready: true, jsRuntime: true, install: {running: false, available: []}});
        await tick();
        expect(fetchYoutubeTools).toHaveBeenLastCalledWith(true);
        expect(toast.success).toHaveBeenCalledWith('youtubePack.install.done');
        expect(container.querySelector('.youtube-pack-install')).toBeNull();
        expect(component().state.tools.ready).toBe(true);
    });

    it('says why the installation failed, offers to try again, and does not retry alone', async () => {
        fetchCurrentYoutubeJob.mockResolvedValue(null);
        const missing = {ready: false, ytDlp: false, ffmpeg: true, install: {running: false, available: ['ytDlp']}};
        fetchYoutubeTools.mockResolvedValue(missing);
        installYoutubeTools.mockResolvedValue({running: true, step: 'ytDlp', done: 0, total: -1});
        fetchYoutubeToolsInstall.mockResolvedValue({running: false, installed: [], error: 'yt-dlp : GitHub injoignable'});
        await mount();
        act(() => { container.querySelector('.youtube-pack-button').click(); });
        await flush();
        await tick();
        await flush();
        const box = container.querySelector('.youtube-pack-error');
        expect(box.textContent).toContain('GitHub injoignable');
        expect(installYoutubeTools).toHaveBeenCalledTimes(1);
        const retry = box.querySelector('.youtube-pack-install-button');
        expect(retry.textContent).toBe('youtubePack.install.retry');
        act(() => { retry.click(); });
        await flush();
        expect(installYoutubeTools).toHaveBeenCalledTimes(2);
    });
});
