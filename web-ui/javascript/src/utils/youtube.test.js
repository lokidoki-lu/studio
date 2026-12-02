/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import {parseLinks, defaultForm, imageStyleSampleUrl, formProblem, buildRequest, isRunning, isFinished, progressPercent, lastLines,
    buildPreviewRequest, previewFromResult, previewProblem, buildPackRequest, formatDuration, isPreviewJob,
    formFromSource, previewFromSource, mergePreview, appendLinks, coverOf, missingVideos, canComplete} from './youtube';

describe('YouTube dialog', () => {

    it('reads one link per line', () => {
        expect(parseLinks(' https://youtu.be/a \r\n\n  https://www.youtube.com/playlist?list=PL\r')).toEqual([
            'https://youtu.be/a', 'https://www.youtube.com/playlist?list=PL'
        ]);
        expect(parseLinks(undefined)).toEqual([]);
    });

    it('starts from the backend defaults', () => {
        const form = defaultForm({defaultVoice: 'fr-FR-HenriNeural', defaultMenuSize: 0, defaultBitrate: 64, defaultMaxVideos: 20});
        expect(form.voice).toBe('fr-FR-HenriNeural');
        expect(form.menuSize).toBe(0);
        expect(form.bitrate).toBe(64);
        expect(form.maxVideos).toBe(20);
        expect(defaultForm(null)).toMatchObject({voice: 'fr-FR-DeniseNeural', menuSize: 10, bitrate: 96, cleanTitles: true,
            sponsorBlock: true, seasons: true, autoplayNext: false, pauses: true});
    });

    it('starts from the voice chosen in the editor when the backend offers it', () => {
        window.localStorage.setItem('titleVoice', 'fr-FR-EloiseNeural');
        try {
            expect(defaultForm({defaultVoice: 'fr-FR-DeniseNeural', voices: ['fr-FR-DeniseNeural', 'fr-FR-EloiseNeural']}).voice).toBe('fr-FR-EloiseNeural');
            expect(defaultForm({defaultVoice: 'fr-FR-DeniseNeural', voices: ['fr-FR-DeniseNeural']}).voice).toBe('fr-FR-DeniseNeural');
        } finally {
            window.localStorage.removeItem('titleVoice');
        }
    });

    it('says what is wrong with the form', () => {
        const form = defaultForm(null);
        expect(formProblem(form)).toBe('youtubePack.problems.noLink');
        expect(formProblem({...form, links: 'a\nb\nc'}, 2)).toBe('youtubePack.problems.tooManyLinks');
        expect(formProblem({...form, links: 'a', minMinutes: '10', maxMinutes: '5'})).toBe('youtubePack.problems.durations');
        expect(formProblem({...form, links: 'a', minMinutes: '5', maxMinutes: ''})).toBeNull();
    });

    it('sends durations in seconds and only the fields that are set', () => {
        const body = buildRequest({...defaultForm(null), links: 'https://youtu.be/a\n', title: '  Mes contes ',
            minMinutes: '1,5', maxMinutes: '30', menuSize: '8', bitrate: '128', maxVideos: '500', autoplayNext: true});
        expect(body).toEqual({
            urls: ['https://youtu.be/a'], title: 'Mes contes', voice: 'fr-FR-DeniseNeural',
            cleanTitles: true, sponsorBlock: true, seasons: true, autoplayNext: true, pauses: true,
            minDuration: 90, maxDuration: 1800, menuSize: 8, bitrate: 128, maxVideos: 200, imageStyle: 'color'
        });
        const plain = buildRequest({...defaultForm(null), links: 'x', bitrate: '100', menuSize: 'abc', minMinutes: '-3'});
        expect(plain.title).toBeUndefined();
        expect(plain.description).toBeUndefined();
        expect(plain.bitrate).toBe(96);
        expect(plain.menuSize).toBe(10);
        expect(plain.minDuration).toBe(0);
    });

    it('reads a job state', () => {
        expect(isRunning({state: 'RUNNING'})).toBe(true);
        expect(isRunning(null)).toBe(false);
        expect(isFinished({state: 'CANCELLED'})).toBe(true);
        expect(isFinished({state: 'RUNNING'})).toBe(false);
        expect(progressPercent({state: 'RUNNING', progress: 0.456})).toBe(46);
        expect(progressPercent({state: 'RUNNING', progress: 3})).toBe(100);
        expect(progressPercent({state: 'DONE', progress: 0.9})).toBe(100);
        expect(progressPercent({state: 'RUNNING'})).toBe(0);
        expect(lastLines({log: ['1', '2', '3']}, 2)).toEqual(['2', '3']);
        expect(lastLines({}, 2)).toEqual([]);
    });
});

describe('picture style', () => {
    afterEach(() => window.localStorage.clear());

    it('defaults to colour, then to the backend default, then to the last choice', () => {
        expect(defaultForm(null).imageStyle).toBe('color');
        expect(defaultForm({imageStyles: ['color', 'drawing'], defaultImageStyle: 'drawing'}).imageStyle).toBe('drawing');
        window.localStorage.setItem('youtubeImageStyle', 'negative');
        expect(defaultForm(null).imageStyle).toBe('negative');
        // A remembered style the backend no longer offers is not used
        expect(defaultForm({imageStyles: ['color', 'gray']}).imageStyle).toBe('color');
        window.localStorage.setItem('youtubeImageStyle', 'sepia');
        expect(defaultForm(null).imageStyle).toBe('color');
    });

    it('sends only a known style', () => {
        expect(buildRequest({...defaultForm(null), links: 'x', imageStyle: 'drawing'}).imageStyle).toBe('drawing');
        expect(buildRequest({...defaultForm(null), links: 'x', imageStyle: 'sepia'}).imageStyle).toBe('color');
    });

    it('previews a style with a sample picture', () => {
        expect(imageStyleSampleUrl('gray')).toBe('/api/youtube/image-styles/gray.png');
        expect(imageStyleSampleUrl('../x')).toBe('/api/youtube/image-styles/color.png');
    });
});

describe('preview', () => {
    const form = {...defaultForm(null), links: 'https://youtu.be/aaaaaaaaaa1', title: 'Mes Dalton'};

    it('asks only to read the links', () => {
        expect(buildPreviewRequest(form)).toMatchObject({urls: ['https://youtu.be/aaaaaaaaaa1'], analyseOnly: true, title: 'Mes Dalton'});
        expect(isPreviewJob({kind: 'PREVIEW'})).toBe(true);
        expect(isPreviewJob({kind: 'PACK'})).toBe(false);
        expect(isPreviewJob(null)).toBe(false);
    });

    it('makes the pack from the stories kept, with their titles', () => {
        const preview = previewFromResult({title: 'Les Dalton', videos: [
            {id: 'aaaaaaaaaa1', title: 'Le magot', raw: 'Les Dalton - Le magot', group: 'Saison 1', duration: 610},
            {id: 'aaaaaaaaaa2', title: '', raw: 'Le toutou', duration: 0},
            {title: 'sans identifiant'}
        ]});
        expect(preview.title).toBe('Les Dalton');
        expect(preview.videos).toHaveLength(2);
        expect(preview.videos[1].title).toBe('Le toutou');
        preview.videos[0].title = '  Le magot  ';
        preview.videos[1].keep = false;
        expect(previewProblem(preview)).toBeNull();
        expect(buildPackRequest(form, preview).videos).toEqual([{id: 'aaaaaaaaaa1', title: 'Le magot', group: 'Saison 1', duration: 610}]);
    });

    it('refuses an empty pack or an empty title', () => {
        const preview = previewFromResult({videos: [{id: 'aaaaaaaaaa1', title: 'Un'}]});
        preview.videos[0].title = '  ';
        expect(previewProblem(preview)).toBe('youtubePack.preview.emptyTitle');
        preview.videos[0].keep = false;
        expect(previewProblem(preview)).toBe('youtubePack.preview.noVideo');
    });

    it('formats durations', () => {
        expect(formatDuration(0)).toBe('');
        expect(formatDuration(45)).toBe('0:45');
        expect(formatDuration(610)).toBe('10:10');
        expect(formatDuration(3723)).toBe('1:02:03');
    });
});

describe('updating a YouTube pack', () => {
    it('restores the form and the stories of the pack', () => {
        const source = {title: 'Mes Dalton', description: 'Le soir', urls: ['https://youtu.be/aaaaaaaaaa1', 'PL'],
            options: {cleanTitles: false, minDuration: 90, maxDuration: 0, bitrate: 128, imageStyle: 'gray', menuSize: 0},
            videos: [{id: 'aaaaaaaaaa1', title: 'Le magot', duration: 600}]};
        const form = formFromSource(source, null);
        expect(form).toMatchObject({title: 'Mes Dalton', description: 'Le soir', links: 'https://youtu.be/aaaaaaaaaa1\nPL',
            cleanTitles: false, minMinutes: '1.5', maxMinutes: '', bitrate: 128, imageStyle: 'gray', menuSize: 0, sponsorBlock: true});
        const preview = previewFromSource(source);
        expect(preview.videos).toEqual([expect.objectContaining({id: 'aaaaaaaaaa1', title: 'Le magot', inPack: true, keep: true})]);
        expect(buildPackRequest(form, preview, 'Mes Dalton.zip')).toMatchObject({replace: 'Mes Dalton.zip',
            videos: [{id: 'aaaaaaaaaa1', title: 'Le magot', duration: 600}]});
    });

    it('asks again for the videos missing from the pack, when worth it', () => {
        const preview = previewFromSource({videos: [
            {id: 'aaaaaaaaaa1', title: 'Un'},
            {id: 'aaaaaaaaaa2', title: 'Deux', missing: 'BLOCKED', retry: true},
            {id: 'aaaaaaaaaa3', title: 'Trois', missing: 'UNAVAILABLE', retry: false}
        ]});
        expect(preview.videos.map(v => [v.id, v.inPack, v.keep, v.missing || null])).toEqual([
            ['aaaaaaaaaa1', true, true, null], ['aaaaaaaaaa2', false, true, 'BLOCKED'], ['aaaaaaaaaa3', false, false, 'UNAVAILABLE']]);
        expect(buildPackRequest(defaultForm(null), preview, 'X.zip').videos.map(v => v.id)).toEqual(['aaaaaaaaaa1', 'aaaaaaaaaa2']);
    });

    it('says what a creation left out, and whether to complete it', () => {
        const result = {path: 'X.zip', missing: [{id: 'aaaaaaaaaa2', title: 'Deux', reason: 'UNAVAILABLE', retry: false}]};
        expect(missingVideos(result)).toHaveLength(1);
        expect(canComplete(result)).toBe(false);
        expect(canComplete({...result, missing: [...result.missing, {id: 'aaaaaaaaaa3', reason: 'BLOCKED', retry: true}]})).toBe(true);
        expect(missingVideos({})).toEqual([]);
        expect(canComplete(null)).toBe(false);
    });

    it('knows the pack already made from the same links', () => {
        expect(previewFromResult({videos: [], existing: {path: 'Doublon.zip', title: 'Doublon'}}).existing).toEqual({path: 'Doublon.zip', title: 'Doublon'});
        expect(previewFromResult({videos: []}).existing).toBeNull();
    });

    it('adds the new stories after the others, once', () => {
        const preview = previewFromSource({videos: [{id: 'aaaaaaaaaa1', title: 'Un'}]});
        const merged = mergePreview(preview, {videos: [{id: 'aaaaaaaaaa1', title: 'Un bis'}, {id: 'bbbbbbbbbb1', title: 'Deux'}]});
        expect(merged.added).toBe(1);
        expect(merged.duplicates).toBe(1);
        expect(merged.preview.videos.map(v => [v.id, v.title, !!v.inPack])).toEqual([['aaaaaaaaaa1', 'Un', true], ['bbbbbbbbbb1', 'Deux', false]]);
        expect(appendLinks('a\nb', 'b\nc')).toBe('a\nb\nc');
    });
});

describe('cover', () => {
    const form = {...defaultForm(null), links: 'PL'};
    const preview = () => previewFromResult({videos: [{id: 'aaaaaaaaaa1', title: 'Un'}, {id: 'bbbbbbbbbb1', title: 'Deux'}]});

    it('sends the thumbnail of a kept story, or the picture chosen', () => {
        const p = {...preview(), cover: {video: 'bbbbbbbbbb1'}};
        expect(buildPackRequest(form, p).cover).toEqual({video: 'bbbbbbbbbb1'});
        p.videos[1].keep = false;
        expect(coverOf(p)).toBeNull();
        expect(buildPackRequest(form, p).cover).toBeUndefined();
        const image = {...preview(), cover: {image: 'data:image/png;base64,AAAA'}};
        expect(buildPackRequest(form, image).cover).toEqual({image: 'data:image/png;base64,AAAA'});
        expect(coverOf({...preview(), cover: {image: 'data:text/html;base64,AAAA'}})).toBeNull();
    });

    it('keeps the cover of the pack being updated', () => {
        expect(previewFromSource({videos: [{id: 'aaaaaaaaaa1', title: 'Un'}], cover: {video: 'aaaaaaaaaa1'}}).cover).toEqual({video: 'aaaaaaaaaa1'});
        expect(previewFromSource({videos: []}).cover).toBeNull();
    });
});
