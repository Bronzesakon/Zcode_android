/**
 * inject.js — document-start script installed into the ZCode remote page.
 *
 * This layer is a thin shell: the official page owns every piece of foreground
 * behaviour (its own transport, its own reconnect ladder, its own notifications).
 * Nothing here opens a socket, sends a frame, or writes to the page's state. What
 * is left is "界面贴合" (make the page fit the native window) plus "网页能力补齐"
 * (give the page the few things Android WebView cannot give it):
 *
 *   1. Report which visual state the page is in (boot / control view, narrow or
 *      wide, light or dark) so the native strip behind the status bar can take
 *      the matching fixed surface colour. Names only, never colours.
 *   2. Stand in for the page's scrollbar: zero its space-taking rail and draw an
 *      overlay bar, so the page's content is centred and the position indicator
 *      survives (Android WebView will not render overlay scrollbars itself).
 *   3. Sink the page's own logs: the production page reports every lifecycle
 *      event (subscribe/store/recovery) solely to `window.zcode?.log`, which
 *      nobody provided — here it becomes native log lines ("页面: …").
 *   4. Inject a refresh button into the chat page's own header, left of its
 *      theme-menu trigger with the trigger's own cloned styling, so a stuck
 *      conversation can be reloaded by hand (in-process reload keeps
 *      history.state, so the page returns to the current conversation). On the
 *      wide/desktop shell — where the mobile header never renders — it anchors
 *      to the workspace header's last menu button instead (mirrors the Harmony
 *      shell), and it is never injected on login/authorization surfaces.
 *   5. Re-pin `history.state` to the chat page after the page's own version gate
 *      does a `location.replace()` (which drops the state the page's back button
 *      and its "return to this conversation" logic both read).
 *   6. Expose __zcodeShellDiag(cmd) for the native side's read-only probes.
 *
 * Installed via WebViewCompat.addDocumentStartJavaScript, i.e. BEFORE any page
 * script runs, so the log sink and the CSS are in place before the page's own
 * bootstrap can report anything or lay itself out.
 *
 * Everything here is defensive. This script runs inside someone else's
 * production app shell: a thrown error could break their UI, so every entry
 * point is wrapped, and every failure degrades to "notify a bit less" rather
 * than "page is broken".
 */
(function () {
    'use strict';

    var G = typeof globalThis !== 'undefined' ? globalThis : window;
    if (G.__zcodeShellInstalled) {
        // Idempotent: addDocumentStartJavaScript can be installed more than
        // once across navigations in some WebView versions.
        return;
    }
    G.__zcodeShellInstalled = true;

    // 注入时机的取证行：document-start 跑进来时 document 必然还是 'loading'。
    // 若不是，说明这一次加载 document-start 没有生效（原生侧的 onPageStarted/
    // onPageFinished 补注接住了它）——根因线索直接进日志。
    if (typeof document !== 'undefined' && document.readyState !== 'loading') {
        var lateNote = '注入未在 document-start 生效，由加载期补注；本次文档的页面日志与界面注入可能不完整';
        try {
            if (G.ZCodeShell && typeof G.ZCodeShell.postMessage === 'function') {
                G.ZCodeShell.postMessage(JSON.stringify(
                    {event: 'diag', data: {level: 'warn', message: lateNote}}));
            }
        } catch (e) {}
    }

    var bridge = G.ZCodeShell || null;
    // Opaque per-document identity, so the native side can tell two documents apart.
    var pageDocumentId = Date.now().toString(36) + '-' + Math.random().toString(36).slice(2);

    // -----------------------------------------------------------------------
    // native bridge
    // -----------------------------------------------------------------------
    function post(event, data) {
        // 桥冷挂（审查2 Kotlin P2-1）：桥由原生的 onPageStarted 挂上，可能晚于
        // document-start。启动时捕获一次会让整份文档静默失联——每次 post 现查，
        // 拿到就缓存，拿不到就安静丢帧（下一条 post 再试）。
        if (!bridge || typeof bridge.postMessage !== 'function') {
            bridge = G.ZCodeShell || null;
        }
        if (!bridge || typeof bridge.postMessage !== 'function') {
            return;
        }
        try {
            bridge.postMessage(JSON.stringify({event: event, data: data}));
        } catch (e) {
            // Never let a bridge failure escape into the page.
        }
    }

    function diag(level, message) {
        post('diag', {level: level, message: message});
    }

    // -----------------------------------------------------------------------
    // 0. page log sink（window.zcode.log）
    //
    // 生产构建里，页面自己的日志出口只有一个：logger chunk 把 J.info/warn/error
    // 与 J.lifecycle.* 全部（且仅）投给 `window.zcode?.log?.(level, args)`，
    // console 在 PROD 被短路；而 WebView 里 window.zcode 原本不存在，所以页面
    // 对「我断了 / 我在重试」的全部自述一直在静默丢弃（docs/05 审计，2026-09-12）。
    // 这里供给一个最小 sink：把 (level, args) 原样转成 pagelog 消息交给原生日志。
    // 快照审计证实全 bundle 对 window.zcode 只有这一处可选调用，定义 {log} 无
    // 副作用；已存在时绝不覆盖。debug 级页面本来就不外发，无需过滤。
    // -----------------------------------------------------------------------
    var pagelogSeen = false;
    var pagelogWindowCount = 0;
    // 洪峰保护的窗口起点（毫秒）。心跳已删，这里改成**无定时器的时间窗**：
    // 每次记账前先看窗口是否过期，过期就原地清零——不留任何 setInterval/tick。
    var pagelogWindowStartedAt = 0;
    var PAGE_LOG_WINDOW_MS = 30000;
    var PAGE_LOG_WINDOW_MAX = 60;

    function describeLogArg(value) {
        if (value === null || value === undefined) {
            return String(value);
        }
        var type = typeof value;
        if (type === 'string') {
            return value.length > 400 ? value.substring(0, 400) + '…' : value;
        }
        if (type === 'number' || type === 'boolean') {
            return String(value);
        }
        try {
            var seen = [];
            var text = JSON.stringify(value, function (key, val) {
                if (val && typeof val === 'object') {
                    if (seen.indexOf(val) >= 0) {
                        return '[circular]';
                    }
                    seen.push(val);
                    if (seen.length > 8) {
                        return '[deep]';
                    }
                }
                return val;
            });
            if (typeof text === 'string') {
                return text.length > 400 ? text.substring(0, 400) + '…' : text;
            }
        } catch (e) {
            // fall through to String()
        }
        return String(value);
    }

    /** 页面日志里的机器可读事件名（args 里带 {event: …} 的那一项）。 */
    function pageLogEventName(args) {
        if (!args || typeof args.length !== 'number') {
            return null;
        }
        for (var i = 0; i < args.length; i += 1) {
            var a = args[i];
            if (a && typeof a === 'object' && typeof a.event === 'string') {
                return a.event;
            }
        }
        return null;
    }

    function installPageLogSink() {
        try {
            if (G.zcode && typeof G.zcode.log === 'function') {
                return;
            }
            if (!G.zcode || typeof G.zcode !== 'object') {
                G.zcode = {};
            }
            G.zcode.log = function (level, args) {
                try {
                    var now = Date.now();
                    if (now - pagelogWindowStartedAt > PAGE_LOG_WINDOW_MS) {
                        pagelogWindowStartedAt = now;
                        pagelogWindowCount = 0;
                    }
                    pagelogWindowCount += 1;
                    if (pagelogWindowCount > PAGE_LOG_WINDOW_MAX) {
                        return; // 洪峰保护：30s 窗口内超过 60 条就丢，窗口过期自动清零
                    }
                    if (!pagelogSeen) {
                        pagelogSeen = true;
                        diag('info', '页面日志汇已接通（window.zcode.log）');
                    }
                    var list = [];
                    if (args && typeof args.length === 'number') {
                        for (var i = 0; i < args.length && i < 6; i += 1) {
                            list.push(describeLogArg(args[i]));
                        }
                    }
                    post('pagelog', {level: String(level || 'info'), args: list});
                } catch (e) {
                    // 日志汇绝不能反过来打断页面
                }
            };
        } catch (e) {
            diag('warn', '页面日志汇安装失败: ' + e);
        }
    }
    installPageLogSink();

    function storeGet(key) {
        try {
            return G.sessionStorage ? G.sessionStorage.getItem(key) : null;
        } catch (e) {
            return null;
        }
    }

    function storeSet(key, value) {
        try {
            if (G.sessionStorage) {
                G.sessionStorage.setItem(key, value);
            }
        } catch (e) {
            // Storage can be denied; the in-memory stamp still bounds one load.
        }
    }

    /** 把 history.state 钉回对话页（页面自己"回到当前对话"的锚）。 */
    function pinChatRoute() {
        var st = (G.history && G.history.state) || null;
        if (st && st.zcodeMobilePage === 'chat') return;
        var next = {};
        if (st) {
            for (var k in st) {
                if (Object.prototype.hasOwnProperty.call(st, k)) next[k] = st[k];
            }
        }
        next.zcodeMobilePage = 'chat';
        G.history.replaceState(next, '');
    }

    /**
     * 「离开时在对话页」的**跨文档**记忆：3.17.1 的版本闸门用 `location.replace()`
     * 整页换 URL，新文档的 `history.state` 是空的。sessionStorage 在同一标签页内
     * 跨 navigation 存活，正好补这一格（原生不再提供任何"离开时在哪"的配置）。
     *
     * 自愈：页面自己从对话页回到首页时清掉（见 noteChatViewEntered），所以这个标记
     * 不会把用户永久钉在对话页。
     */
    var PIN_CHAT_KEY = 'zcodeShellPinChat';

    function pinnedBefore() {
        return storeGet(PIN_CHAT_KEY) === '1';
    }

    /**
     * 能不能钉：只要页面有 history 对象就钉。
     *
     * 历史（3.17.2，2026-11-05 真机）：对话页左上角返回按钮是
     * `if (L8(history.state)) { history.back(); return } v('home')`，`L8` 认的正是
     * `zcodeMobilePage === 'chat'`。冷启动时历史栈只有 1 条，钉了 state 会让按钮走
     * `history.back()` 而**无处可回**——于是这里曾加过 `history.length > 1` 守卫。
     *
     * **4.0.0 起该分支已删除**（`history.back()` 在主包命中 0；返回改成
     * `v('home')` + `replaceState`，2026-12-09 对 4.2.0 快照取证，见
     * docs/android/web-4.2.0-shell-compat-audit.md）。守卫因此失去前提，反而在
     * `length === 1` 时（闸门 `location.replace()` 之后正是这种情形）丢掉一次本可恢复的
     * 会话。现在恒为真：钉 state 只影响页面显示哪个视图，不再影响返回按钮。
     */
    function canPinChatRoute() {
        try {
            return !!(G.history && typeof G.history.length === 'number');
        } catch (e) {
            return false;
        }
    }

    if (pinnedBefore()) {
        // 闸门①：`location.replace()` 之后的新文档（state 已被清空），按上一次的
        // 决定重钉一次。幂等、成本就是一次 replaceState。
        //
        // **用完即焚**（2026-11-05）：标记只服务"上一次文档的闸门 replace"。
        // 不焚掉的话，登出→重新登录回到 /remote（同一标签页、sessionStorage 存活）
        // 会把用户直接拽进旧对话；换工作区同理。
        try {
            if (canPinChatRoute()) {
                pinChatRoute();
                diag('info', '版本闸门导航后重钉聊天路由（history.state 已被 replace 清空，标记已消费）');
            } else {
                // 拿不到 history：不钉，交给页面自己的默认路由。
                diag('info', '无 history 对象，放弃重钉聊天路由');
            }
            storeSet(PIN_CHAT_KEY, '');
        } catch (e) {
            diag('warn', '闸门导航后重钉聊天路由失败: ' + e);
        }
    }

    /**
     * Re-reports the page's visual state. Called on every return to the
     * foreground: the native strip behind the status bar must agree with the page
     * that is under it, and both the theme and the page's own breakpoint can have
     * changed while the app was away (a system theme switch does not mutate the
     * DOM, so the observer alone would miss it).
     */
    function reportPageState() {
        if (typeof G.__zcodeShellReportPageState === 'function') {
            G.__zcodeShellReportPageState();
        }
    }

    /**
     * 滚动条到底占了多少宽——"14px 有没有真的还回来"的**唯一硬判据**。
     *
     * 根文档量不出来：2026-09-15 真机基线是 `innerWidth == clientWidth == 363`
     * （dpr 3.5 下的 1272），根滚动条并不占位。占位的是页面自己那个内部滚动容器
     * （`[data-v4-timeline-scroll]`，class 里还带着 Tailwind 的
     * `[scrollbar-gutter:stable]`）——README 里"内容盒 1222 / 屏幕 1272"讲的就是它。
     *
     * 所以量它的 `offsetWidth - clientWidth`：归零前应为 **14**（正是网页自己的
     * `::-webkit-scrollbar{width:14px}`），归零后应为 **0**，同时它的宽度应从
     * 349 回到 363。这三个数字一出来，滚动条这件事就不必再靠截图争论。
     */
    function scrollbarReport() {
        try {
            var nodes = document.querySelectorAll('[data-v4-timeline-scroll]');
            if (!nodes || nodes.length === 0) {
                return ' 时间线=未找到';
            }
            var out = '';
            for (var i = 0; i < nodes.length && i < 2; i += 1) {
                var el = nodes[i];
                out += ' 时间线' + i + '=offsetW' + el.offsetWidth +
                    '/clientW' + el.clientWidth +
                    '/(滚动条占宽' + (el.offsetWidth - el.clientWidth) + ')';
            }
            return out;
        } catch (e) {
            return ' 时间线=测量失败';
        }
    }

    // 6. page visual state -> native status bar surface
    //
    // The app bar is gone; the strip behind the status bar is painted by the
    // native side with one of the remote page's own fixed surface colours, and
    // it must not read colours at runtime. So this layer reports NAMES: which
    // visual state the DOM is in, and which theme the page resolved for itself.
    // The native side looks both up in a table (core/PageBarColor.kt).
    //
    // The state is derived the way the page derives its own layout, not from the
    // device's screen size:
    //   * `.zcode-boot-loading`   the pre-rendered boot shell (React clears it on
    //                             its first commit) and every status page (KICKED,
    //                             takeover, pairing wait) — they all put the page
    //                             background at the top;
    //   * `theme-zai-light|dark`  on <html>: the class the page stamps for its own
    //                             theme. It is written by the bundle's TOP-LEVEL
    //                             IIFE, i.e. BEFORE React mounts, and it flips
    //                             `--color-background` at the same instant — so it
    //                             splits the boot shell in two: unthemed (the
    //                             `:root` neutral-50/900 fallback) and themed
    //                             (the same colour as the status pages). The
    //                             shell's mere presence cannot tell those apart;
    //   * `.bg-sidebar`           the web-remote shell's own navigation surface:
    //                             on narrow the sidebar panel is laid out as a
    //                             full-width top bar (`max-md:bg-sidebar`), on wide
    //                             it stays the left rail. Either way it is the
    //                             layer directly under the status bar, so it wins
    //                             over anything inside the content column — the
    //                             settings page, the workspace home and the chat
    //                             page all sit below it (3.17.1 快照实证：
    //                             WorkspaceShellLayout，2026-11-05);
    //   * `.bg-header`            the page's own title bar; in 3.17.1 it only
    //                             exists inside the narrow mobile shell, i.e. *below*
    //                             that navigation bar;
    //   * `.bg-background-win-alt` the desktop window frame. In the web-remote
    //                             route it is usually absent or zero-height, so it
    //                             is only the last geometric fallback.
    // Hence four names: 'boot-shell' (unthemed shell), 'boot' (themed shell, status
    // pages and any content surface that is plain `--color-background`),
    // 'main-header' (bg-header on top), 'main-surface' (the navigation surface /
    // left rail, i.e. `--color-sidebar`, on top).
    //
    // Theme: the page stamps `data-zcode-browser-theme-surface` on <html> when it
    // resolves its theme (inline bootstrap in index.html, `syncBrowserThemeSurface`),
    // which is authoritative — the page's theme can differ from the system's. The
    // prefers-color-scheme query is only the fallback, and the only signal that
    // exists while the boot shell is up.
    // -----------------------------------------------------------------------
    // 窄/宽判据**必须与页面一致**：3.17.1 已把手机壳的断点收窄成三条件
    // （主包 @3,226,116 `(max-width: 767px) and (hover: none) and (pointer: coarse)`）。
    // 只写宽度时，视口 ≤767px 但指针是 fine 的设备（折叠屏接鼠标、桌面模式、
    // WebView 被识别成精确指针）会让壳报 main-header、页面却按宽屏渲染 ⇒ 条带取错色。
    var NARROW_QUERY = '(max-width: 767px) and (hover: none) and (pointer: coarse)';
    var DARK_QUERY = '(prefers-color-scheme: dark)';

    function mediaMatches(query) {
        try {
            return !!(G.matchMedia && G.matchMedia(query).matches);
        } catch (e) {
            return false;
        }
    }

    /**
     * The class the page stamps on <html> for its own theme, written by the
     * bundle's top-level IIFE before React mounts. Read straight off the root
     * rather than through getElementsByClassName: a future theme-preview swatch
     * carrying the same class name would otherwise be mistaken for the page.
     */
    function hasZaiTheme() {
        try {
            var root = document.documentElement;
            var cls = root && root.getAttribute ? String(root.getAttribute('class') || '') : '';
            return cls.indexOf('theme-zai-light') >= 0 || cls.indexOf('theme-zai-dark') >= 0;
        } catch (e) {
            return false;
        }
    }

    /**
     * 是否存在「贴顶且真有面积」的某个表面类。
     *
     * `top <= 8` 是留给窗口圆角/1px 描边的容差；`height > 8` 顺手排除挂在别处的
     * 小装饰件（例如项目列表里 8px 的拖放圆点也带 bg-sidebar）。零样式读取，
     * 只用布局矩形——与鸿蒙那条判据同一思路。
     */
    function topSurfaceVisible(selector) {
        try {
            if (!document.querySelectorAll) {
                return false;
            }
            var nodes = document.querySelectorAll(selector);
            for (var i = 0; i < nodes.length; i++) {
                var rect = nodes[i].getBoundingClientRect();
                if (rect.height > 8 && rect.width > 0 && rect.top <= 8 && rect.bottom > 0) {
                    return true;
                }
            }
        } catch (e) {
            // rect 读不到就不猜：宁可落回整页背景色。
        }
        return false;
    }

    function pageStateName() {
        try {
            if (!document.documentElement) {
                return '';
            }
            var shell = document.getElementsByClassName('zcode-boot-loading').length > 0;
            if (shell) {
                // Unthemed shell falls back to the :root token; once themed it is the
                // same colour as every status page, so those two share one name.
                return hasZaiTheme() ? 'boot' : 'boot-shell';
            }
            // 状态栏正下方是谁，就报谁——取左上角（状态栏覆盖的最左一列）命中链，
            // 从命中元素往上找第一个「真正画了底色」的表面类：
            //   * `.bg-header`            页面自己的标题栏（窄屏对话页）→ main-header
            //   * `.bg-background-win-alt` 窗口外框：宽屏左栏/外壳、以及**设置页左列**
            //                             （68px 图标栏自身透明，露出的就是它）
            //                             → main-surface（#ECECEE/#2B2B2B）
            //   * `.bg-sidebar` / 侧栏面板 data 属性 → main-surface（同一色）
            //   * `.bg-background`        整页背景 → boot。
            // 设置页取左列色是用户 2026-11-05 明确口径（两次指正），优先于"面板占比"。
            // 命中链是几何事实，不是布局猜测；旧 WebView 没有 elementFromPoint 时退回矩形判据。
            var surface = topLeftSurfaceName();
            if (surface) {
                return surface;
            }
            if (topSurfaceVisible('[data-workspace-sidebar-panel]') ||
                topSurfaceVisible('.bg-sidebar')) {
                return 'main-surface';
            }
            if (topSurfaceVisible('.bg-header')) {
                return 'main-header';
            }
            var winAlt = document.querySelector
                ? document.querySelector('.bg-background-win-alt')
                : null;
            var winAltVisible = false;
            try {
                winAltVisible = !!(winAlt && winAlt.getBoundingClientRect().height > 0);
            } catch (e) {
                winAltVisible = false;
            }
            if (winAltVisible && !mediaMatches(NARROW_QUERY)) {
                return 'main-surface';
            }
            // 其余（窄屏首页/任务列表/引导/React 状态页）：整页 bg-background。
            return 'boot';
        } catch (e) {
            return '';
        }
    }

    /** 类名 token 判断（class 属性按空白切分，避免 `bg-background` 命中 `bg-background-win-alt`）。 */
    function classHas(el, token) {
        try {
            var cls = el && el.getAttribute ? String(el.getAttribute('class') || '') : '';
            return cls !== '' && (' ' + cls + ' ').indexOf(' ' + token + ' ') >= 0;
        } catch (e) {
            return false;
        }
    }

    /**
     * 左上角那一点真正露出来的表面，映射成状态名；认不出返回 ''。
     *
     * 从 `elementFromPoint(4, 6)` 起向上走：对话页第一个命中的是 `bg-header`，首页
     * 是整页 `bg-background`，宽屏左栏/外壳会走到 `bg-background-win-alt`。子元素
     * 自己画了别的东西时也自然由最近的表面类先命中。（设置页左轨透明，命中的是外层
     * 窗口外框，自然落到 main-surface，不需要单独的设置页分支。）
     */
    function topLeftSurfaceName() {
        var el = null;
        try {
            if (typeof document.elementFromPoint === 'function') {
                el = document.elementFromPoint(4, 6);
            }
        } catch (e) {
            el = null;
        }
        for (var depth = 0; el && depth < 40; depth++, el = el.parentElement) {
            if (classHas(el, 'bg-header')) {
                return 'main-header';
            }
            if (classHas(el, 'bg-background-win-alt')) {
                return 'main-surface';
            }
            if (classHas(el, 'bg-sidebar') || el.getAttribute('data-workspace-sidebar-panel') !== null) {
                return 'main-surface';
            }
            if (classHas(el, 'bg-background')) {
                return 'boot';
            }
        }
        return '';
    }

    function pageThemeName() {
        try {
            var root = document.documentElement;
            var stamped = root && root.getAttribute
                ? root.getAttribute('data-zcode-browser-theme-surface')
                : null;
            if (stamped === 'dark' || stamped === 'light') {
                return stamped;
            }
            // The same bootstrap also writes `style.colorScheme`, so a page that
            // is mid-boot still answers before the attribute lands.
            var inline = root && root.style ? String(root.style.colorScheme || '') : '';
            if (inline.indexOf('dark') >= 0) {
                return 'dark';
            }
            if (inline.indexOf('light') >= 0) {
                return 'light';
            }
        } catch (e) {
            // fall through to the media query below
        }
        return mediaMatches(DARK_QUERY) ? 'dark' : 'light';
    }

    var lastPageState = '';
    var pageStateScheduled = false;
    /**
     * 过渡帧补强（对齐鸿蒙后的唯一 Android 侧加法）：
     *
     * 判据是 DOM class / 几何，React 换视图的那一拍可能读到中间态（比如设置页刚卸载、
     * 对话页头还没挂），而此后若没有新的 DOM 变更，这个中间态就会一直留着——鸿蒙的
     * 固定色表也救不了"状态名本身读错"。状态/主题名一旦变化，150ms 后再扫一次：
     * 稳定了 token 去重会静默，没稳定就补报一次收尾状态。
     */
    var pageStateSettleTimer = 0;
    var pageStateDocument = document;
    var lastVersionGate = false;
    /** 上次真正扫描版本闸门 modal 的时刻（毫秒）。全文档属性选择器不便宜，必须限频。 */
    var versionGateProbedAt = 0;

    /**
     * 版本闸门③（TODO §3.1）：页面被「桌面版本已更新」的阻断式 modal 挡住时，
     * 它的 `isBlocked()` 会把一切 relay 发送与轻推门死——此时**重载只会让同一个
     * 对话框再来一次**（页面重载 → 版本仍不等 → 再弹）。
     *
     * 唯一稳定标识是那个 `<dialog>` 的 `aria-labelledby="remote-version-title"`
     * （主包 @6,955,657）。这里只读一次 DOM，跟着页面状态那一拍走（本来就要读 DOM）。
     */
    function versionGateBlocked() {
        try {
            // `[open]`（审查 P2-1）：`showModal()` 会不会把 `<dialog>` 留在 DOM 里关闭态，
            // 快照无法证明；`open` 属性只有真弹出时才在。判据收紧后不会漏报
            // （阻断态必然 open），却不会再被"常驻挂载的关闭 dialog"永久误判。
            return !!(document.querySelector &&
                document.querySelector('dialog[aria-labelledby="remote-version-title"][open]'));
        } catch (e) {
            return false;
        }
    }

    function pushPageState() {
        pageStateScheduled = false;
        // 闸门③：状态上报这一拍顺手探一次阻断式 modal，变化时才发一帧。
        // 原生据此**同步**决定"不重载"（<300ms 的交还预算耗不起一次 JS 往返）。
        //
        // 限频：`versionGateBlocked()` 是全文档属性选择器扫描，而这个函数在每次 DOM
        // 合并拍都会被调用（流式输出时很密）。**已阻断时每拍都扫**——那时页面被
        // `isBlocked()` 门死、DOM 基本不动，扫描很便宜，而"解除"必须立刻上报；
        // 未阻断时限频 1s（原生读缓存位，1s 的发现延迟不影响交还决策）。
        var probedAt = Date.now();
        if (lastVersionGate || probedAt - versionGateProbedAt >= 1000) {
            versionGateProbedAt = probedAt;
            var gate = versionGateBlocked();
            if (gate !== lastVersionGate) {
                lastVersionGate = gate;
                post('versiongate', {blocked: gate});
                diag(gate ? 'warn' : 'info',
                    gate ? '版本闸门阻断：页面停在「桌面版本已更新」，停止轻推与重载'
                        : '版本闸门已解除');
            }
        }
        var state = pageStateName();
        if (!state) {
            return;
        }
        var theme = pageThemeName();
        var token = state + '|' + theme;
        if (token === lastPageState) {
            return;
        }
        lastPageState = token;
        post('pagestate', {
            state: state, theme: theme, documentId: pageDocumentId
        });
        // 过渡帧补强：见 pageStateSettleTimer 的注释。
        if (!pageStateSettleTimer) {
            pageStateSettleTimer = setTimeout(function () {
                pageStateSettleTimer = 0;
                // 文档已经换掉（旧上下文的拍子）：这一拍作废，别把旧状态写进新页面。
                if (!G.document || G.document !== pageStateDocument) {
                    return;
                }
                schedulePageState();
            }, 150);
        }
    }

    /**
     * React renders in bursts, and the boot shell is removed in the same frame the
     * control view mounts — so coalesce to one report per settled tick instead of
     * one per mutation.
     */
    function schedulePageState() {
        if (pageStateScheduled) {
            return;
        }
        pageStateScheduled = true;
        setTimeout(function () {
            pushPageState();
            ensureHeaderRefreshButton();
        }, 0);
        noteChatViewEntered();
    }

    /**
     * 进对话的 DOM 视图信标：页面进入对话视图时会挂上 `[data-mobile-page="chat"]`。
     *
     * 原生核心移除后它只剩一个职责——**自愈**：用户真的从对话页回到首页/工作区
     * 概览时，清掉「离开时在对话页」的跨文档标记（见 PIN_CHAT_KEY），否则下一次
     * 整页导航（如版本闸门的 `location.replace()`）会把用户直接拽回旧对话。
     */
    var chatViewSeen = false;

    function noteChatViewEntered() {
        var has = false;
        try {
            has = !!document.querySelector('[data-mobile-page="chat"]');
        } catch (e) {
            return;
        }
        if (has === chatViewSeen) {
            return;
        }
        chatViewSeen = has;
        if (!has) {
            // 用户真的回到了首页/工作区概览：别再把这个标记留给下一次整页导航
            // （否则刷新一次就会被拽回对话页）。
            if (pinnedBefore()) {
                storeSet(PIN_CHAT_KEY, '');
            }
            return;
        }
        // 置位点：**必须**有人在对话页时把标记打上，否则闸门①的重钉永远不成立。
        // 曾经这行在「原生告知离开时在对话 + 启动前钉路由」那一支里，该支随原生核心
        // 删除后，标记变成只清不置的死状态（2026-12-09 审计发现）。现在改由**页面自己的
        // 事实**置位：DOM 上出现对话视图就打标记，离开就清（见上）。语义仍"用完即焚"：
        // 闸门 replace 后的新文档重钉一次即清，之后若用户仍在对话页，下一拍会重新打上。
        if (!pinnedBefore()) {
            storeSet(PIN_CHAT_KEY, '1');
        }
        diag('debug', '进入对话视图（DOM 信标）');
    }

    function watchMedia(query) {
        try {
            var mq = G.matchMedia && G.matchMedia(query);
            if (!mq) {
                return;
            }
            var handler = function () {
                schedulePageState();
            };
            if (mq.addEventListener) {
                mq.addEventListener('change', handler);
            } else if (mq.addListener) {
                mq.addListener(handler);
            }
        } catch (e) {
            // An old engine without matchMedia simply keeps the last state.
        }
    }

    /**
     * Rotation, split screen and foldables cross the page's breakpoint without
     * any DOM mutation, so the query itself is watched as well; a theme switch
     * does mutate the attribute and is caught by the observer.
     */
    function installPageStateReporter() {
        if (G.__zcodeShellPageStateHooked) {
            return;
        }
        if (!document.documentElement) {
            // document-start can land before <html> exists — the same race
            // installScrollbarWidth guards against. Returning here without a
            // retry would be silent and total: the status bar would never follow
            // the page for the whole life of the document. (Observed working on
            // WebView 154, where the element is already there, which is exactly
            // why this must not depend on that.)
            document.addEventListener('DOMContentLoaded', installPageStateReporter);
            return;
        }
        G.__zcodeShellPageStateHooked = true;
        if (G.MutationObserver) {
            try {
                new G.MutationObserver(schedulePageState).observe(document.documentElement, {
                    subtree: true,
                    childList: true,
                    attributes: true,
                    attributeFilter: ['class', 'style', 'data-zcode-browser-theme-surface']
                });
            } catch (e) {
                diag('warn', '页面状态观察器安装失败: ' + e);
            }
        } else {
            // Degraded, not broken: the breakpoint and the system theme are still
            // watched, so rotation and a theme switch keep working; only a
            // state change that mutates the DOM without crossing either query
            // would be missed.
            diag('debug', '页面状态观察器缺少 MutationObserver：只跟踪断点与主题，不再回头验 DOM');
        }
        watchMedia(NARROW_QUERY);
        watchMedia(DARK_QUERY);
        schedulePageState();
    }

    /** Native asks for a fresh report, e.g. when the app returns to the foreground. */
    G.__zcodeShellReportPageState = function () {
        lastPageState = '';
        schedulePageState();
        return true;
    };

    // -----------------------------------------------------------------------
    // 7. overlay scrollbar
    //
    // The page ships a classic, space-taking scrollbar in its own stylesheet
    // (`::-webkit-scrollbar{width:14px;height:14px}` with a 3px-inset pill
    // thumb), and Chrome turns any ::-webkit-scrollbar width into a classic
    // bar: "when you set the width or height of ::-webkit-scrollbar, an overlay
    // scrollbar is always displayed, effectively turning it into a classic
    // scrollbar" (developer.chrome.com/docs/css-ui/scrollbar-styling). Measured
    // on the device that costs the content box 14.3 CSS px — 1222px of a 1272px
    // screen at dpr 3.5 — so the conversation, composer included, sat 7 CSS px
    // left of centre behind an empty strip.
    //
    // Android WebView cannot hand that width back on its own: it switches
    // overlay scrollbar rendering off entirely, because the root scrollbar is
    // expected to be drawn by the Android view (chromium issue 40226034, from
    // the WebView owners). That is also why the standard `scrollbar-width`
    // property has no effect there, verified on the device. ArkWeb does not do
    // that, which is why the same page is centred in the HarmonyOS shell with a
    // bar that appears while scrolling and fades.
    //
    // So: zero the page's rail (the one page-side rule, and what gives the
    // content its width back) and draw the indicator ourselves, in the page's
    // own geometry and its own colour token, appearing on scroll and fading out
    // after it — an overlay, exactly the thing being stood in for. Idle cost is
    // zero: nothing is created, measured or timed until something in the page
    // actually scrolls.
    // -----------------------------------------------------------------------
    // gutter 保险：页面把 [scrollbar-gutter:stable] 挂在主聊天滚动容器上（快照
    // docs/05 @2259500）。当前 WebView 在条宽归零后会把预留槽一起收掉（2026-09-12
    // 真机确认输入框已回正），这条规则是防页面改版/引擎升级把预留带回来的保险，
    // 今天是 no-op。
    // 这一条与网页作者自己的内嵌方案是同一套写法：他们的 bundle 里有个函数
    // （快照 @1422852，`zcode-coding-plan-hide-scrollbar`）在把页面塞进 WebView
    // 时注入的正是 `html, body, * { scrollbar-width: none !important; }` +
    // `html::-webkit-scrollbar, body::-webkit-scrollbar, *::-webkit-scrollbar
    //  { display: none !important; width: 0 !important; height: 0 !important; }`。
    // 归零 + gutter 保险，一次写在同一条规则里。
    //
    // gutter 那条原来只针对 `[data-v4-timeline-scroll]`（页面把 Tailwind 的
    // `[scrollbar-gutter:stable]` 挂在主聊天容器上）。现在改成全局：我们既然把
    // **所有**滚动条都归零了，那么**任何**地方再预留槽位都是错的（设置页的几个
    // 面板也挂了同一个工具类）。2026-09-15 真机基线：根文档并不占位
    // （innerWidth == clientWidth == 363 CSS px），占位的是这些内部容器。
    var SCROLLBAR_CSS =
        'html,body,*{scrollbar-width:none!important;scrollbar-gutter:auto!important}' +
        'html::-webkit-scrollbar,body::-webkit-scrollbar,*::-webkit-scrollbar' +
        '{display:none!important;width:0!important;height:0!important}';

    function installScrollbarWidth() {
        try {
            var parent = document.head || document.documentElement;
            if (!parent) {
                // document-start can land before <html> exists.
                document.addEventListener('DOMContentLoaded', installScrollbarWidth);
                return;
            }
            var style = document.createElement('style');
            // 标记位：**全仓没有任何选择器或脚本查询它**（两处赋值、零处读取）。
            // 属性名与取值是从已回滚的滚动条注入 v1 逐字继承的——`git show 43c6998`
            // 撤掉的正是同一个 style 元素上的同一对键值。留着只为在 devtools 里
            // 一眼认出"这条 CSS 是壳塞进去的"，不是给代码用的钩子。
            style.setAttribute('data-zcode-shell', 'scrollbar-width');
            style.textContent = SCROLLBAR_CSS;
            parent.appendChild(style);
        } catch (e) {
            diag('warn', '滚动条宽度置零失败: ' + e);
        }
    }

    // 网页自己那条滚动条，按它自己的宣言逐字复刻成悬浮版。下面每个数字、每条
    // 声明都来自页面的样式表（2026-09-11 快照 index-BMndL2ru.css @368578；
    // 2026-09-19 重构建后为 Docs/27-remote-v4-网页快照-20260920/latest/assets/
    // index-DR0mqKFV.css @374504，规则文本与旧快照逐字相同）：
    //
    //   ::-webkit-scrollbar{width:14px;height:14px}              <- 轨道（rail）
    //   ::-webkit-scrollbar-track{background:0 0}                <- 轨道透明
    //   ::-webkit-scrollbar-thumb{background:var(--color-border);
    //     background-clip:padding-box;border:3px solid #0000;
    //     border-radius:9999px;min-width:32px;min-height:32px}   <- 滑块
    //
    // 并且这几个值在运行时**从页面自己的样式表里读回来**（[readPageBarSpec]），
    // 所以这个悬浮条不可能与它顶替的那条走样：页面改了滚动条样式，这里自动跟。
    // 盒模型也是逐字复刻的——轨道里放一个 border-box 的滑块，用页面自己那条
    //透明边框内缩——因此滑块出现的位置与页面自己那条完全一致，两端各内缩 3px。
    var BAR_FALLBACK = {rail: 14, inset: 3, radius: '9999px', min: 32};
    var BAR_FADE_MS = 700;
    var BAR_COLOR_FALLBACK = 'rgba(128,128,128,0.5)';
    var BAR_Z = 2147483647;

    var barSpec = null;
    var barEl = null;
    var barThumb = null;
    var barTarget = null;
    var barRect = null;
    var barFrame = 0;
    var barHideTimer = 0;
    var barLive = false;
    // 滚动条几何诊断的节流时间戳（滚动期间最多 2s 一条日志）。
    var barDiagAt = 0;
    // Scrollers the page deliberately keeps bar-less; verdicts are cached per
    // element so the check runs at most once per scroller.
    var barSkipped = typeof WeakSet === 'function' ? new WeakSet() : null;

    function scheduleFrame(fn) {
        if (typeof G.requestAnimationFrame === 'function') {
            return G.requestAnimationFrame(fn);
        }
        return setTimeout(fn, 16);
    }

    /** px 数值；非像素长度（空串、auto、变量）一律当 0，即"这条声明不算数"。 */
    function pxOf(value) {
        var n = parseFloat(value);
        return isFinite(n) && n > 0 ? n : 0;
    }

    /**
     * 把页面自己的 ::-webkit-scrollbar / -thumb 规则读一遍（只读一次）。
     * 快照是 /remote/v4 下的同源样式表，cssRules 可读；读不到的（跨源表）保留
     * 兜底值。0 宽/0 高的规则（页面自己的 scrollbar-hide、xterm 视口，以及**我们
     * 自己注入的归零规则**）都因为 pxOf 返回 0 而被跳过，不会污染这份规格。
     */
    function readPageBarSpec() {
        if (barSpec) {
            return barSpec;
        }
        var spec = {
            rail: BAR_FALLBACK.rail,
            inset: BAR_FALLBACK.inset,
            radius: BAR_FALLBACK.radius,
            min: BAR_FALLBACK.min,
        };
        barSpec = spec;
        var foundRule = false;
        try {
            var sheets = document.styleSheets || [];
            for (var i = 0; i < sheets.length; i++) {
                var rules = null;
                try {
                    rules = sheets[i].cssRules;
                } catch (e) {
                    continue; // 读不了的样式表；用兜底值
                }
                if (!rules) {
                    continue;
                }
                for (var j = 0; j < rules.length; j++) {
                    var rule = rules[j];
                    var sel = rule.selectorText;
                    if (!sel || sel.indexOf('::-webkit-scrollbar') < 0) {
                        continue;
                    }
                    foundRule = true;
                    var css = rule.style;
                    if (!css) {
                        continue;
                    }
                    if (sel.indexOf('-thumb') >= 0) {
                        var bw = pxOf(css.borderTopWidth) || pxOf(css.borderWidth);
                        if (bw) {
                            spec.inset = bw;
                        }
                        if (css.borderRadius) {
                            spec.radius = css.borderRadius;
                        }
                        var mh = pxOf(css.minHeight);
                        if (mh) {
                            spec.min = mh;
                        }
                    } else if (sel.indexOf('-track') < 0 && sel.indexOf('-corner') < 0) {
                        var w = pxOf(css.width);
                        if (w) {
                            spec.rail = w;
                        }
                    }
                }
            }
        } catch (e) {
            // 用兜底值；形状仍是页面那条的形状
        }
        if (!foundRule) {
            // 4.2.0 起页面改用 `*{scrollbar-width:thin;scrollbar-color:var(--color-border)
            // transparent}`，`::-webkit-scrollbar{width:14px}` 及其 3px 药丸已删除，
            // 于是这里只能吃兜底规格（14 / 3 / 32）。功能不受影响（归零 CSS 仍然全胜、
            // 滑块颜色照样读 --color-border），但与页面"thin"的观感不再逐像素对齐。
            // 保留一行日志，免得日后又靠肉眼争论"滑块是不是变粗了"。
            diag('info', '滚动条规格：页面已无 ::-webkit-scrollbar 规则，沿用兜底 14/3/32');
        }
        return spec;
    }

    function barElement() {
        if (barEl) {
            return barEl;
        }
        var spec = readPageBarSpec();
        var el = document.createElement('div');
        // 同上：只写不读的标记位（没有任何选择器查询它）。取值沿用同一个
        // `data-zcode-shell` 命名空间，好让 devtools 里"壳画的悬浮滚动条"与
        // "壳塞的滚动条 CSS"一眼可分。
        el.setAttribute('data-zcode-shell', 'scrollbar');
        var s = el.style;
        // Out of flow and never a hit target: the page's own interaction and
        // layout must not be able to tell it is there.
        s.position = 'fixed';
        s.left = '0px';
        s.top = '0px';
        s.width = spec.rail + 'px';
        // -track{background:0 0}：页面的轨道是透明的，所以轨道什么都不画，
        // 屏幕上只有滑块本体。
        s.background = 'transparent';
        s.opacity = '0';
        s.pointerEvents = 'none';
        s.zIndex = String(BAR_Z);
        s.transition = 'opacity 160ms linear';
        s.willChange = 'transform, opacity';

        // 滑块**宽度直接用 inset 算出来**（rail - 2*inset，即页面那条 14px 轨道里
        // 可见的 8px 药丸），不走 `border:3px solid transparent` +
        // `background-clip:padding-box` 那套。
        //
        // 为什么弃用那套（虽然它与页面的写法逐字一致）：2026-09-15 真机上它没能生效，
        // 滑块撑满了整条 14px 轨道——视觉上"粗了一倍"，用户当场指出。14px × dpr 3.5
        // = 49 物理像素，那确实粗得离谱。几何用常量算出来就没有这个失败模式，而且
        // 渲染结果与页面那条**逐像素一致**：8 CSS px 可见宽，距右缘、上下各 3px。
        var thumb = document.createElement('div');
        var t = thumb.style;
        t.position = 'absolute';
        t.left = spec.inset + 'px';
        t.right = spec.inset + 'px';
        t.top = '0px';
        t.boxSizing = 'border-box';
        t.borderRadius = spec.radius;
        // The page's colour token, read from the scroller at paint time: it is
        // defined on the page's theme wrapper, so it follows light/dark for
        // free and nothing here has to know either value.
        t.background = BAR_COLOR_FALLBACK;
        el.appendChild(thumb);

        (document.body || document.documentElement).appendChild(el);
        barEl = el;
        barThumb = thumb;
        return el;
    }

    /**
     * 滚动条几何诊断：滚动期间最多 2s 一条，把"到底多宽"变成可读数字。
     *
     * 这是"滑块粗不粗"唯一不靠肉眼争论的判据：容器占宽应为 0、滑块可见宽应为
     * 8px（28 物理像素）。若哪天又变粗，这条日志会直接指出是哪一项不对。
     */
    function barReportGeometry(scroller, spec) {
        var now = Date.now();
        if (now - barDiagAt < 2000) {
            return;
        }
        barDiagAt = now;
        try {
            var dpr = window.devicePixelRatio || 1;
            var visible = Math.max(1, spec.rail - spec.inset * 2);
            var rect = barThumb.getBoundingClientRect();
            diag('info', '滚动条几何: 容器占宽=' + (scroller.offsetWidth - scroller.clientWidth) +
                ' 容器宽=' + scroller.clientWidth +
                ' 轨道=' + spec.rail + 'px 内缩=' + spec.inset + 'px' +
                ' 滑块可见宽=' + visible + 'px(' + Math.round(visible * dpr) + '物理)' +
                ' 实测滑块宽=' + (Math.round(rect.width * 10) / 10) + 'px' +
                ' 圆角=' + spec.radius + ' 最短=' + spec.min);
        } catch (e) {
            // 诊断本身失败不影响任何东西
        }
    }

    function barPaint(scroller) {
        var el = barElement();
        var spec = barSpec || readPageBarSpec();
        if (!barRect) {
            barRect = scroller.getBoundingClientRect();
            try {
                var token = G.getComputedStyle(scroller).getPropertyValue('--color-border');
                if (token) {
                    barThumb.style.background = token.trim();
                }
            } catch (e) {
                // keep the fallback; the bar is still visible and correct
            }
        }
        var overflow = scroller.scrollHeight - scroller.clientHeight;
        // 轨道就是滚动容器自己的高（经典滚动条不额外留白）。
        var rail = barRect.height;
        if (overflow <= 0 || rail <= spec.min) {
            el.style.opacity = '0';
            return;
        }
        var size = Math.max(spec.min, Math.round(rail * scroller.clientHeight / scroller.scrollHeight));
        var y = (rail - size) * (scroller.scrollTop / overflow);
        var x = barRect.right - spec.rail;
        el.style.height = rail + 'px';
        barThumb.style.height = size + 'px';
        el.style.transform = 'translate3d(' + Math.round(x) + 'px,' + Math.round(barRect.top) + 'px,0)';
        barThumb.style.transform = 'translate3d(0,' + Math.round(y) + 'px,0)';
        el.style.opacity = '1';
        barReportGeometry(scroller, spec);
    }

    function barOnFrame() {
        barFrame = 0;
        try {
            if (barTarget) {
                barPaint(barTarget);
            }
        } catch (e) {
            // the page is being torn down; the bar simply stops updating
        }
    }

    function barHide() {
        barHideTimer = 0;
        barLive = false;
        if (barEl) {
            barEl.style.opacity = '0';
        }
    }

    function barSkippedHere(el) {
        if (barSkipped && barSkipped.has(el)) {
            return true;
        }
        var skip = false;
        try {
            skip = !!(el.closest && (
                el.closest('[class*="scrollbar-hide"]') ||
                el.closest('[data-zcode-pptx-render-surface]') ||
                el.closest('.xterm-viewport')
            ));
        } catch (e) {
            skip = false;
        }
        if (skip && barSkipped) {
            barSkipped.add(el);
        }
        return skip;
    }

    function barOnScroll(event) {
        try {
            var target = event.target;
            if (target === document || target === document.documentElement) {
                target = document.scrollingElement || target;
            }
            if (!target || target.nodeType !== 1 ||
                typeof target.getBoundingClientRect !== 'function') {
                return;
            }
            // Vertical overflow only, and never where the page hid the bar on
            // purpose (its own `.scrollbar-hide`, terminal viewport, ...).
            if (target.scrollHeight - target.clientHeight <= 0) {
                return;
            }
            if (barSkippedHere(target)) {
                return;
            }
            barTarget = target;
            if (!barLive) {
                // Burst start: re-measure once, then only read scrollTop per
                // frame — no layout reads in the scroll path.
                barLive = true;
                barRect = null;
            }
            if (!barFrame) {
                barFrame = scheduleFrame(barOnFrame);
            }
            if (barHideTimer) {
                clearTimeout(barHideTimer);
            }
            barHideTimer = setTimeout(barHide, BAR_FADE_MS);
        } catch (e) {
            // never let a scroll listener break the page
        }
    }

    function installOverlayScrollbar() {
        try {
            // `scroll` does not bubble, but it still travels the capture path
            // from window down to the target — so one listener sees every
            // scroller in the page, including ones the page creates later, and
            // without hard-coding a single selector.
            document.addEventListener('scroll', barOnScroll, {capture: true, passive: true});
            // Cached geometry only lives for one burst; a resize can move the
            // scroller between bursts (keyboard, orientation, page re-layout).
            window.addEventListener('resize', function () {
                barRect = null;
            });
        } catch (e) {
            diag('warn', '悬浮滚动条安装失败: ' + e);
        }
    }

    // -----------------------------------------------------------------------
    // 8. header refresh button（对话页头部 · 主题按钮左侧；宽屏落右上角）
    //
    // 手机壳里没有桌面端那样的菜单栏兜底，页面卡住时用户此前只能等看门狗或杀
    // 应用重进。这里给页面补一个「刷新」：插在对话页头部行、主题按钮左侧。
    //
    // 外观是**克隆**来的：页面按钮 = Tailwind 工具类 + CSS 变量配色（
    // text-foreground、hover:bg-muted 等定义在 .theme-zai-* 下），把主题按钮的
    // className 原样复制过来就是同款——hover/focus 态与深浅色自动跟随，而且
    // 不硬编码任何类名，页面改版调样式不用追。
    //
    // 锚点分两种外壳（互斥渲染，走错的兜底分支只在重锚时刻多一次空扫描）：
    //   * 手机/窄屏：`section[data-mobile-page="chat"]` 头部行内最后一个
    //     `button[aria-haspopup="menu"]`（主题按钮）。该属性不随语言变
    //     （aria-label 是「选择主题」/"Switch theme"），返回按钮永远不是菜单。
    //   * 宽屏/平板：`data-mobile-page` 只在小屏分支渲染 ⇒ 改锚
    //     `header[data-testid="workspace-header"]` 内最后一个菜单按钮（实测=帮助
    //     菜单），缺席再退 `side-pane-toggle` / `terminal-toggle` 的 testid 直锚。
    //     （口径照鸿蒙 2026-09-28 平板调研；宽屏主页无活动任务时头部整个不渲染 ⇒
    //     无按钮是预期。）
    // 查找范围严格限定在头部行/头部栏内，绝不会落到消息区的菜单上；找不到锚点时
    // 失效模式是"按钮安静地不出现"（一次性 debug 日志），绝不动页面自己的节点。
    //
    // 登录/授权页不插（照鸿蒙）：判定只认 host + path 前缀（bigmodel 全系、
    // chat.z.ai `/auth*`、zcode `/web-remote|/share|/cn/share`），不碰 Cookie。
    // 原生路径闸已挡住绝大多数非 `/remote` 页面，这一层兜"登录页落在 /remote
    // 前缀下"的情形。
    //
    // 保活不另开观察器：§6 的页面状态观察器本来就全 subtree 监听、每拍合并，
    // 这里借同一拍做"确保存在"——按钮还连着时一次 isConnected 读就返回，
    // 真正的查找只在它离开 DOM（对话页↔首页往返把头部整段重挂）时发生。
    // -----------------------------------------------------------------------
    var refreshBtn = null;
    var refreshWarned = false;

    function warnRefreshOnce(message) {
        if (refreshWarned) {
            return;
        }
        refreshWarned = true;
        diag('debug', message);
    }

    /** host 等于 root 或为其子域。 */
    function hostMatches(host, root) {
        return host === root || host.slice(-(root.length + 1)) === '.' + root;
    }

    /** 登录/授权面判定（照鸿蒙：只认 host + path 前缀，不碰 Cookie/存储）。 */
    function isAuthSurface() {
        try {
            var url = new URL(G.location.href);
            var host = String(url.hostname || '').toLowerCase();
            var path = url.pathname || '';
            if (hostMatches(host, 'bigmodel.cn')) {
                return true;
            }
            if (hostMatches(host, 'chat.z.ai')) {
                return path.indexOf('/auth') === 0;
            }
            if (hostMatches(host, 'zcode.z.ai')) {
                if (path.indexOf('/web-remote') === 0 ||
                    path.indexOf('/share') === 0 ||
                    path.indexOf('/cn/share') === 0) {
                    return true;
                }
                // OAuth 回调页（4.0.0 起回调落在远控入口本身，旧版是 /web-remote）：
                // `/remote/v4?state=…&code|authCode|error=…`。回调落地那一刻页面还没渲染
                // 对话头部，以前靠"找不到菜单锚点"偶然不注入；按参数明确判掉才是不变量
                // （2026-12-09 对 4.2.0 取证，见 docs/android/web-4.2.0-shell-compat-audit.md）。
                if (path.replace(/\/+$/, '') === '/remote/v4') {
                    var params = url.searchParams;
                    var hasState = !!(params && params.get('state'));
                    var hasResult = !!(params && (
                        params.get('code') || params.get('authCode') || params.get('error')
                    ));
                    if (hasState && hasResult) {
                        return true;
                    }
                }
                return false;
            }
            return false;
        } catch (e) {
            // 拿不到 URL 时不猜：照常走锚点流程，找不到锚点自然不插。
            return false;
        }
    }

    /**
     * 主题菜单按钮候选。
     *
     * 第一判据 `button[aria-haspopup="menu"]`：**它是 Radix 在运行时写上去的属性**
     * （主包 @433,886 `"aria-haspopup":\`menu\``），页面源码里 grep 不到字面量——
     * 也就是说，页面换掉这个菜单组件时它会**静默失效**，没有任何编译期/搜索期信号。
     * 所以补第二判据：同容器里 aria-label 命中主题文案的按钮。两者都空才认失效。
     */
    var THEME_LABEL_HINTS = ['选择主题', '主题', 'switch theme', 'theme'];

    function looksLikeThemeLabel(label) {
        var text = String(label || '').toLowerCase();
        if (!text) {
            return false;
        }
        for (var i = 0; i < THEME_LABEL_HINTS.length; i += 1) {
            if (text.indexOf(THEME_LABEL_HINTS[i]) >= 0) {
                return true;
            }
        }
        return false;
    }

    function themeMenuButtons(container) {
        if (!container || !container.querySelectorAll) {
            return [];
        }
        var menus = container.querySelectorAll('button[aria-haspopup="menu"]');
        if (menus && menus.length) {
            return menus;
        }
        var labelled = container.querySelectorAll('button[aria-label]');
        var out = [];
        for (var i = 0; i < (labelled ? labelled.length : 0); i += 1) {
            if (looksLikeThemeLabel(labelled[i].getAttribute('aria-label'))) {
                out.push(labelled[i]);
            }
        }
        return out;
    }

    /** 解析头部锚点：手机优先、宽屏兜底，都没有就返回 null。 */
    function refreshAnchor() {
        var section = document.querySelector('section[data-mobile-page="chat"]');
        if (section && section.firstElementChild && section.firstElementChild.querySelectorAll) {
            var menus = themeMenuButtons(section.firstElementChild);
            if (menus && menus.length) {
                return menus[menus.length - 1];
            }
        }
        var header = document.querySelector('header[data-testid="workspace-header"]');
        if (header && header.querySelectorAll) {
            var wide = themeMenuButtons(header);
            if (wide && wide.length) {
                return wide[wide.length - 1];
            }
        }
        return document.querySelector('button[data-testid="side-pane-toggle"]') ||
            document.querySelector('button[data-testid="terminal-toggle"]');
    }

    function refreshButtonLabel() {
        var lang = '';
        try {
            lang = (G.localStorage && G.localStorage.getItem('zcode-locale-preference')) ||
                (G.navigator && G.navigator.language) || '';
        } catch (e) {
            // locale 拿不到就用英文：纯提示文案，不值得为它冒任何险。
        }
        return /zh/i.test(lang) ? '刷新页面' : 'Refresh page';
    }

    /**
     * 字形用页面图标集里的 **rotate-cw**（单弧 + 单箭头，逐字照抄
     * `assets/rotate-cw-DIHP7oCx.js`）。为什么不是 refresh-cw：2026-09-27 真机反馈
     * "刷新按钮比主题按钮更亮"，像素级复核的结论是**描边属性完全相同**（color/
     * stroke/stroke-width/尺寸逐项一致），差异只在字形墨量——refresh-cw 的双弧+
     * 双箭头在 16px 下描边发实发亮，而主题按钮的调色板是单条均匀轮廓线。rotate-cw
     * 与调色板同档墨量，且是同一图标家族（同 stroke-width、同圆角端点）。
     */
    var REFRESH_GLYPH =
        '<path d="M21 12a9 9 0 1 1-9-9c2.52 0 4.93 1 6.74 2.74L21 8"/>' +
        '<path d="M21 3v5h-5"/>';

    function ensureHeaderRefreshButton() {
        try {
            // 登录/授权页不插（照鸿蒙；判定只认 host + path 前缀）。
            if (isAuthSurface()) {
                return;
            }
            // 快路径：按钮还连着 ⇒ 这一拍到此为止。
            if (refreshBtn && refreshBtn.isConnected) {
                return;
            }
            var theme = refreshAnchor();
            if (!theme || !theme.parentElement) {
                warnRefreshOnce('刷新按钮：头部找不到菜单锚点（页面改版？），不注入');
                return;
            }
            // 已经在位（前一个兄弟就是我们的按钮）＝不重复插。这也是同文档里
            // 脚本体万一被执行两遍时的幂等闸。
            var prev = theme.previousElementSibling;
            if (prev && prev.getAttribute && prev.getAttribute('data-zcode-shell-refresh')) {
                refreshBtn = prev;
                return;
            }
            var label = refreshButtonLabel();
            var btn = document.createElement('button');
            btn.type = 'button';
            // 克隆锚点按钮的 className；终端/侧面板开关的打开态会带 !bg-selected
            // 高亮类，剥掉（照鸿蒙）。
            btn.className = String(theme.className || '')
                .replace(/(^|\s)!bg-selected(?=\s|$)/g, '').trim();
            btn.setAttribute('aria-label', label);
            btn.setAttribute('title', label);
            btn.setAttribute('data-zcode-shell-refresh', '1');
            // 图标外壳**克隆主题按钮自己的图标**：class、尺寸、描边、填充等属性全部
            // 按页面当前渲染照抄（页面以后调图标样式我们不用追），只换字形。克隆不到
            // 时才退回自绘（属性与 lucide 默认一致）。
            var shell = theme.querySelector ? theme.querySelector('svg') : null;
            var icon = null;
            if (shell && shell.cloneNode) {
                try {
                    icon = shell.cloneNode(false);
                    icon.setAttribute('class', String(shell.getAttribute('class') || '')
                        .replace(/lucide-[a-z0-9-]+/i, 'lucide-rotate-cw'));
                    icon.innerHTML = REFRESH_GLYPH;
                } catch (e) {
                    icon = null;
                }
            }
            if (icon) {
                btn.appendChild(icon);
            } else {
                btn.innerHTML = '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"' +
                    ' fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round"' +
                    ' stroke-linejoin="round" class="size-4" aria-hidden="true">' +
                    REFRESH_GLYPH + '</svg>';
            }
            btn.addEventListener('click', function () {
                // 进程内重载：history.state 保留（那是页面自己"回到当前对话"的锚），
                // document-start 注入随新文档自动重跑，所以不需要原生参与。
                diag('info', '刷新按钮：重载远程页');
                try {
                    G.location.reload();
                } catch (e) {}
            });
            theme.parentElement.insertBefore(btn, theme);
            refreshBtn = btn;
            diag('debug', '刷新按钮已注入主题按钮左侧');
        } catch (e) {
            warnRefreshOnce('刷新按钮注入失败: ' + e);
        }
    }

    // -----------------------------------------------------------------------
    // 诊断指令入口（原生侧 evalJs 用；只读，不写页面、不碰页面连接）
    // -----------------------------------------------------------------------
    G.__zcodeShellDiag = function (cmd) {
        try {
            if (cmd === 'pagestate') {
                // 强制立刻上报一次：清掉去重 token，同步走一拍（不排队）。
                lastPageState = '';
                pushPageState();
                return true;
            }
            if (cmd === 'scrollbar') {
                diag('info', '滚动条几何:' + scrollbarReport());
                return true;
            }
            diag('warn', '未知诊断指令: ' + cmd);
            return false;
        } catch (e) {
            diag('warn', '诊断指令执行失败: ' + e);
            return false;
        }
    };

    // -----------------------------------------------------------------------
    // boot
    // -----------------------------------------------------------------------
    installScrollbarWidth();
    installOverlayScrollbar();
    try {
        installPageStateReporter();
    } catch (e) {
        diag('error', '页面状态观察器安装失败: ' + e);
    }
    try {
        // 顶部已装过一次；这里再走一遍只为"页面自己先到"的文档（幂等，不覆盖）。
        installPageLogSink();
    } catch (e) {
        diag('error', '页面日志汇安装失败: ' + e);
    }
    // href + 文档身份；就绪只表示注入完成，不能当作网页内容已恢复。
    post('ready', {href: location.href, documentId: pageDocumentId});
})();
