/**
 * inject.js tests — the injected layer, exercised against a simulated page.
 *
 * inject.js runs inside someone else's production SPA at document-start, and a
 * bug there breaks the user's page rather than merely losing a log line. None of
 * that can be checked on a device without Android, so the page environment is
 * faked here: a minimal EventTarget/Document/Window tree, a MutationObserver
 * whose batches are delivered by hand, and a matchMedia that a test can flip.
 *
 * The layer is a thin shell now: no WebSocket hook, no protocol client, no
 * heartbeat, no watchdog, no notification locator. What is covered here is
 * exactly what is left — the idempotency guard, the page log sink, the scrollbar
 * stand-in (CSS + overlay bar geometry), the header refresh button, the
 * page-state / version-gate reports and the read-only `__zcodeShellDiag` probes.
 */
'use strict';

const test = require('node:test');
const assert = require('node:assert');
const path = require('node:path');

// 3.17.1 把页面手机壳的断点收窄成三条件，壳的 NARROW_QUERY 必须逐字跟着它。
const NARROW_QUERY = '(max-width: 767px) and (hover: none) and (pointer: coarse)';
const DARK_QUERY = '(prefers-color-scheme: dark)';

const INJECT_PATH = path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'inject.js');

// ---------------------------------------------------------------------------
// simulated page environment
// ---------------------------------------------------------------------------

function FakeEventTarget() {
    this._listeners = Object.create(null);
}

FakeEventTarget.prototype.addEventListener = function (type, listener) {
    (this._listeners[type] || (this._listeners[type] = [])).push(listener);
};

FakeEventTarget.prototype.removeEventListener = function (type, listener) {
    const list = this._listeners[type];
    if (list) {
        this._listeners[type] = list.filter((fn) => fn !== listener);
    }
};

FakeEventTarget.prototype.dispatchEvent = function (event) {
    const list = this._listeners[event.type];
    if (list) {
        for (const listener of list.slice()) {
            listener.call(this, event);
        }
    }
    return true;
};

class FakeElement extends FakeEventTarget {
    constructor(tagName) {
        super();
        this.nodeType = 1;
        this.tagName = String(tagName).toUpperCase();
        this.children = [];
        this.parentElement = null;
        this.style = {};
        this.innerHTML = '';
        this.className = '';
        this._text = '';
        this._attributes = Object.create(null);
        this.isConnected = true;
        // 真实 DOM 里任何元素都有 rect；默认"可见且贴顶"，需要测离屏/零高的用例覆写它。
        this._rect = {top: 0, bottom: 100, height: 100, left: 0, right: 100, width: 100};
        this.scrollTop = 0;
        this.scrollHeight = 100;
        this.clientHeight = 100;
        this.offsetWidth = 100;
        this.clientWidth = 100;
    }

    getBoundingClientRect() {
        return this._rect;
    }

    get childElementCount() {
        return this.children.length;
    }

    get textContent() {
        if (this.children.length === 0) {
            return this._text;
        }
        return this._text + this.children.map((child) => child.textContent).join('');
    }

    set textContent(value) {
        this._text = value;
        this.children = [];
    }

    setAttribute(name, value) {
        this._attributes[name] = value;
    }

    getAttribute(name) {
        return name in this._attributes ? this._attributes[name] : null;
    }

    hasAttribute(name) {
        return name in this._attributes;
    }

    appendChild(child) {
        child.parentElement = this;
        this.children.push(child);
        return child;
    }

    insertBefore(child, before) {
        const idx = this.children.indexOf(before);
        child.parentElement = this;
        if (idx < 0) {
            this.children.push(child);
        } else {
            this.children.splice(idx, 0, child);
        }
        return child;
    }

    get firstElementChild() {
        return this.children[0] || null;
    }

    get previousElementSibling() {
        const parent = this.parentElement;
        if (!parent) {
            return null;
        }
        const idx = parent.children.indexOf(this);
        return idx > 0 ? parent.children[idx - 1] : null;
    }

    /** Depth-first walk over this element's descendants. */
    descendants() {
        const out = [];
        const walk = (node) => {
            for (const child of node.children) {
                out.push(child);
                walk(child);
            }
        };
        walk(this);
        return out;
    }
}

class FakeDocument extends FakeEventTarget {
    constructor() {
        super();
        // document-start: the script must run before the document is parsed.
        this.readyState = 'loading';
        this.body = new FakeElement('body');
        this.head = new FakeElement('head');
    }

    createElement(tag) {
        return new FakeElement(tag);
    }

    /** Selectors this layer actually uses: single class and bare attribute. */
    querySelectorAll(selector) {
        const root = this.documentElement || this.body;
        if (typeof selector !== 'string') {
            return [];
        }
        const singleClass = /^\.([A-Za-z0-9_-]+)$/.exec(selector);
        if (singleClass) {
            return this.getElementsByClassName(singleClass[1]);
        }
        const attrOnly = /^\[([A-Za-z0-9_-]+)\]$/.exec(selector);
        if (attrOnly) {
            return root.descendants().filter((el) => el.hasAttribute(attrOnly[1]));
        }
        return [];
    }

    querySelector(selector) {
        const out = this.querySelectorAll(selector);
        return out.length ? out[0] : null;
    }

    getElementsByClassName(name) {
        const root = this.documentElement || this.body;
        return root.descendants().filter((el) =>
            String(el.getAttribute('class') || '').split(/\s+/).indexOf(name) >= 0);
    }
}

/**
 * Minimal MutationObserver: records its targets and lets a test deliver one
 * batch by hand. `noObserver` reproduces the degraded engine where the API is
 * missing altogether.
 */
class FakeMutationObserver {
    constructor(callback) {
        this.callback = callback;
        this.targets = [];
        FakeMutationObserver.instances.push(this);
    }

    observe(target, options) {
        this.targets.push({target, options});
    }

    disconnect() {
        this.targets = [];
    }

    /** Test helper: run the callback once for every live observer. */
    static fire() {
        for (const observer of FakeMutationObserver.instances.slice()) {
            observer.callback([], observer);
        }
    }
}

FakeMutationObserver.instances = [];

/**
 * matchMedia stand-in: one instance per query, so a test can flip `matches` and
 * have the change listeners fire — which is how rotation / a system theme switch
 * reach the script.
 */
class FakeMediaQueryList {
    constructor(query, matches) {
        this.query = query;
        this.matches = matches;
        this.listeners = [];
    }

    addEventListener(type, listener) {
        if (type === 'change') {
            this.listeners.push(listener);
        }
    }

    removeEventListener(type, listener) {
        this.listeners = this.listeners.filter((fn) => fn !== listener);
    }

    setMatches(matches) {
        this.matches = matches;
        for (const listener of this.listeners.slice()) {
            listener({matches});
        }
    }
}

class FakeWindow extends FakeEventTarget {}

const SHELL_GLOBALS = [
    '__zcodeShellInstalled',
    '__zcodeShellReportPageState',
    '__zcodeShellPageStateHooked',
    '__zcodeShellDiag'
];

function setupPage(options) {
    const opts = options || {};
    const previous = new Map();
    const install = (name, value) => {
        if (!previous.has(name)) {
            previous.set(name, name in globalThis ? globalThis[name] : undefined);
        }
        globalThis[name] = value;
    };

    for (const name of SHELL_GLOBALS) {
        delete globalThis[name];
    }
    FakeMutationObserver.instances = [];

    const document = new FakeDocument();
    const window = new FakeWindow();
    window.devicePixelRatio = 1;
    const posts = [];
    let configCalls = 0;

    install('EventTarget', FakeEventTarget);
    install('Document', FakeDocument);
    install('Window', FakeWindow);
    install('document', document);
    install('window', window);
    install('location', {href: opts.href || 'https://zcode.z.ai/remote/v4', reload() {}});
    install('getComputedStyle', () => ({getPropertyValue: () => ''}));
    // A page that already owns `window.zcode.log` must keep it (inject.js never
    // overwrites an existing sink); every other test starts without one.
    install('zcode', opts.zcode);
    // The native bridge only ever exposes postMessage: a config() call would be
    // a contract violation, so this one records (and refuses) any attempt.
    install('ZCodeShell', {
        postMessage(json) {
            posts.push(JSON.parse(json));
        },
        config() {
            configCalls += 1;
            throw new Error('ZCodeShell.config() 已移除，注入层不得调用');
        }
    });

    // requestAnimationFrame stand-in: frames only run when a test says so.
    const frames = [];
    install('requestAnimationFrame', (fn) => {
        frames.push(fn);
        return frames.length;
    });

    if (opts.sessionStorage) {
        install('sessionStorage', opts.sessionStorage);
    }
    if (opts.history) {
        install('history', opts.history);
    }

    // ---------------------------------------------------------------------
    // Opt-in page-state harness: documentElement + matchMedia + observer.
    // ---------------------------------------------------------------------
    const dom = {classes: Object.create(null)};
    let mediaQueries = [];
    let root = null;

    if (opts.pageState) {
        const buildRoot = () => {
            const html = new FakeElement('html');
            html.appendChild(document.body);
            document.documentElement = html;
            return html;
        };
        // `noDocumentElement` reproduces the document-start race: the script runs
        // before <html> exists and must retry rather than give up.
        root = opts.noDocumentElement ? null : buildRoot();

        /** Every element the page would have for a class, added/removed by name. */
        dom.set = (name, present) => {
            if (!root) {
                return;
            }
            const existing = document.getElementsByClassName(name);
            if (present && existing.length === 0) {
                const el = new FakeElement('div');
                el.setAttribute('class', name);
                root.appendChild(el);
            } else if (!present) {
                for (const el of existing) {
                    root.children = root.children.filter((child) => child !== el);
                }
            }
        };
        dom.setTheme = (theme) => {
            if (!root) {
                return;
            }
            if (theme === null) {
                delete root._attributes['data-zcode-browser-theme-surface'];
            } else {
                root.setAttribute('data-zcode-browser-theme-surface', theme);
            }
        };
        /** The class the page stamps on <html> for its own theme. */
        dom.setZaiTheme = (name) => {
            if (!root) {
                return;
            }
            const classes = String(root.getAttribute('class') || '')
                .split(/\s+/)
                .filter((cls) => cls && cls !== 'theme-zai-light' && cls !== 'theme-zai-dark');
            if (name) {
                classes.push(name);
            }
            if (classes.length > 0) {
                root.setAttribute('class', classes.join(' '));
            } else {
                delete root._attributes['class'];
            }
        };
        dom.materialiseRoot = () => {
            if (!root) {
                root = buildRoot();
            }
        };
        dom.root = () => root;

        const media = opts.media || {};
        install('matchMedia', (query) => {
            let mql = mediaQueries.find((candidate) => candidate.query === query);
            if (!mql) {
                mql = new FakeMediaQueryList(query, media[query] === true);
                mediaQueries.push(mql);
            }
            return mql;
        });
        if (!opts.noObserver) {
            install('MutationObserver', FakeMutationObserver);
        }
    }

    delete require.cache[require.resolve(INJECT_PATH)];
    require(INJECT_PATH);

    const teardown = () => {
        for (const [name, value] of previous) {
            if (value === undefined) {
                delete globalThis[name];
            } else {
                globalThis[name] = value;
            }
        }
        for (const name of SHELL_GLOBALS) {
            delete globalThis[name];
        }
    };

    return {
        document,
        window,
        posts,
        dom,
        mediaQueries,
        configCalls: () => configCalls,
        runFrames: () => {
            const pending = frames.splice(0, frames.length);
            for (const fn of pending) {
                fn(0);
            }
        },
        pendingFrames: () => frames.length,
        teardown
    };
}

const flush = () => new Promise((resolve) => setTimeout(resolve, 0));

function findPost(posts, event, predicate) {
    return posts.filter((p) => p.event === event && (!predicate || predicate(p.data)));
}

const pageStates = (posts) =>
    findPost(posts, 'pagestate').map((p) => p.data.state + '/' + p.data.theme);

/** A chat header row the way the page renders it: [back button, title, theme menu]. */
function stubChatHeader(page) {
    const theme = new FakeElement('button');
    theme.setAttribute('aria-haspopup', 'menu');
    theme.setAttribute('aria-label', '选择主题');
    theme.className = 'ghost icon-sm-classes';
    const row = new FakeElement('div');
    row.querySelectorAll = (sel) => (sel === 'button[aria-haspopup="menu"]' ? [theme] : []);
    row.appendChild(theme);
    const section = new FakeElement('section');
    section.setAttribute('data-mobile-page', 'chat');
    section.appendChild(row);
    const realQuery = page.document.querySelector.bind(page.document);
    page.document.querySelector = (sel) =>
        (sel === 'section[data-mobile-page="chat"]' ? section : realQuery(sel));
    return {section, row, theme};
}

function bootPageState(page) {
    page.dom.set('bg-background-win-alt', true);
    page.dom.setTheme('light');
    FakeMutationObserver.fire();
    return flush();
}

const refreshButtonsIn = (row) =>
    row.children.filter((child) => child.getAttribute('data-zcode-shell-refresh') === '1');

// ---------------------------------------------------------------------------
// 安装与幂等
// ---------------------------------------------------------------------------

test('the injected script is idempotent', () => {
    const page = setupPage();
    try {
        assert.strictEqual(globalThis.__zcodeShellInstalled, true, 'the guard flag is set');
        delete require.cache[require.resolve(INJECT_PATH)];
        require(INJECT_PATH);
        assert.strictEqual(findPost(page.posts, 'ready').length, 1,
            'the second install must bail out immediately');
    } finally {
        page.teardown();
    }
});

test('ready 帧带 href 与 documentId，且注入层从不调用 ZCodeShell.config()', () => {
    const page = setupPage();
    try {
        const ready = findPost(page.posts, 'ready');
        assert.strictEqual(ready.length, 1);
        assert.strictEqual(ready[0].data.href, 'https://zcode.z.ai/remote/v4');
        assert.strictEqual(typeof ready[0].data.documentId, 'string');
        assert.ok(ready[0].data.documentId.length > 0, 'the document identity is opaque but present');
        assert.strictEqual(page.configCalls(), 0,
            'config() 已从原生移除：注入层一次都不许调用');
    } finally {
        page.teardown();
    }
});

// ---------------------------------------------------------------------------
// 页面日志汇（window.zcode.log → pagelog）
// ---------------------------------------------------------------------------

test('页面日志汇：window.zcode.log 的 (level, args) 原样转成 pagelog 帧', () => {
    const page = setupPage();
    try {
        assert.strictEqual(typeof globalThis.zcode.log, 'function', 'the sink is installed');
        globalThis.zcode.log('warn', ['重连中', {event: 'reconnect', attempt: 2}, 42]);
        const frames = findPost(page.posts, 'pagelog');
        assert.strictEqual(frames.length, 1);
        assert.strictEqual(frames[0].data.level, 'warn');
        assert.deepStrictEqual(frames[0].data.args,
            ['重连中', '{"event":"reconnect","attempt":2}', '42'],
            'args are stringified, in order, and never dropped');
        assert.ok(findPost(page.posts, 'diag', (d) =>
            String(d.message).indexOf('页面日志汇已接通') === 0).length === 1,
            'the first line says the sink is live, exactly once');
    } finally {
        page.teardown();
    }
});

test('页面日志汇：页面自己已经提供的 window.zcode.log 绝不覆盖', () => {
    const calls = [];
    const page = setupPage({zcode: {log: (level, args) => calls.push([level, args])}});
    try {
        globalThis.zcode.log('info', ['页面的']);
        assert.deepStrictEqual(calls, [['info', ['页面的']]], 'the page sink is still the page sink');
        assert.strictEqual(findPost(page.posts, 'pagelog').length, 0);
    } finally {
        page.teardown();
    }
});

test('页面日志汇：洪峰保护按 30s 时间窗清零（不靠心跳），窗口过期后继续外发', () => {
    const page = setupPage();
    try {
        // 一个窗口内打满 60 条：全部外发。
        for (let i = 0; i < 60; i += 1) {
            globalThis.zcode.log('info', ['第' + i + '条']);
        }
        assert.strictEqual(findPost(page.posts, 'pagelog').length, 60, 'the window budget is 60');

        // 第 61 条落在同一个窗口里：被丢掉。
        globalThis.zcode.log('info', ['溢出']);
        assert.strictEqual(findPost(page.posts, 'pagelog').length, 60, 'a flood is capped');

        // 窗口过期（把时钟拨旧 31s，不引入任何定时器）：计数清零，继续外发。
        const realNow = Date.now;
        Date.now = () => realNow() + 31000;
        try {
            globalThis.zcode.log('info', ['新窗口']);
        } finally {
            Date.now = realNow;
        }
        const frames = findPost(page.posts, 'pagelog');
        assert.strictEqual(frames.length, 61, 'the next window logs again');
        assert.deepStrictEqual(frames[frames.length - 1].data.args, ['新窗口']);
    } finally {
        page.teardown();
    }
});

// ---------------------------------------------------------------------------
// §7 滚动条：CSS 归零 + 自绘悬浮条几何
// ---------------------------------------------------------------------------

test('滚动条 CSS：注入一条把轨道宽度归零的规则', () => {
    const page = setupPage();
    try {
        const styles = page.document.head.children.filter((el) =>
            el.getAttribute('data-zcode-shell') === 'scrollbar-width');
        assert.strictEqual(styles.length, 1, 'exactly one shell style element');
        const css = styles[0].textContent;
        assert.ok(css.indexOf('scrollbar-width:none!important') >= 0, 'standard property zeroed');
        assert.ok(css.indexOf('scrollbar-gutter:auto!important') >= 0, 'gutter reservation dropped');
        assert.ok(css.indexOf('*::-webkit-scrollbar{display:none!important;width:0!important') >= 0,
            'the page rail is gone, so the content box gets its width back');
    } finally {
        page.teardown();
    }
});

test('悬浮滚动条：滚动时画出轨道与滑块，几何与页面自己那条一致', () => {
    const page = setupPage();
    try {
        const scroller = new FakeElement('div');
        scroller._rect = {top: 0, bottom: 200, height: 200, left: 0, right: 363, width: 363};
        scroller.clientHeight = 200;
        scroller.scrollHeight = 800;
        scroller.clientWidth = 363;
        scroller.offsetWidth = 363;
        scroller.scrollTop = 300;
        page.document.body.appendChild(scroller);

        // `scroll` does not bubble but travels the capture path: one document
        // listener sees every scroller.
        const listeners = page.document._listeners.scroll || [];
        assert.strictEqual(listeners.length, 1, 'one capture listener on document');
        listeners[0]({target: scroller});
        assert.strictEqual(page.pendingFrames(), 1, 'the paint is deferred to a frame');
        page.runFrames();

        const bar = page.document.body.children.filter((el) =>
            el.getAttribute('data-zcode-shell') === 'scrollbar')[0];
        assert.ok(bar, 'the bar element exists only after something scrolled');
        assert.strictEqual(bar.style.position, 'fixed');
        assert.strictEqual(bar.style.pointerEvents, 'none', 'never a hit target');
        assert.strictEqual(bar.style.width, '14px', 'the page rail width');
        assert.strictEqual(bar.style.opacity, '1', 'visible while scrolling');
        assert.strictEqual(bar.style.height, '200px', 'the rail is the scroller height');

        const thumb = bar.children[0];
        assert.ok(thumb, 'the bar carries a thumb');
        assert.strictEqual(thumb.style.left, '3px', 'inset by the page thumb border');
        assert.strictEqual(thumb.style.right, '3px');
        assert.strictEqual(thumb.style.height, '50px', '200 * 200 / 800, floored at the page min');
        assert.strictEqual(thumb.style.transform, 'translate3d(0,75px,0)',
            'half way down the overflow (300 / 600)');
        assert.strictEqual(bar.style.transform, 'translate3d(349px,0px,0)',
            'right edge minus the rail width');

        const geometry = findPost(page.posts, 'diag', (d) =>
            String(d.message).indexOf('滚动条几何:') === 0);
        assert.strictEqual(geometry.length, 1, 'the geometry line is logged once per burst');
        assert.ok(String(geometry[0].data.message).indexOf('容器占宽=0') >= 0,
            'the container no longer pays for a rail');
        assert.ok(String(geometry[0].data.message).indexOf('滑块可见宽=8px') >= 0,
            '14px rail minus 3px inset on both sides');
    } finally {
        page.teardown();
    }
});

test('悬浮滚动条：没有纵向溢出的容器不画条', () => {
    const page = setupPage();
    try {
        const scroller = new FakeElement('div');
        scroller.clientHeight = 200;
        scroller.scrollHeight = 200;
        page.document.body.appendChild(scroller);
        (page.document._listeners.scroll || [])[0]({target: scroller});
        assert.strictEqual(page.pendingFrames(), 0, 'nothing to paint');
        assert.strictEqual(page.document.body.children.filter((el) =>
            el.getAttribute('data-zcode-shell') === 'scrollbar').length, 0);
    } finally {
        page.teardown();
    }
});

// ---------------------------------------------------------------------------
// §8 头部刷新按钮
// ---------------------------------------------------------------------------

test('刷新按钮：对话页头部注入在主题按钮左侧，样式克隆页面按钮', async () => {
    const page = setupPage({pageState: true, media: {[NARROW_QUERY]: true}});
    try {
        const {row, theme} = stubChatHeader(page);
        await bootPageState(page);

        const buttons = refreshButtonsIn(row);
        assert.strictEqual(buttons.length, 1, 'exactly one refresh button');
        assert.strictEqual(theme.previousElementSibling, buttons[0],
            'it sits immediately left of the theme trigger');
        assert.strictEqual(buttons[0].className, 'ghost icon-sm-classes',
            'the look is cloned from the page button, not hardcoded');
        assert.ok(buttons[0].getAttribute('aria-label'), 'it carries a label');

        // A second settled tick must not duplicate it.
        FakeMutationObserver.fire();
        await flush();
        assert.strictEqual(refreshButtonsIn(row).length, 1, 'still exactly one');
    } finally {
        page.teardown();
    }
});

test('刷新按钮：登录/授权页不注入（锚点存在时也只有这一条判据能挡住）', async () => {
    const surfaces = [
        'https://bigmodel.cn/login',
        'https://chat.z.ai/auth/oauth/authorize',
        'https://zcode.z.ai/web-remote/callback?code=redacted',
        // 4.0.0 起 OAuth 回调落在远控入口本身（4.2.0 取证：pathname=/remote/v4 + state/code）。
        'https://zcode.z.ai/remote/v4?state=abc&code=redacted',
    ];
    for (const href of surfaces) {
        const page = setupPage({pageState: true, media: {[NARROW_QUERY]: true}, href});
        try {
            const {row} = stubChatHeader(page);
            await bootPageState(page);
            assert.strictEqual(refreshButtonsIn(row).length, 0,
                'the anchor exists here, so only the auth guard can keep it out: ' + href);
        } finally {
            page.teardown();
        }
    }
});

// ---------------------------------------------------------------------------
// 版本闸门后的路由钉
// ---------------------------------------------------------------------------

test('闸门 replace 后的重钉：history.length === 1 也要钉，且标记用完即焚', () => {
    const store = new Map([['zcodeShellPinChat', '1']]);
    const sessionStorage = {
        getItem: (key) => (store.has(key) ? store.get(key) : null),
        setItem: (key, value) => store.set(key, String(value)),
    };
    const history = {
        length: 1,
        state: null,
        replaceState(state) {
            this.state = state;
        },
    };
    const page = setupPage({
        pageState: true,
        media: {},
        href: 'https://zcode.z.ai/remote/v4?app_version=4.2.0',
        history,
        sessionStorage
    });
    try {
        // 4.0.0 起返回按钮不再走 history.back()（改成 v('home') + replaceState），
        // 所以 length===1 时钉 state 不会废掉返回；旧守卫会让这次恢复白丢。
        assert.ok(history.state, 'history.state 应被钉上');
        assert.strictEqual(history.state.zcodeMobilePage, 'chat', '钉的是对话路由');
        assert.strictEqual(store.get('zcodeShellPinChat'), '', '标记用完即焚');
    } finally {
        page.teardown();
    }
});

// ---------------------------------------------------------------------------
// §6 页面视觉状态 / 版本闸门
// ---------------------------------------------------------------------------

test('pagestate 帧只含 state / theme / documentId（presentation 已随原生封面删除）', async () => {
    const page = setupPage({pageState: true, media: {[NARROW_QUERY]: true}});
    try {
        page.dom.set('zcode-boot-loading', true);
        page.dom.setTheme('light');
        FakeMutationObserver.fire();
        await flush();
        assert.deepStrictEqual(pageStates(page.posts), ['boot-shell/light'],
            'the unthemed boot shell is the first state');

        const frame = findPost(page.posts, 'pagestate')[0].data;
        assert.deepStrictEqual(Object.keys(frame).sort(), ['documentId', 'state', 'theme'],
            'no presentation field, and nothing else');

        page.dom.setZaiTheme('theme-zai-light');
        FakeMutationObserver.fire();
        await flush();
        assert.deepStrictEqual(pageStates(page.posts), ['boot-shell/light', 'boot/light']);

        const ready = findPost(page.posts, 'ready')[0].data;
        assert.strictEqual(findPost(page.posts, 'pagestate')[1].data.documentId, ready.documentId,
            'the document identity is the same one announced in ready');
    } finally {
        page.teardown();
    }
});

test('版本闸门：阻断式 modal 出现/消失各上报一次 versiongate 帧', async () => {
    const page = setupPage({pageState: true});
    try {
        const dialog = new FakeElement('dialog');
        const realQuery = page.document.querySelector.bind(page.document);
        page.document.querySelector = (sel) =>
            (sel === 'dialog[aria-labelledby="remote-version-title"][open]' ? dialog : realQuery(sel));

        page.dom.set('bg-background-win-alt', true);
        FakeMutationObserver.fire();
        await flush();
        assert.deepStrictEqual(findPost(page.posts, 'versiongate').map((p) => p.data.blocked), [true]);

        // 同一状态重复上报不刷屏。
        FakeMutationObserver.fire();
        await flush();
        assert.strictEqual(findPost(page.posts, 'versiongate').length, 1, 'deduped until it changes');

        page.document.querySelector = () => null;
        FakeMutationObserver.fire();
        await flush();
        assert.deepStrictEqual(findPost(page.posts, 'versiongate').map((p) => p.data.blocked),
            [true, false]);
    } finally {
        page.teardown();
    }
});

test('版本闸门：关闭态的常驻 <dialog> 不算阻断（[open] 判据）', async () => {
    const page = setupPage({pageState: true});
    try {
        page.document.querySelector = () => null;
        page.dom.set('bg-background-win-alt', true);
        FakeMutationObserver.fire();
        await flush();
        assert.strictEqual(findPost(page.posts, 'versiongate').length, 0,
            'a resident closed dialog must not arm the gate');
    } finally {
        page.teardown();
    }
});

// ---------------------------------------------------------------------------
// __zcodeShellDiag（原生侧只读探针）
// ---------------------------------------------------------------------------

test('__zcodeShellDiag("pagestate")：强制立刻上报一帧，返回 true', () => {
    const page = setupPage({pageState: true});
    try {
        const before = findPost(page.posts, 'pagestate').length;
        assert.strictEqual(globalThis.__zcodeShellDiag('pagestate'), true);
        const frames = findPost(page.posts, 'pagestate');
        assert.strictEqual(frames.length, before + 1,
            'the probe forces a frame even when nothing changed (token reset)');
        assert.deepStrictEqual(Object.keys(frames[frames.length - 1].data).sort(),
            ['documentId', 'state', 'theme']);

        // 状态没变也再报一次：原生回前台时必须拿到当前值。
        assert.strictEqual(globalThis.__zcodeShellDiag('pagestate'), true);
        assert.strictEqual(findPost(page.posts, 'pagestate').length, before + 2);
    } finally {
        page.teardown();
    }
});

test('__zcodeShellDiag("scrollbar")：打一行滚动条几何，返回 true', () => {
    const page = setupPage();
    try {
        assert.strictEqual(globalThis.__zcodeShellDiag('scrollbar'), true);
        const lines = findPost(page.posts, 'diag', (d) =>
            d.level === 'info' && String(d.message).indexOf('滚动条几何:') === 0);
        assert.strictEqual(lines.length, 1, 'exactly one geometry line');
        assert.ok(String(lines[0].data.message).indexOf('时间线=未找到') >= 0,
            '没有时间线容器时如实说"未找到"，不猜数字');
    } finally {
        page.teardown();
    }
});

test('__zcodeShellDiag(未知指令)：warn 一行并返回 false', () => {
    const page = setupPage();
    try {
        assert.strictEqual(globalThis.__zcodeShellDiag('kick_test'), false);
        const lines = findPost(page.posts, 'diag', (d) =>
            d.level === 'warn' && d.message === '未知诊断指令: kick_test');
        assert.strictEqual(lines.length, 1);
    } finally {
        page.teardown();
    }
});
