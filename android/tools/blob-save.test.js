'use strict';

const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const MANAGER_SOURCE = fs.readFileSync(
    path.join(__dirname, '..', 'app', 'src', 'main', 'java', 'com', 'zcode', 'remote', 'BlobSaveManager.kt'),
    'utf8',
);
const STREAM_SCRIPT = MANAGER_SOURCE.match(/val script = """([\s\S]*?)"""\.trimIndent\(\)/)[1]
    .replaceAll('${JSONObject.quote(token)}', JSON.stringify('token-1'))
    .replaceAll('${JSONObject.quote(url)}', JSON.stringify('blob:https://zcode.z.ai/1234-5678'));

const SCRIPT = fs.readFileSync(
    path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'blob-save.js'),
    'utf8',
);

function setup(anchorOverrides, bridgeOverrides) {
    const listeners = [];
    const calls = [];
    const anchor = Object.assign({
        nodeType: 1,
        tagName: 'A',
        href: 'blob:https://zcode.z.ai/1234-5678',
        download: 'wcx-v348.apk',
        hasAttribute(name) { return name === 'download'; },
    }, anchorOverrides || {});
    const context = {
        document: {
            addEventListener(type, listener, capture) {
                listeners.push({type, listener, capture});
            },
        },
        ZCodeShell: Object.assign({
            beginBlobSave(url, name, mime) {
                calls.push({url, name, mime});
                return 'token-1';
            },
        }, bridgeOverrides || {}),
    };
    vm.runInNewContext(SCRIPT, context, {filename: 'blob-save.js'});
    return {listeners, calls, anchor, context};
}

function click(harness, target) {
    const event = {
        target: target || harness.anchor,
        prevented: false,
        stopped: false,
        preventDefault() { this.prevented = true; },
        stopImmediatePropagation() { this.stopped = true; },
    };
    const installed = harness.listeners.find((item) => item.type === 'click');
    assert.ok(installed, '捕获阶段 click hook 必须安装');
    assert.strictEqual(installed.capture, true);
    installed.listener(event);
    return event;
}

test('blob download anchors are handed to the native bridge', () => {
    const harness = setup();
    const event = click(harness);
    assert.deepStrictEqual(harness.calls, [{
        url: 'blob:https://zcode.z.ai/1234-5678',
        name: 'wcx-v348.apk',
        mime: 'application/octet-stream',
    }]);
    assert.strictEqual(event.prevented, true);
    assert.strictEqual(event.stopped, true);
});

test('http links and anchors without download keep the page default', () => {
    for (const overrides of [
        {href: 'https://zcode.z.ai/a.apk'},
        {hasAttribute() { return false; }},
        {href: 'data:text/plain;base64,SGk='},
    ]) {
        const harness = setup(overrides);
        const event = click(harness);
        assert.strictEqual(harness.calls.length, 0);
        assert.strictEqual(event.prevented, false);
        assert.strictEqual(event.stopped, false);
    }
});

test('a rejected native save leaves the original download path intact', () => {
    const harness = setup(null, {beginBlobSave() { return ''; }});
    const event = click(harness);
    assert.strictEqual(event.prevented, false);
    assert.strictEqual(event.stopped, false);
});

test('a child inside the anchor is resolved to the anchor', () => {
    const harness = setup();
    harness.anchor.closest = function (selector) {
        assert.strictEqual(selector, 'a[download]');
        return harness.anchor;
    };
    const event = click(harness, {nodeType: 1, tagName: 'SPAN', closest: harness.anchor.closest});
    assert.strictEqual(harness.calls.length, 1);
    assert.strictEqual(event.prevented, true);
});

test('the hook is idempotent', () => {
    const harness = setup();
    vm.runInNewContext(SCRIPT, harness.context, {filename: 'blob-save.js'});
    assert.strictEqual(harness.listeners.length, 1);
});

function runStream(response) {
    const chunks = [];
    let finish = false;
    let cancel = false;
    let resolveDone;
    const done = new Promise((resolve) => { resolveDone = resolve; });
    const context = {
        fetch: async () => response,
        btoa: (binary) => Buffer.from(binary, 'latin1').toString('base64'),
        ZCodeShell: {
            appendBlobChunk(token, chunk) {
                assert.strictEqual(token, 'token-1');
                chunks.push(Buffer.from(chunk, 'base64'));
                return true;
            },
            finishBlobSave(token) {
                assert.strictEqual(token, 'token-1');
                finish = true;
                resolveDone();
            },
            cancelBlobSave() {
                cancel = true;
                resolveDone();
            },
        },
    };
    vm.runInNewContext(STREAM_SCRIPT, context, {filename: 'BlobSaveManager.stream.js'});
    return {done, chunks, state: () => ({finish, cancel})};
}

test('streamed blob bytes are split into bounded native chunks', async () => {
    const bytes = Uint8Array.from({length: 600 * 1024}, (_, index) => index % 251);
    let sent = false;
    const harness = runStream({
        ok: true,
        body: {
            getReader() {
                return {
                    async read() {
                        if (sent) return {done: true};
                        sent = true;
                        return {done: false, value: bytes};
                    },
                };
            },
        },
    });
    await harness.done;
    assert.deepStrictEqual(harness.state(), {finish: true, cancel: false});
    assert.strictEqual(harness.chunks.length, 3);
    for (const chunk of harness.chunks) assert.ok(chunk.length <= 256 * 1024);
    assert.deepStrictEqual(Buffer.concat(harness.chunks), Buffer.from(bytes));
});

test('blob fetch failure is cancelled instead of opening the picker', async () => {
    const harness = runStream({ok: false});
    await harness.done;
    assert.deepStrictEqual(harness.state(), {finish: false, cancel: true});
    assert.strictEqual(harness.chunks.length, 0);
});
