/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import React from 'react';
import {withTranslation} from 'react-i18next';

import {fetchEvergreenInfos, fetchSelfUpdateStatus, startSelfUpdate} from '../services/evergreen';

export const POLL_MS = 1000;
export const RESTART_POLL_MS = 2000;
// The new version normally answers within about twenty seconds; past this, the person is told what to do
export const RESTART_TIMEOUT_MS = 3 * 60 * 1000;

/**
 * "A new version is available", with a button that installs it: STUdio downloads it, restarts on it
 * by itself, and this page reloads once the new version answers. Where STUdio cannot update itself
 * (not started from a downloaded version, read-only folder), the GitHub link of the release instead.
 *
 * props: version (the new one), currentVersion, url (the release page on GitHub)
 */
export class UpdateToast extends React.Component {

    state = {
        phase: 'offer',     // offer, starting, downloading, installing, restarting, slow, failed
        supported: true,
        reason: null,
        done: 0,
        total: -1,
        error: null
    };

    componentDidMount() {
        this.mounted = true;
        fetchSelfUpdateStatus()
            .then(status => {
                if (!this.mounted) return;
                this.setState({supported: !!status.supported, reason: status.reason || null});
                // An update started before this page was (re)loaded: follow it
                if (['DOWNLOADING', 'EXTRACTING', 'RESTARTING'].includes(status.state)) {
                    this.follow(status);
                }
            })
            .catch(() => {
                // An older backend without the one-click update: the link only
                if (this.mounted) this.setState({supported: false});
            });
    }

    componentWillUnmount() {
        this.mounted = false;
        clearTimeout(this.timer);
    }

    later(fn, ms) {
        clearTimeout(this.timer);
        if (this.mounted) this.timer = setTimeout(fn, ms);
    }

    start = (e) => {
        if (e) {
            e.preventDefault();
            e.stopPropagation();
        }
        this.setState({phase: 'starting', error: null});
        startSelfUpdate()
            .then(status => this.follow(status))
            .catch(err => this.mounted && this.setState({phase: 'failed', error: err.message}));
    };

    follow(status) {
        if (!this.mounted) return;
        switch (status.state) {
            case 'DOWNLOADING':
                this.setState({phase: 'downloading', done: status.done || 0, total: status.total});
                break;
            case 'EXTRACTING':
                this.setState({phase: 'installing'});
                break;
            case 'RESTARTING':
                this.setState({phase: 'restarting'});
                this.restartedAt = Date.now();
                this.later(() => this.waitForNewVersion(), RESTART_POLL_MS);
                return;
            case 'FAILED':
                this.setState({phase: 'failed', error: status.error});
                return;
            default:
                return;
        }
        this.later(() => fetchSelfUpdateStatus()
            .then(s => this.follow(s))
            // STUdio already gone: it is restarting
            .catch(() => this.follow({state: 'RESTARTING'})), POLL_MS);
    }

    waitForNewVersion() {
        fetchEvergreenInfos()
            .then(infos => {
                if (infos && infos.version && infos.version !== this.props.currentVersion) {
                    window.location.reload();
                    return;
                }
                this.again();
            })
            .catch(() => this.again());
    }

    again() {
        if (!this.mounted) return;
        if (Date.now() - this.restartedAt > RESTART_TIMEOUT_MS) {
            this.setState({phase: 'slow'});
        }
        this.later(() => this.waitForNewVersion(), RESTART_POLL_MS);
    }

    render() {
        const {t, version, url} = this.props;
        const {phase, supported, reason, done, total, error} = this.state;
        const link = <a href={url} target="_blank" rel="noopener noreferrer">{t('toasts.evergreen.fetched.newRelease.link', {version})}</a>;
        const percent = total > 0 ? Math.min(100, Math.round(done * 100 / total)) : null;
        return <div className="update-toast" onClick={e => e.stopPropagation()}>
            <p>{t('toasts.evergreen.fetched.newRelease.label')} <strong>{version}</strong></p>
            {phase === 'offer' && supported &&
                <p><button type="button" className="btn btn-primary btn-sm" onClick={this.start}>
                    {t('toasts.evergreen.update.button', {version})}
                </button></p>}
            {phase === 'offer' && supported && <p><small>{t('toasts.evergreen.update.hint')}</small></p>}
            {phase === 'offer' && !supported && reason && <p><small>{reason}</small></p>}
            {phase === 'starting' && <p>{t('toasts.evergreen.update.starting')}</p>}
            {phase === 'downloading' && <p>{t('toasts.evergreen.update.downloading')}{percent !== null && ` ${percent} %`}</p>}
            {phase === 'installing' && <p>{t('toasts.evergreen.update.installing')}</p>}
            {phase === 'restarting' && <p>{t('toasts.evergreen.update.restarting')}</p>}
            {phase === 'slow' && <p>{t('toasts.evergreen.update.slow')}</p>}
            {phase === 'failed' && <p>{t('toasts.evergreen.update.failed', {error: String(error || '').replace(/[.\s]+$/, '')})}</p>}
            {phase === 'failed' && supported &&
                <p><button type="button" className="btn btn-default btn-sm" onClick={this.start}>{t('toasts.evergreen.update.retry')}</button></p>}
            {(!supported || phase === 'failed' || phase === 'slow') && <p>{link}</p>}
        </div>;
    }
}

export default withTranslation()(UpdateToast);
