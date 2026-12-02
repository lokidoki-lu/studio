/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import React from 'react';
import { connect } from 'react-redux';
import {withTranslation} from "react-i18next";
import {toast} from "react-toastify";

import {actionRefreshLibrary} from "../actions";
import {fetchYoutubeTools, installYoutubeTools, fetchYoutubeToolsInstall, cancelYoutubeToolsInstall, startYoutubePack, fetchYoutubeJob, fetchCurrentYoutubeJob, cancelYoutubePack, fetchYoutubeSource} from "../services/youtube";
import {BITRATES, IMAGE_STYLES, imageStyleSampleUrl, setImageStyle, defaultForm, formProblem, buildPreviewRequest, buildPackRequest,
    previewFromResult, keptVideos, previewProblem, coverOf, MAX_COVER_BYTES, thumbnailUrl, formatDuration, isPreviewJob, isRunning, progressPercent, lastLines,
    EDIT_EVENT, formFromSource, previewFromSource, mergePreview, appendLinks, parseLinks,
    errorText, pendingJobId, setPendingJobId, missingVideos, canComplete} from "../utils/youtube";
import Modal from "./Modal";
import {TITLE_VOICES, speakTitle} from "../utils/titleAssets";

import './YoutubePack.css';

// The voice's name as the editor shows it ("Denise (femme)"), its identifier otherwise
const voiceLabel = (t, value) => {
    const known = TITLE_VOICES.find(v => v.value === value);
    return known ? t('editor.titleVoice.voices.' + known.key) : value;
};

const POLL_MILLIS = 1000;

// The names of the programs STUdio installs itself, as the API calls them
const TOOL_LABELS = {ytDlp: 'yt-dlp', ffmpeg: 'ffmpeg', deno: 'Deno'};
const megabytes = (bytes) => Math.round((bytes || 0) / (1024 * 1024));

// The installation of the tools, in percent of the program being downloaded
export const installPercent = (install) => {
    if (!install || !(install.total > 0)) {
        return 0;
    }
    return Math.max(0, Math.min(100, Math.round(100 * install.done / install.total)));
};
// Successive failures to reach the backend before the button stops following the creation
export const MAX_POLL_FAILURES = 15;

/*
 * The "from YouTube" button of the local library, and its dialog: links and options, then a preview
 * of the stories found (titles to correct, to listen to, videos to leave out), then the progress of
 * the creation, which runs in the backend. Closing the dialog does not stop it: the
 * button keeps following it, refreshes the library at the end, and says how it went.
 */
export class YoutubePack extends React.Component {

    constructor(props) {
        super(props);
        this.state = {
            open: false,
            tools: null,
            toolsError: null,
            checking: false,
            form: defaultForm(null),
            // The fields the user has changed: a new check of the tools keeps them
            touched: {},
            starting: false,
            startError: null,
            job: null,
            // The stories found in the links, before the pack is made: {title, videos: [...]}
            preview: null,
            // What is being read aloud: 'pack', a video id, or null
            speaking: null,
            // The pack being updated: {path, version}, or null for a new pack
            editing: null,
            loadingSource: false,
            // Links to add to the preview
            moreLinks: '',
            // The installation of yt-dlp, ffmpeg and Deno by STUdio: its state, or null
            install: null,
            installError: null
        };
        this.installTimer = null;
        this.installPollFailures = 0;
        // The missing tools are installed without asking once per page: the user opened the
        // dialog to make a pack, which needs them
        this.autoInstallTried = false;
        // The running preview adds its stories to the current preview instead of replacing it
        this.merging = false;
        this.audio = null;
        this.speakRequest = 0;
        this.timer = null;
        // No state change, no new request once the button is gone (change of view)
        this.unmounted = false;
        this.pollFailures = 0;
        // Only the answer to the last check of the tools is shown
        this.toolsRequest = 0;
    }

    componentDidMount() {
        this.resume();
        window.addEventListener(EDIT_EVENT, this.onEditEvent);
    }

    onEditEvent = (event) => {
        const path = event && event.detail && event.detail.path;
        if (path) {
            this.onEditPack(path);
        }
    };

    // Opens a pack made from YouTube: its stories in the preview, its links and settings in the form
    onEditPack = (path) => {
        const { t } = this.props;
        if (isRunning(this.state.job)) {
            this.setState({open: true});
            toast.warning(t('youtubePack.edit.busy'));
            return;
        }
        this.stopSpeaking();
        this.setState({open: true, loadingSource: true, startError: null, job: null});
        this.checkTools(false);
        fetchYoutubeSource(path)
            .then(source => {
                if (this.unmounted) {
                    return;
                }
                this.merging = false;
                this.setState(state => ({
                    loadingSource: false,
                    editing: {path: source.path || path, version: source.version || 1},
                    form: formFromSource(source, state.tools),
                    touched: {},
                    preview: previewFromSource(source),
                    moreLinks: ''
                }));
            })
            .catch(e => {
                if (this.unmounted) {
                    return;
                }
                console.error('failed to read the YouTube source of the pack', e);
                this.setState({loadingSource: false, open: false});
                toast.error(t('youtubePack.edit.failed', { message: this.errorOf(e) }), { autoClose: false });
            });
    };

    // A creation started before the page was (re)loaded, or no longer followed (server unreachable
    // for a while, BUSY on start), is followed again; one that ended while the button was not shown
    // (other view, reload) is announced once
    resume = () => {
        fetchCurrentYoutubeJob()
            .then(job => {
                if (this.unmounted || !job) {
                    return;
                }
                if (isRunning(job)) {
                    this.setState({job}, this.follow);
                } else if (isPreviewJob(job)) {
                    // A preview read while the page was elsewhere: nothing to announce
                } else if ((job.state === 'DONE' || job.state === 'FAILED') && job.id && String(job.id) === pendingJobId()) {
                    this.finished(job);
                }
            })
            .catch(() => { /* no creation, or no backend support: the button works anyway */ });
    };

    componentWillUnmount() {
        this.unmounted = true;
        window.removeEventListener(EDIT_EVENT, this.onEditEvent);
        this.stopFollowing();
        this.stopSpeaking();
        clearTimeout(this.installTimer);
    }

    follow = () => {
        this.stopFollowing();
        if (this.unmounted) {
            return;
        }
        // Only a creation is announced after a reload; a preview is shown again by the dialog only
        if (this.state.job && this.state.job.id && !isPreviewJob(this.state.job)) {
            setPendingJobId(this.state.job.id);
        }
        this.timer = setTimeout(this.poll, POLL_MILLIS);
    };

    stopFollowing = () => {
        if (this.timer) {
            clearTimeout(this.timer);
            this.timer = null;
        }
    };

    poll = () => {
        this.timer = null;
        const current = this.state.job;
        if (!current) {
            return;
        }
        fetchYoutubeJob(current.id)
            .then(job => {
                if (this.unmounted) {
                    return;
                }
                this.pollFailures = 0;
                this.setState({job});
                if (isRunning(job)) {
                    this.follow();
                } else {
                    this.finished(job);
                }
            })
            .catch(e => {
                if (this.unmounted) {
                    return;
                }
                console.error('failed to follow the YouTube pack creation', e);
                const { t } = this.props;
                // The backend has restarted: the creation is gone
                if (e && e.status === 404) {
                    this.lost(t('youtubePack.toasts.interrupted'));
                    return;
                }
                this.pollFailures += 1;
                if (this.pollFailures >= MAX_POLL_FAILURES) {
                    this.lost(t('youtubePack.toasts.unreachable'));
                } else {
                    this.follow();
                }
            });
    };

    // The creation can no longer be followed: the button stops showing it as running
    lost = (message) => {
        this.stopFollowing();
        this.pollFailures = 0;
        setPendingJobId(null);
        this.setState({job: null});
        toast.error(message, { autoClose: false });
    };

    finished = (job) => {
        const { t } = this.props;
        if (isPreviewJob(job)) {
            this.previewFinished(job);
            return;
        }
        setPendingJobId(null);
        if (job.state === 'DONE') {
            this.props.refreshLibrary();
            // Made: its preview is not offered again
            this.setState({preview: null, editing: null});
        }
        if (this.state.open) {
            return;
        }
        if (job.state === 'DONE') {
            const result = job.result || {};
            toast.success(t('youtubePack.toasts.done', { title: result.title, count: result.stories }), { autoClose: 8000 });
        } else if (job.state === 'FAILED') {
            toast.error(t('youtubePack.toasts.failed', { message: errorText(t, job.error, job.message) }), { autoClose: false });
        }
    };

    // The links are read: their stories are shown for checking; the pack title is suggested
    previewFinished = (job) => {
        const { t } = this.props;
        if (job.state !== 'DONE') {
            // The failure (or the cancellation) stays shown, with a way back to the form
            if (!this.state.open && job.state === 'FAILED') {
                toast.error(t('youtubePack.preview.failed', { message: errorText(t, job.error, job.message) }), { autoClose: false });
            }
            return;
        }
        const wasOpen = this.state.open;
        if (this.merging && this.state.preview) {
            // Links added to a preview: their stories come after those already there
            this.merging = false;
            const merged = mergePreview(this.state.preview, job.result);
            this.setState(state => ({
                job: null,
                preview: merged.preview,
                form: {...state.form, links: appendLinks(state.form.links, state.moreLinks)},
                moreLinks: ''
            }));
            toast.info(t('youtubePack.edit.added', { count: merged.added, duplicates: merged.duplicates }));
            return;
        }
        const preview = previewFromResult(job.result);
        this.setState(state => ({
            job: null,
            preview,
            form: (state.form.title || '').trim() ? state.form : {...state.form, title: preview.title}
        }));
        if (!wasOpen) {
            toast.info(t('youtubePack.preview.ready', { count: preview.videos.length }), { autoClose: 8000 });
        }
    };

    checkTools = (refresh) => {
        const request = ++this.toolsRequest;
        this.setState({checking: true, toolsError: null});
        fetchYoutubeTools(refresh)
            .then(tools => {
                if (this.unmounted || request !== this.toolsRequest) {
                    return;
                }
                this.setState(state => ({
                    tools,
                    checking: false,
                    // Defaults from the backend for the fields the user has not changed
                    form: {...defaultForm(tools), ...state.touched}
                }));
                this.onTools(tools);
            })
            .catch(e => {
                if (this.unmounted || request !== this.toolsRequest) {
                    return;
                }
                console.error('failed to check yt-dlp and ffmpeg', e);
                this.setState({checking: false, toolsError: this.errorOf(e)});
            });
    };

    // An installation under way is followed; missing tools are installed when STUdio can
    onTools = (tools) => {
        const install = tools && tools.install;
        if (!install) {
            return;
        }
        if (install.running) {
            if (!this.installTimer) {
                this.setState({install});
                this.followInstall();
            }
            return;
        }
        const available = Array.isArray(install.available) ? install.available : [];
        if (!tools.ready && available.length > 0 && !this.autoInstallTried && this.state.open) {
            this.autoInstallTried = true;
            this.installTools(null);
        }
    };

    installTools = (which) => {
        this.setState({installError: null, install: {running: true, step: null, done: 0, total: -1}});
        installYoutubeTools(which)
            .then(install => {
                if (this.unmounted) {
                    return;
                }
                this.setState({install});
                this.followInstall();
            })
            .catch(e => {
                if (this.unmounted) {
                    return;
                }
                console.error('failed to install the YouTube tools', e);
                this.setState({install: null, installError: this.errorOf(e)});
            });
    };

    followInstall = () => {
        clearTimeout(this.installTimer);
        this.installTimer = setTimeout(() => {
            fetchYoutubeToolsInstall()
                .then(install => {
                    if (this.unmounted) {
                        return;
                    }
                    this.installPollFailures = 0;
                    if (install.running) {
                        this.setState({install});
                        this.followInstall();
                        return;
                    }
                    this.installTimer = null;
                    this.setState({install: null, installError: install.error || null});
                    if (!install.error) {
                        toast.success(this.props.t('youtubePack.install.done'));
                    }
                    this.checkTools(true);
                })
                .catch(e => {
                    if (this.unmounted) {
                        return;
                    }
                    this.installPollFailures += 1;
                    if (this.installPollFailures >= MAX_POLL_FAILURES) {
                        this.installTimer = null;
                        this.installPollFailures = 0;
                        this.setState({install: null, installError: this.errorOf(e)});
                    } else {
                        this.followInstall();
                    }
                });
        }, POLL_MILLIS);
    };

    onCancelInstall = () => {
        cancelYoutubeToolsInstall().catch(e => console.error('failed to cancel the installation', e));
    };

    errorOf = (e) => {
        return errorText(this.props.t, e && e.code, (e && e.message) || String(e));
    };

    onOpen = () => {
        this.setState({open: true, startError: null});
        this.checkTools(false);
        if (!isRunning(this.state.job)) {
            this.resume();
        }
    };

    onClose = () => {
        this.setState(state => ({
            open: false,
            // A finished creation is not shown again next time
            job: isRunning(state.job) ? state.job : null
        }));
    };

    onField = (name, kind) => {
        return (event) => {
            const value = kind === 'checkbox' ? event.target.checked : event.target.value;
            this.setState(state => ({form: {...state.form, [name]: value}, touched: {...state.touched, [name]: value}, startError: null}));
        };
    };

    onImageStyle = (event) => {
        setImageStyle(event.target.value);
        this.onField('imageStyle')(event);
    };

    // Reads the links: the stories are shown before anything is downloaded
    onAnalyse = () => {
        const maxLinks = this.state.tools && this.state.tools.maxLinks;
        if (this.state.starting || formProblem(this.state.form, maxLinks)) {
            return;
        }
        this.submit(buildPreviewRequest(this.state.form));
    };

    // Makes the pack from the stories kept in the preview
    onCreate = () => {
        const { preview, form, starting } = this.state;
        if (starting || previewProblem(preview)) {
            return;
        }
        this.stopSpeaking();
        this.submit(buildPackRequest(form, preview, this.state.editing && this.state.editing.path));
    };

    // Reads more links: their stories are added to the preview
    onAddLinks = () => {
        const { starting, moreLinks, form, tools } = this.state;
        const links = parseLinks(moreLinks);
        if (starting || links.length === 0) {
            return;
        }
        const maxLinks = tools && tools.maxLinks;
        if (maxLinks && links.length > maxLinks) {
            this.setState({startError: this.props.t('youtubePack.problems.tooManyLinks', { max: maxLinks })});
            return;
        }
        this.merging = true;
        this.submit(buildPreviewRequest({...form, links: moreLinks}));
    };

    submit = (body) => {
        this.setState({starting: true, startError: null});
        startYoutubePack(body)
            .then(job => {
                if (this.unmounted) {
                    return;
                }
                this.pollFailures = 0;
                this.setState({starting: false, job}, this.follow);
            })
            .catch(e => {
                if (this.unmounted) {
                    return;
                }
                console.error('failed to start the YouTube pack creation', e);
                // Refused: the links were not added, whatever job is followed next
                this.merging = false;
                this.setState({starting: false, startError: this.errorOf(e)});
                if (e && e.code === 'TOOLS_MISSING') {
                    this.checkTools(true);
                } else if (e && e.code === 'BUSY' && !this.state.preview) {
                    // Another job runs (another tab): followed, unless a preview is being edited,
                    // which that job's result would replace
                    this.resume();
                }
            });
    };

    onCancel = () => {
        const job = this.state.job;
        if (!isRunning(job) || job.cancelRequested) {
            return;
        }
        cancelYoutubePack(job.id)
            .then(updated => {
                if (!this.unmounted) {
                    this.setState({job: updated});
                }
            })
            .catch(e => {
                if (this.unmounted) {
                    return;
                }
                console.error('failed to cancel the YouTube pack creation', e);
                this.setState({startError: this.errorOf(e)});
            });
    };

    onAnother = () => {
        this.stopSpeaking();
        const cleared = {links: '', title: '', description: ''};
        this.merging = false;
        this.setState(state => ({job: null, preview: null, editing: null, moreLinks: '', form: {...state.form, ...cleared}, touched: {...state.touched, ...cleared}}));
    };

    // From a finished job (failed, cancelled) back to what led to it: the preview, or the form
    onBack = () => {
        this.merging = false;
        this.setState({job: null, startError: null});
    };

    // From the preview back to the links and settings: the preview is dropped
    onBackToForm = () => {
        this.stopSpeaking();
        this.setState({preview: null, startError: null});
    };

    // -- the preview

    updateVideo = (index, change) => {
        this.setState(state => {
            const videos = state.preview.videos.slice();
            videos[index] = {...videos[index], ...change};
            return {preview: {...state.preview, videos}, startError: null};
        });
    };

    onVideoTitle = (index) => (event) => this.updateVideo(index, {title: event.target.value});

    // The cover: "auto" (mosaic), "video:<id>", or "image" (a picture of the computer, asked for)
    onCover = (event) => {
        const value = event.target.value;
        if (value === 'image') {
            if (this.coverInput) {
                this.coverInput.value = '';
                this.coverInput.click();
            }
            return;
        }
        const cover = value.startsWith('video:') ? {video: value.substring('video:'.length)} : null;
        this.setState(state => ({preview: {...state.preview, cover}}));
    };

    onCoverFile = (event) => {
        const { t } = this.props;
        const file = event.target.files && event.target.files[0];
        if (!file) {
            return;
        }
        if (!/^image\/(png|jpeg)$/.test(file.type)) {
            toast.error(t('youtubePack.cover.badType'));
            return;
        }
        if (file.size > MAX_COVER_BYTES) {
            toast.error(t('youtubePack.cover.tooLarge', { max: MAX_COVER_BYTES / (1024 * 1024) }));
            return;
        }
        const reader = new FileReader();
        reader.onload = () => {
            if (!this.unmounted && this.state.preview) {
                this.setState(state => ({preview: {...state.preview, cover: {image: String(reader.result)}}}));
            }
        };
        reader.readAsDataURL(file);
    };

    renderCover() {
        const { t } = this.props;
        const { preview } = this.state;
        const cover = coverOf(preview);
        const value = !cover ? 'auto' : cover.video ? 'video:' + cover.video : 'image';
        const picture = !cover ? null : cover.video ? thumbnailUrl(cover.video) : cover.image;
        return <>
            <label htmlFor="youtube-pack-cover" title={t('youtubePack.cover.help')}>{t('youtubePack.cover.label')}</label>
            <div className="youtube-pack-cover">
                <select id="youtube-pack-cover" value={value} onChange={this.onCover}>
                    <option value="auto">{t('youtubePack.cover.auto')}</option>
                    {keptVideos(preview).map(v => <option key={v.id} value={'video:' + v.id}>{t('youtubePack.cover.video', { title: v.title })}</option>)}
                    <option value="image">{cover && cover.image ? t('youtubePack.cover.imageChosen') : t('youtubePack.cover.image')}</option>
                </select>
                {picture && <img src={picture} width={80} height={60} alt={t('youtubePack.cover.preview')} />}
                <input type="file" accept="image/png,image/jpeg" style={{display: 'none'}} ref={r => { this.coverInput = r; }}
                       onChange={this.onCoverFile} aria-hidden="true" tabIndex={-1} />
            </div>
        </>;
    }

    onToggleVideo = (index) => () => this.updateVideo(index, {keep: this.state.preview.videos[index].keep === false});

    onMoveVideo = (index, delta) => () => {
        this.setState(state => {
            const videos = state.preview.videos.slice();
            const target = index + delta;
            if (target < 0 || target >= videos.length) {
                return null;
            }
            [videos[index], videos[target]] = [videos[target], videos[index]];
            return {preview: {...state.preview, videos}};
        });
    };

    stopSpeaking = () => {
        this.speakRequest++;
        if (this.audio) {
            this.audio.pause();
            this.audio = null;
        }
        if (!this.unmounted && this.state.speaking) {
            this.setState({speaking: null});
        }
    };

    // Reads a title with the voice chosen, as the pack will (without the editor's pronunciations)
    onListen = (key, text) => () => {
        const { t } = this.props;
        if (this.state.speaking === key) {
            this.stopSpeaking();
            return;
        }
        this.stopSpeaking();
        if (!(text || '').trim()) {
            return;
        }
        const request = ++this.speakRequest;
        this.setState({speaking: key});
        speakTitle(text.trim(), this.state.form.voice, '')
            .then(speech => {
                if (this.unmounted || request !== this.speakRequest) {
                    return;
                }
                const audio = new Audio(speech.dataUrl);
                this.audio = audio;
                const done = () => {
                    if (this.audio === audio && !this.unmounted) {
                        this.audio = null;
                        this.setState({speaking: null});
                    }
                };
                audio.onended = done;
                audio.onerror = done;
                return audio.play();
            })
            .catch(e => {
                if (this.unmounted || request !== this.speakRequest) {
                    return;
                }
                console.error('failed to read the title aloud', e);
                this.setState({speaking: null});
                toast.error(t('youtubePack.preview.listenFailed', { message: (e && e.message) || String(e) }));
            });
    };

    renderInstall(install) {
        const { t } = this.props;
        const percent = installPercent(install);
        const tool = TOOL_LABELS[install.step] || install.step;
        return <div className="youtube-pack-install" role="status">
            <p><strong>{tool ? t('youtubePack.install.running', { tool }) : t('youtubePack.install.preparing')}</strong></p>
            <div className="youtube-pack-progress running" role="progressbar" aria-valuemin={0} aria-valuemax={100} aria-valuenow={percent}>
                <div className="youtube-pack-progress-bar" style={{width: `${percent}%`}} />
                <span className="youtube-pack-progress-label">
                    {install.total > 0 ? t('youtubePack.install.size', { done: megabytes(install.done), total: megabytes(install.total) }) : ''}
                </span>
            </div>
            <p className="youtube-pack-detail">{t('youtubePack.install.hint')}</p>
            <button type="button" className="ui-btn" onClick={this.onCancelInstall}>{t('youtubePack.install.cancel')}</button>
        </div>;
    }

    renderTools() {
        const { t } = this.props;
        const { tools, toolsError, checking, install, installError } = this.state;
        if (install && install.running) {
            return this.renderInstall(install);
        }
        const available = (tools && tools.install && Array.isArray(tools.install.available)) ? tools.install.available : [];
        if (checking && !tools) {
            return <p className="youtube-pack-checking">{t('youtubePack.checking')}</p>;
        }
        if (toolsError) {
            return <div className="youtube-pack-error" role="alert">
                <p>{t('youtubePack.toolsError', { message: toolsError })}</p>
                <button type="button" className="ui-btn" disabled={checking} onClick={() => this.checkTools(true)}>{t('youtubePack.recheck')}</button>
            </div>;
        }
        if (tools && !tools.ready) {
            return <div className="youtube-pack-error" role="alert">
                <p><strong>{t('youtubePack.missingTitle')}</strong></p>
                <ul>
                    {!tools.ytDlp && <li>{t('youtubePack.missingYtDlp')}</li>}
                    {!tools.ffmpeg && <li>{t('youtubePack.missingFfmpeg')}</li>}
                </ul>
                {tools.message && <p className="youtube-pack-detail">{tools.message}</p>}
                {installError && <p>{t('youtubePack.install.failed', { message: installError })}</p>}
                {available.length > 0 &&
                    <button type="button" className="ui-btn youtube-pack-install-button" onClick={() => this.installTools(null)}>
                        {installError ? t('youtubePack.install.retry') : t('youtubePack.install.button')}
                    </button>}
                <button type="button" className="ui-btn" disabled={checking} onClick={() => this.checkTools(true)}>{t('youtubePack.recheck')}</button>
            </div>;
        }
        if (tools && !tools.jsRuntime) {
            return <div className="youtube-pack-hint">
                <p>{t('youtubePack.noJsRuntime')}</p>
                {installError && <p>{t('youtubePack.install.failed', { message: installError })}</p>}
                {available.includes('deno') &&
                    <button type="button" className="ui-btn youtube-pack-install-button" onClick={() => this.installTools(['deno'])}>
                        {t('youtubePack.install.deno')}
                    </button>}
            </div>;
        }
        return null;
    }

    renderForm() {
        const { t } = this.props;
        const { form, tools, startError } = this.state;
        const voices = (tools && Array.isArray(tools.voices) && tools.voices.length > 0) ? tools.voices : [form.voice];
        const imageStyles = (tools && Array.isArray(tools.imageStyles))
            ? tools.imageStyles.filter(s => IMAGE_STYLES.includes(s)) : IMAGE_STYLES;
        const problem = form.links ? formProblem(form, tools && tools.maxLinks) : null;
        return <div className="youtube-pack-form">
            <label htmlFor="youtube-pack-links">{t('youtubePack.links')}</label>
            <textarea id="youtube-pack-links" rows={4} value={form.links} onChange={this.onField('links')}
                      placeholder={t('youtubePack.linksPlaceholder')} autoFocus />
            <p className="youtube-pack-hint">{t('youtubePack.linksHint')}</p>

            <div className="youtube-pack-grid">
                <label htmlFor="youtube-pack-title">{t('youtubePack.title')}</label>
                <input id="youtube-pack-title" type="text" maxLength={100} value={form.title} onChange={this.onField('title')}
                       placeholder={t('youtubePack.titlePlaceholder')} />
                <label htmlFor="youtube-pack-description">{t('youtubePack.description')}</label>
                <input id="youtube-pack-description" type="text" maxLength={500} value={form.description} onChange={this.onField('description')} />
                <label htmlFor="youtube-pack-voice">{t('youtubePack.voice')}</label>
                <select id="youtube-pack-voice" value={form.voice} onChange={this.onField('voice')}>
                    {voices.map(v => <option key={v} value={v}>{voiceLabel(t, v)}</option>)}
                </select>
                <label htmlFor="youtube-pack-image-style" title={t('youtubePack.help.imageStyle')}>{t('youtubePack.imageStyle')}</label>
                <div className="youtube-pack-image-style">
                    <select id="youtube-pack-image-style" value={form.imageStyle} onChange={this.onImageStyle}>
                        {imageStyles.map(s => <option key={s} value={s}>{t(`youtubePack.imageStyles.${s}`)}</option>)}
                    </select>
                    <img src={imageStyleSampleUrl(form.imageStyle)} width={160} height={120}
                         alt={t('youtubePack.imageStylePreview') + ' : ' + t(`youtubePack.imageStyles.${form.imageStyle}`)} />
                </div>
            </div>

            <fieldset className="youtube-pack-options">
                <legend>{t('youtubePack.options')}</legend>
                {['cleanTitles', 'sponsorBlock', 'seasons', 'autoplayNext', 'pauses'].map(name =>
                    <label key={name} className="youtube-pack-check" title={t(`youtubePack.help.${name}`)}>
                        <input type="checkbox" checked={form[name] === true} onChange={this.onField(name, 'checkbox')} />
                        {' '}{t(`youtubePack.option.${name}`)}
                    </label>
                )}
                <div className="youtube-pack-grid youtube-pack-numbers">
                    <label htmlFor="youtube-pack-min">{t('youtubePack.minMinutes')}</label>
                    <input id="youtube-pack-min" type="number" min={0} step="any" value={form.minMinutes} onChange={this.onField('minMinutes')} />
                    <label htmlFor="youtube-pack-max">{t('youtubePack.maxMinutes')}</label>
                    <input id="youtube-pack-max" type="number" min={0} step="any" value={form.maxMinutes} onChange={this.onField('maxMinutes')} />
                    <label htmlFor="youtube-pack-menu" title={t('youtubePack.help.menuSize')}>{t('youtubePack.menuSize')}</label>
                    <input id="youtube-pack-menu" type="number" min={0} max={50} value={form.menuSize} onChange={this.onField('menuSize')} />
                    <label htmlFor="youtube-pack-bitrate">{t('youtubePack.bitrate')}</label>
                    <select id="youtube-pack-bitrate" value={form.bitrate} onChange={this.onField('bitrate')}>
                        {BITRATES.map(b => <option key={b} value={b}>{t('youtubePack.kbps', { value: b })}</option>)}
                    </select>
                    <label htmlFor="youtube-pack-maxvideos">{t('youtubePack.maxVideos')}</label>
                    <input id="youtube-pack-maxvideos" type="number" min={1} max={200} value={form.maxVideos} onChange={this.onField('maxVideos')} />
                </div>
            </fieldset>
            <p className="youtube-pack-hint">{t('youtubePack.privacy')}</p>
            {problem && <p className="youtube-pack-error" role="alert">{t(problem, { max: tools && tools.maxLinks })}</p>}
            {startError && <div className="youtube-pack-error" role="alert">{startError}</div>}
        </div>;
    }

    renderListen(key, text) {
        const { t } = this.props;
        const speaking = this.state.speaking === key;
        return <button type="button" className={`ui-btn youtube-pack-listen ${speaking ? 'speaking' : ''}`}
                       disabled={!(text || '').trim()}
                       title={speaking ? t('youtubePack.preview.stop') : t('youtubePack.preview.listen')}
                       aria-label={speaking ? t('youtubePack.preview.stop') : t('youtubePack.preview.listen')}
                       onClick={this.onListen(key, text)}>
            <span className={`glyphicon ${speaking ? 'glyphicon-stop' : 'glyphicon-play'}`}/>
        </button>;
    }

    renderPreview() {
        const { t } = this.props;
        const { preview, form, tools, startError } = this.state;
        const voices = (tools && Array.isArray(tools.voices) && tools.voices.length > 0) ? tools.voices : [form.voice];
        const videos = preview.videos;
        const kept = keptVideos(preview).length;
        const hasGroups = videos.some(v => v.group);
        const problem = previewProblem(preview);
        const { editing, moreLinks, starting } = this.state;
        return <div className="youtube-pack-form youtube-pack-preview">
            {editing
                ? <p className="youtube-pack-hint youtube-pack-editing">{t('youtubePack.edit.hint', { path: editing.path, version: editing.version })}</p>
                : <p className="youtube-pack-hint">{t('youtubePack.preview.hint', { count: videos.length })}</p>}
            {!editing && preview.existing && <div className="youtube-pack-existing" role="status">
                <p>{t('youtubePack.existing.text', { title: preview.existing.title || preview.existing.path, path: preview.existing.path })}</p>
                <button type="button" className="ui-btn" onClick={() => this.onEditPack(preview.existing.path)}>
                    <span className="glyphicon glyphicon-pencil"/> {t('youtubePack.existing.edit')}
                </button>
            </div>}
            <div className="youtube-pack-grid">
                <label htmlFor="youtube-pack-title">{t('youtubePack.title')}</label>
                <div className="youtube-pack-with-listen">
                    <input id="youtube-pack-title" type="text" maxLength={100} value={form.title} onChange={this.onField('title')}
                           placeholder={t('youtubePack.preview.defaultTitle')} />
                    {this.renderListen('pack', form.title || t('youtubePack.preview.defaultTitle'))}
                </div>
                <label htmlFor="youtube-pack-description">{t('youtubePack.description')}</label>
                <input id="youtube-pack-description" type="text" maxLength={500} value={form.description} onChange={this.onField('description')} />
                <label htmlFor="youtube-pack-voice">{t('youtubePack.voice')}</label>
                <select id="youtube-pack-voice" value={form.voice} onChange={this.onField('voice')}>
                    {voices.map(v => <option key={v} value={v}>{voiceLabel(t, v)}</option>)}
                </select>
                {this.renderCover()}
            </div>
            <div className="youtube-pack-preview-list">
                <table className="youtube-pack-preview-table">
                    <thead>
                    <tr>
                        <th />
                        <th>{t('youtubePack.preview.storyTitle')}</th>
                        {hasGroups && <th>{t('youtubePack.preview.group')}</th>}
                        <th className="youtube-pack-duration">{t('youtubePack.preview.duration')}</th>
                        <th />
                    </tr>
                    </thead>
                    <tbody>
                    {videos.map((v, i) => {
                        const keep = v.keep !== false;
                        return <tr key={v.id} className={keep ? '' : 'removed'}>
                            <td className="youtube-pack-thumb">
                                <img src={thumbnailUrl(v.id)} width={80} height={45} loading="lazy" alt="" />
                            </td>
                            <td className="youtube-pack-story">
                                <input type="text" maxLength={200} value={v.title} disabled={!keep} onChange={this.onVideoTitle(i)}
                                       aria-label={t('youtubePack.preview.storyTitleOf', { index: i + 1 })} />
                                {v.raw && v.raw !== v.title && <div className="youtube-pack-raw" title={v.raw}>{v.raw}</div>}
                                {editing && !v.inPack && <div className={`youtube-pack-new ${v.missing ? 'missing' : ''}`}>
                                    {v.missing ? t('youtubePack.missing.badge', { reason: t(`youtubePack.missing.reasons.${v.missing}`) }) : t('youtubePack.edit.new')}
                                </div>}
                            </td>
                            {hasGroups && <td className="youtube-pack-group" title={v.group || ''}>{v.group || ''}</td>}
                            <td className="youtube-pack-duration">{formatDuration(v.duration)}</td>
                            <td className="youtube-pack-actions">
                                {keep && this.renderListen(v.id, v.title)}
                                <button type="button" className="ui-btn" disabled={i === 0} onClick={this.onMoveVideo(i, -1)}
                                        title={t('youtubePack.preview.up')} aria-label={t('youtubePack.preview.up')}>
                                    <span className="glyphicon glyphicon-arrow-up"/>
                                </button>
                                <button type="button" className="ui-btn" disabled={i === videos.length - 1} onClick={this.onMoveVideo(i, 1)}
                                        title={t('youtubePack.preview.down')} aria-label={t('youtubePack.preview.down')}>
                                    <span className="glyphicon glyphicon-arrow-down"/>
                                </button>
                                <button type="button" className="ui-btn" onClick={this.onToggleVideo(i)}
                                        title={keep ? t('youtubePack.preview.remove') : t('youtubePack.preview.restore')}
                                        aria-label={keep ? t('youtubePack.preview.remove') : t('youtubePack.preview.restore')}>
                                    <span className={`glyphicon ${keep ? 'glyphicon-remove' : 'glyphicon-repeat'}`}/>
                                </button>
                            </td>
                        </tr>;
                    })}
                    </tbody>
                </table>
            </div>
            <p className="youtube-pack-hint">{t('youtubePack.preview.kept', { count: kept, total: videos.length })}</p>
            <div className="youtube-pack-add">
                <label htmlFor="youtube-pack-more">{t('youtubePack.edit.addLinks')}</label>
                <div className="youtube-pack-with-listen">
                    <textarea id="youtube-pack-more" rows={2} value={moreLinks} placeholder={t('youtubePack.linksPlaceholder')}
                              onChange={e => this.setState({moreLinks: e.target.value, startError: null})} />
                    <button type="button" className="ui-btn" disabled={starting || parseLinks(moreLinks).length === 0} onClick={this.onAddLinks}>
                        <span className="glyphicon glyphicon-plus"/> {t('youtubePack.edit.add')}
                    </button>
                </div>
            </div>
            {problem && <p className="youtube-pack-error" role="alert">{t(problem)}</p>}
            {startError && <div className="youtube-pack-error" role="alert">{startError}</div>}
        </div>;
    }

    // The videos the pack does not have, and why; "Compléter le pack" asks again for those worth it
    renderMissing(result) {
        const { t } = this.props;
        const missing = missingVideos(result);
        if (missing.length === 0) {
            return null;
        }
        return <div className="youtube-pack-missing" role="status">
            <p><strong>{t('youtubePack.missing.title', { count: missing.length })}</strong></p>
            <ul>
                {missing.map(m => <li key={m.id} title={m.detail || ''}>
                    {m.title || m.id} <span className="youtube-pack-missing-reason">({t(`youtubePack.missing.reasons.${m.reason}`, { defaultValue: m.reason })})</span>
                </li>)}
            </ul>
            {canComplete(result) && <>
                <p className="youtube-pack-hint">{t('youtubePack.missing.completeHint')}</p>
                <button type="button" className="ui-btn youtube-pack-complete" onClick={() => this.onEditPack(result.path)}>
                    <span className="glyphicon glyphicon-download-alt"/> {t('youtubePack.missing.complete')}
                </button>
            </>}
        </div>;
    }

    renderJob() {
        const { t } = this.props;
        const { job, startError } = this.state;
        const percent = progressPercent(job);
        return <div className="youtube-pack-job">
            <p className="youtube-pack-step">
                <strong>{t(`youtubePack.steps.${job.step}`)}</strong>
                {isRunning(job) && job.total > 0 && <span> ({job.current}/{job.total})</span>}
                {isRunning(job) && job.currentTitle && <span className="youtube-pack-current" title={job.currentTitle}> {job.currentTitle}</span>}
            </p>
            <div className={`youtube-pack-progress ${job.state.toLowerCase()}`} role="progressbar" aria-valuemin={0} aria-valuemax={100} aria-valuenow={percent}>
                <div className="youtube-pack-progress-bar" style={{width: `${percent}%`}} />
                <span className="youtube-pack-progress-label">{percent} %</span>
            </div>
            {job.state === 'DONE' && <div className="youtube-pack-success" role="status">
                {job.result.updated
                    ? t('youtubePack.edit.done', { title: job.result.title, count: job.result.stories, reused: job.result.reused, path: job.result.path })
                    : t('youtubePack.done', { title: job.result.title, count: job.result.stories, path: job.result.path })}
                {job.result.silentTitles > 0 && <p>{t('youtubePack.silent', { count: job.result.silentTitles })}</p>}
                {job.result.blocked && <p>{t('youtubePack.blocked')}</p>}
            </div>}
            {job.state === 'DONE' && this.renderMissing(job.result)}
            {job.state === 'FAILED' && <div className="youtube-pack-error" role="alert">{t('youtubePack.failed', { message: errorText(t, job.error, job.message) })}</div>}
            {job.state === 'CANCELLED' && <div className="youtube-pack-error" role="status">{t('youtubePack.cancelled')}</div>}
            {job.warnings > 0 && <p className="youtube-pack-hint">{t('youtubePack.warnings', { count: job.warnings })}</p>}
            <pre className="youtube-pack-log">{lastLines(job, 12).join('\n')}</pre>
            {isRunning(job) && <p className="youtube-pack-hint">{t('youtubePack.background')}</p>}
            {startError && <div className="youtube-pack-error" role="alert">{startError}</div>}
        </div>;
    }

    renderDialog() {
        const { t } = this.props;
        const { job, tools, starting, form } = this.state;
        let content;
        let buttons;
        if (job) {
            content = this.renderJob();
            const preview = isPreviewJob(job);
            buttons = isRunning(job)
                ? [
                    { label: t('youtubePack.close'), onClick: this.onClose },
                    { label: job.cancelRequested ? t('youtubePack.cancelling')
                            : preview ? t('youtubePack.preview.cancel') : t('youtubePack.cancel'),
                      onClick: this.onCancel, disabled: job.cancelRequested === true }
                ]
                : preview || (job.state !== 'DONE' && this.state.preview)
                    // A preview that failed, or a creation from a preview that failed: back to it
                    ? [
                        { label: t('youtubePack.preview.back'), onClick: this.onBack },
                        { label: t('youtubePack.close'), onClick: this.onClose }
                    ]
                    : [
                        { label: t('youtubePack.another'), onClick: this.onAnother },
                        { label: t('youtubePack.close'), onClick: this.onClose }
                    ];
        } else if (this.state.loadingSource) {
            content = <p className="youtube-pack-checking">{t('youtubePack.edit.loading')}</p>;
            buttons = [{ label: t('youtubePack.close'), onClick: this.onClose }];
        } else if (this.state.preview) {
            content = this.renderPreview();
            const kept = keptVideos(this.state.preview).length;
            const editing = this.state.editing;
            buttons = [
                editing
                    ? { label: t('youtubePack.edit.cancel'), onClick: this.onAnother }
                    : { label: t('youtubePack.preview.backToForm'), onClick: this.onBackToForm },
                { label: t('youtubePack.close'), onClick: this.onClose },
                { label: starting ? t('youtubePack.starting')
                        : editing ? t('youtubePack.edit.update', { count: kept }) : t('youtubePack.preview.create', { count: kept }),
                  onClick: this.onCreate, disabled: starting || previewProblem(this.state.preview) !== null }
            ];
        } else {
            content = <div>{this.renderTools()}{this.renderForm()}</div>;
            const ready = !!tools && tools.ready === true && !(this.state.install && this.state.install.running);
            buttons = [
                { label: t('youtubePack.close'), onClick: this.onClose },
                { label: starting ? t('youtubePack.starting') : t('youtubePack.preview.analyse'), onClick: this.onAnalyse,
                  disabled: !ready || starting || formProblem(form, tools && tools.maxLinks) !== null }
            ];
        }
        return <Modal id="youtube-pack"
                      className="youtube-pack-modal"
                      title={this.state.editing && !job ? t('youtubePack.edit.dialogTitle') : t('youtubePack.dialogTitle')}
                      content={content}
                      buttons={buttons}
                      onClose={this.onClose}
        />;
    }

    render() {
        const { t } = this.props;
        const running = isRunning(this.state.job);
        return <>
            <button type="button" title={t('youtubePack.buttonTitle')}
                    className={`btn btn-default ui-btn youtube-pack-button ${running ? 'running' : ''}`}
                    onClick={this.onOpen}>
                <span className="glyphicon glyphicon-film"/> {running ? t('youtubePack.buttonRunning', { percent: progressPercent(this.state.job) }) : t('youtubePack.button')}
            </button>
            {this.state.open && this.renderDialog()}
        </>;
    }
}

const mapDispatchToProps = (dispatch, ownProps) => ({
    refreshLibrary: () => dispatch(actionRefreshLibrary(ownProps.t))
});

export default withTranslation()(
    connect(
        null,
        mapDispatchToProps
    )(YoutubePack)
);
