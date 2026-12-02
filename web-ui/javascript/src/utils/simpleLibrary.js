/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

/*
 * What the simplified library shows, worked out without rendering anything: one card per pack (all the
 * files of a pack, converted or not, are behind the same card), whether it is already on the device,
 * and the search, sort and "not on the device yet" filter, as in Lunii Pack's own library.
 */

import {matchingGroups} from "./librarySearch";

export const LIBRARY_MODE_FULL = 'full';
export const LIBRARY_MODE_SIMPLE = 'simple';
export const LOCAL_STORAGE_LIBRARY_MODE = 'libraryMode';

export const SIMPLE_SORTS = ['title', 'recent', 'size'];

/** The mode remembered in this browser, the full library when none is (or storage is unavailable). */
export function readLibraryMode(storage) {
    try {
        const store = storage === undefined ? window.localStorage : storage;
        const value = store && store.getItem(LOCAL_STORAGE_LIBRARY_MODE);
        return value === LIBRARY_MODE_SIMPLE ? LIBRARY_MODE_SIMPLE : LIBRARY_MODE_FULL;
    } catch (e) {
        return LIBRARY_MODE_FULL;
    }
}

/** Remembers the mode; a browser that refuses storage only loses the memory, not the switch. */
export function saveLibraryMode(mode, storage) {
    try {
        const store = storage === undefined ? window.localStorage : storage;
        if (store) {
            store.setItem(LOCAL_STORAGE_LIBRARY_MODE, mode === LIBRARY_MODE_SIMPLE ? LIBRARY_MODE_SIMPLE : LIBRARY_MODE_FULL);
        }
    } catch (e) {
        // Private browsing, blocked storage: the choice lasts until the page is reloaded
    }
}

/** A displayable title: the pack's own, or its uuid when it has none. */
export function packTitle(pack, uuid) {
    return pack && pack.title && pack.title !== 'MISSING_PACK_TITLE' ? pack.title : uuid;
}

/** One card of the simplified library, from a library group ({uuid, packs}). */
export function simpleItem(group, deviceUuids) {
    const packs = group.packs || [];
    const main = packs[0] || {};
    const sizes = packs.map(p => p.size).filter(size => typeof size === 'number' && size >= 0);
    return {
        uuid: group.uuid,
        group,
        title: packTitle(main, group.uuid),
        description: main.description || '',
        // A converted copy (FS, raw) may come first without a thumbnail: take the first one there is
        image: (packs.find(p => p.image) || {}).image || null,
        official: !!main.official,
        nightMode: !!main.nightModeAvailable,
        version: main.version,
        size: sizes.length > 0 ? sizes[0] : null,
        files: packs.length,
        timestamp: packs.reduce((latest, p) => Math.max(latest, p.timestamp || 0), 0),
        editable: packs.find(p => p.format === 'archive') || null,
        // The newest archive made from YouTube, which can be updated from its videos
        youtube: packs.find(p => p.format === 'archive' && p.youtube) || null,
        // Regardless of case: the device and story.json may not write the uuid alike
        onDevice: deviceUuids.some(uuid => String(uuid).toLowerCase() === String(group.uuid).toLowerCase())
    };
}

// Titles in the order of the language of the interface (undefined: the browser's)
const comparator = (sort, locale) => {
    switch (sort) {
        case 'recent':
            return (a, b) => b.timestamp - a.timestamp;
        case 'size':
            return (a, b) => (b.size || 0) - (a.size || 0);
        default: {
            let collator;
            try {
                collator = new Intl.Collator(locale || undefined, {numeric: true, sensitivity: 'base'});
            } catch (e) {
                // Not a language tag the browser knows
                collator = new Intl.Collator(undefined, {numeric: true, sensitivity: 'base'});
            }
            return (a, b) => collator.compare(a.title, b.title);
        }
    }
};

/**
 * The cards to show: the groups matching the search, optionally only those not on the device yet,
 * sorted. Never changes the arrays it is given.
 */
export function simpleItems(groups, devicePacks, {query = '', sort = 'title', notOnDevice = false, locale} = {}) {
    const deviceUuids = (devicePacks || []).map(p => String(p.uuid).toLowerCase());
    const items = matchingGroups(groups || [], query)
        .map(group => simpleItem(group, deviceUuids))
        .filter(item => !notOnDevice || !item.onDevice);
    return items.sort(comparator(sort, locale));
}

/** The uuids of the device after moving the pack at `index` by `delta` (-1 up, +1 down), or null. */
export function movedOrder(devicePacks, index, delta) {
    const uuids = (devicePacks || []).map(p => p.uuid);
    const target = index + delta;
    if (index < 0 || index >= uuids.length || target < 0 || target >= uuids.length) {
        return null;
    }
    [uuids[index], uuids[target]] = [uuids[target], uuids[index]];
    return uuids;
}

/**
 * The device packs in an order being prepared (uuids), before it is written to the device: the packs
 * it names first, in its order, then any pack it does not name (one sent meanwhile) where it was.
 * Without an order, the packs as they are.
 */
export function arrangedPacks(devicePacks, order) {
    const packs = devicePacks || [];
    if (!Array.isArray(order)) {
        return packs;
    }
    const byUuid = new Map(packs.map(p => [p.uuid, p]));
    const arranged = [];
    for (const uuid of order) {
        if (byUuid.has(uuid)) {
            arranged.push(byUuid.get(uuid));
            byUuid.delete(uuid);
        }
    }
    return arranged.concat(packs.filter(p => byUuid.has(p.uuid)));
}

/** The uuids with the one given moved to the position given (from 0, clamped), or null if absent. */
export function movedTo(uuids, uuid, position) {
    const from = uuids.indexOf(uuid);
    if (from === -1 || !Number.isFinite(position)) {
        return null;
    }
    const to = Math.max(0, Math.min(uuids.length - 1, Math.trunc(position)));
    const moved = uuids.slice();
    moved.splice(from, 1);
    moved.splice(to, 0, uuid);
    return moved;
}

/** Whether two lists of packs (or uuids) are in the same order. */
export function sameOrder(a, b) {
    const ua = (a || []).map(x => typeof x === 'string' ? x : x.uuid);
    const ub = (b || []).map(x => typeof x === 'string' ? x : x.uuid);
    return ua.length === ub.length && ua.every((u, i) => u === ub[i]);
}

/** The uuids of the device packs sorted by title, in the order of the interface's language. */
export function titleOrder(devicePacks, locale) {
    let collator;
    try {
        collator = new Intl.Collator(locale || undefined, { sensitivity: 'base', numeric: true });
    } catch (e) {
        collator = new Intl.Collator(undefined, { sensitivity: 'base', numeric: true });
    }
    return (devicePacks || [])
        .map(p => ({uuid: p.uuid, title: packTitle(p, p.uuid)}))
        .sort((a, b) => collator.compare(a.title, b.title))
        .map(p => p.uuid);
}

/** Share of the device storage in use, from 0 to 100, or null without storage figures. */
export function storagePercent(metadata) {
    const storage = metadata && metadata.storage;
    if (!storage || !(storage.size > 0)) {
        return null;
    }
    // Some drivers give only the free space
    const taken = typeof storage.taken === 'number' ? storage.taken
        : (typeof storage.free === 'number' ? storage.size - storage.free : NaN);
    if (!Number.isFinite(taken)) {
        return null;
    }
    return Math.min(100, Math.max(0, Math.round(100 * taken / storage.size)));
}
