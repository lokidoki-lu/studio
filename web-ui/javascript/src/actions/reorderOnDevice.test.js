/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/*
 * A reordering written to the device puts the packs listed in the new order, without reading every
 * pack of the device again (which walked the whole card after each move).
 */

import {actionReorderOnDevice, orderedPacks} from './index';
import {fetchDeviceInfos, fetchDevicePacks, reorderPacks} from '../services/device';

jest.mock('react-toastify', () => {
    const toast = jest.fn(() => 'toast-id');
    toast.update = jest.fn();
    toast.error = jest.fn();
    toast.TYPE = {SUCCESS: 'success', ERROR: 'error'};
    return {toast};
});
jest.mock('../services/device', () => ({
    fetchDeviceInfos: jest.fn(),
    fetchDevicePacks: jest.fn(),
    reorderPacks: jest.fn(),
    addFromLibrary: jest.fn(),
    removeFromDevice: jest.fn(),
    addToLibrary: jest.fn(),
    fetchTransfer: jest.fn()
}));

const t = key => key;
const A = {uuid: 'aaaa', title: 'A'};
const B = {uuid: 'bbbb', title: 'B'};
const C = {uuid: 'cccc', title: 'C'};

function run(uuids, packs) {
    const dispatched = [];
    const dispatch = action => {
        dispatched.push(action);
        return typeof action === 'function' ? action(dispatch, getState) : action;
    };
    const getState = () => ({device: {packs}});
    return actionReorderOnDevice(uuids, t)(dispatch, getState).then(() => dispatched);
}

describe('orderedPacks', () => {
    it('puts the packs in the order of the uuids, regardless of case', () => {
        expect(orderedPacks([A, B, C], ['CCCC', 'aaaa', 'bbbb'])).toEqual([C, A, B]);
    });
    it('gives up when the uuids do not list the same packs', () => {
        expect(orderedPacks([A, B, C], ['cccc', 'aaaa'])).toBeNull();
        expect(orderedPacks([A, B], ['cccc', 'aaaa'])).toBeNull();
        expect(orderedPacks([A, B], ['aaaa', 'aaaa'])).toBeNull();
    });
});

describe('actionReorderOnDevice', () => {
    beforeEach(() => jest.clearAllMocks());

    it('shows the new order without reading the device again', async () => {
        reorderPacks.mockResolvedValue({success: true});
        const dispatched = await run(['cccc', 'aaaa', 'bbbb'], [A, B, C]);
        expect(reorderPacks).toHaveBeenCalledWith(['cccc', 'aaaa', 'bbbb']);
        expect(dispatched).toContainEqual({type: 'SET_DEVICE_PACKS', packs: [C, A, B]});
        expect(fetchDevicePacks).not.toHaveBeenCalled();
        expect(fetchDeviceInfos).not.toHaveBeenCalled();
    });

    it('reads the device again when the order failed', async () => {
        reorderPacks.mockRejectedValue(new Error('io'));
        fetchDeviceInfos.mockResolvedValue({plugged: true, uuid: 'dev'});
        fetchDevicePacks.mockResolvedValue([A, B, C]);
        await run(['cccc', 'aaaa', 'bbbb'], [A, B, C]);
        await new Promise(resolve => setTimeout(resolve, 0));
        expect(fetchDevicePacks).toHaveBeenCalled();
    });
});
