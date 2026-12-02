/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/*
 * The one-click update in the "new version" toast, with the backend replaced by simulations.
 */

import React from 'react';
import ReactDOM from 'react-dom';
import {act} from 'react-dom/test-utils';

import {UpdateToast, POLL_MS, RESTART_POLL_MS} from './UpdateToast';
import {fetchEvergreenInfos, fetchSelfUpdateStatus, startSelfUpdate} from '../services/evergreen';

jest.mock('../services/evergreen', () => ({
    fetchEvergreenInfos: jest.fn(),
    fetchSelfUpdateStatus: jest.fn(),
    startSelfUpdate: jest.fn()
}));

const t = (key, values) => values ? `${key} ${JSON.stringify(values)}` : key;

let container;
const originalLocation = window.location;

beforeEach(() => {
    jest.useFakeTimers();
    container = document.createElement('div');
    document.body.appendChild(container);
    delete window.location;
    window.location = {reload: jest.fn()};
});

afterEach(() => {
    ReactDOM.unmountComponentAtNode(container);
    container.remove();
    window.location = originalLocation;
    jest.useRealTimers();
    jest.resetAllMocks();
});

const flush = async () => {
    // Settles the promises of the simulated backend
    for (let i = 0; i < 5; i++) {
        await act(async () => { await Promise.resolve(); });
    }
};

const render = async () => {
    act(() => {
        ReactDOM.render(<UpdateToast t={t} version="0.4.7" currentVersion="0.4.6" url="https://github.com/x/releases/tag/0.4.7"/>, container);
    });
    await flush();
};

const button = () => container.querySelector('button');

test('offers the button, then downloads, restarts and reloads the page on the new version', async () => {
    fetchSelfUpdateStatus.mockResolvedValueOnce({supported: true, state: 'IDLE'});
    await render();
    expect(button().textContent).toContain('toasts.evergreen.update.button');

    startSelfUpdate.mockResolvedValueOnce({supported: true, state: 'DOWNLOADING', done: 0, total: 200});
    fetchSelfUpdateStatus.mockResolvedValueOnce({supported: true, state: 'DOWNLOADING', done: 100, total: 200});
    act(() => { button().click(); });
    await flush();
    expect(container.textContent).toContain('toasts.evergreen.update.downloading');

    await act(async () => { jest.advanceTimersByTime(POLL_MS); });
    await flush();
    expect(container.textContent).toContain('50 %');

    // STUdio goes away while restarting: the status request fails
    fetchSelfUpdateStatus.mockRejectedValueOnce(new Error('STUdio ne répond pas'));
    await act(async () => { jest.advanceTimersByTime(POLL_MS); });
    await flush();
    expect(container.textContent).toContain('toasts.evergreen.update.restarting');

    fetchEvergreenInfos.mockRejectedValueOnce(new Error('STUdio ne répond pas'));
    await act(async () => { jest.advanceTimersByTime(RESTART_POLL_MS); });
    await flush();
    expect(window.location.reload).not.toHaveBeenCalled();

    fetchEvergreenInfos.mockResolvedValueOnce({version: '0.4.7'});
    await act(async () => { jest.advanceTimersByTime(RESTART_POLL_MS); });
    await flush();
    expect(window.location.reload).toHaveBeenCalled();
});

test('a refusal is shown, with the GitHub link and a retry', async () => {
    fetchSelfUpdateStatus.mockResolvedValueOnce({supported: true, state: 'IDLE'});
    await render();
    startSelfUpdate.mockRejectedValueOnce(new Error('Un transfert vers la Lunii est en cours.'));
    act(() => { button().click(); });
    await flush();
    expect(container.textContent).toContain('toasts.evergreen.update.failed');
    expect(container.textContent).toContain('Un transfert vers la Lunii est en cours"');
    expect(button().textContent).toBe('toasts.evergreen.update.retry');
    expect(container.querySelector('a').href).toBe('https://github.com/x/releases/tag/0.4.7');
});

test('where STUdio cannot update itself, only the link and the reason', async () => {
    fetchSelfUpdateStatus.mockResolvedValueOnce({supported: false, reason: 'Dossier non modifiable', state: 'IDLE'});
    await render();
    expect(button()).toBeNull();
    expect(container.textContent).toContain('Dossier non modifiable');
    expect(container.querySelector('a')).not.toBeNull();
});

test('an older backend without the update: the link only', async () => {
    fetchSelfUpdateStatus.mockRejectedValueOnce(new Error('Not Found'));
    await render();
    expect(button()).toBeNull();
    expect(container.querySelector('a')).not.toBeNull();
});
