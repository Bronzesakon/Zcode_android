#!/usr/bin/env python3
"""Mechanical Kotlin sanity checks: brace balance, package/dir match, duplicates,
plus wiring invariants that no JVM test can see.

A full Kotlin compile needs the Android SDK. These checks are the fast preflight:
they catch the failure mode that hand-editing tends to produce - a stray brace from
a botched replacement - before it costs a CI round trip.
"""
import glob
import os
import re
import sys

BACKSLASH = chr(92)
QUOTE = chr(34)
APOS = chr(39)
BACKTICK = chr(96)

MAIN_ACTIVITY = os.path.join('app', 'src', 'main', 'java', 'com', 'zcode', 'remote', 'MainActivity.kt')
WEB_APP_BRIDGE = os.path.join('app', 'src', 'main', 'java', 'com', 'zcode', 'remote', 'WebAppBridge.kt')
BLOB_SAVE_MANAGER = os.path.join('app', 'src', 'main', 'java', 'com', 'zcode', 'remote', 'BlobSaveManager.kt')
BLOB_SAVE_SCRIPT = os.path.join('app', 'src', 'main', 'assets', 'blob-save.js')
SHELL_RUNTIME = os.path.join('app', 'src', 'main', 'java', 'com', 'zcode', 'remote', 'ShellRuntime.kt')
KEEP_ALIVE_SERVICE = os.path.join('app', 'src', 'main', 'java', 'com', 'zcode', 'remote', 'KeepAliveService.kt')
INJECTION_RESET_CALL = 'ShellRuntime.onPageStarted()'


def strip_noncode(src: str) -> str:
    """Remove comments and literals so brace counting is honest."""
    out = []
    i = 0
    n = len(src)
    while i < n:
        c = src[i]
        if c == '/' and i + 1 < n and src[i + 1] == '/':
            while i < n and src[i] != '\n':
                i += 1
        elif c == '/' and i + 1 < n and src[i + 1] == '*':
            i += 2
            while i + 1 < n and not (src[i] == '*' and src[i + 1] == '/'):
                i += 1
            i += 2
        elif src[i:i + 3] == QUOTE * 3:
            i += 3
            while i + 2 < n and src[i:i + 3] != QUOTE * 3:
                i += 1
            i += 3
        elif c == QUOTE:
            i += 1
            while i < n and src[i] != QUOTE:
                if src[i] == BACKSLASH:
                    i += 1
                i += 1
            i += 1
        elif c == BACKTICK:
            # A back-quoted identifier (Kotlin lets a function name be almost any
            # text, e.g. a test name). Skip it before the apostrophe rule can see
            # it: `the system's theme` would otherwise open a phantom char literal
            # and swallow the rest of the line, including a brace.
            i += 1
            while i < n and src[i] != BACKTICK:
                i += 1
            i += 1
        elif c == APOS:
            i += 1
            while i < n and src[i] != APOS:
                if src[i] == BACKSLASH:
                    i += 1
                i += 1
            i += 1
        else:
            out.append(c)
            i += 1
    return ''.join(out)


def check_injection_reset_wiring(problems: list) -> None:
    """The page-load callback must reset the injection-readiness flag.

    Why this is a check and not a comment: `injectedReady` answers "may I dispatch
    JS into the page yet?" and gates three things - the settings readout, the
    notification-tap locator, and the single diagnostic queue shared by both adb
    doors (`ShellRuntime.dispatchJsDiag`; the foreground door delegates to it).
    Its ONLY reset lives in `ShellRuntime.onPageStarted()`. When that reset had no
    caller the flag latched true forever after the first load: the settings page
    reported "ready" for a document that had no injection, and commands sent during a
    reload window could be swallowed without even a log line. 2026-09-18 fixed it by
    calling it from this callback.

    The regression test (`InjectionReadinessTest`) pins the *holder's* semantics, not
    this call site - so deleting the line below leaves every test green. That is
    precisely the bug being guarded here, and the reason the check exists.

    Note this pins wiring textually: if the reset is ever moved into a helper, point
    this check at the helper - do not delete the check.
    """
    if not os.path.exists(MAIN_ACTIVITY):
        problems.append(f'{MAIN_ACTIVITY}: missing (the page-load callback lives here)')
        return
    src = open(MAIN_ACTIVITY, encoding='utf-8').read()
    m = re.search(r'override\s+fun\s+onPageStarted\s*\(', src)
    if not m:
        problems.append(
            f'{MAIN_ACTIVITY}: no `override fun onPageStarted(` - the page-load callback '
            f'moved or was renamed; update this check instead of dropping it')
        return
    # Body proxy: from this override up to the next override (these are flat members
    # of the WebViewClient, so nothing nests). Avoids brace matching, which comments
    # and string literals can throw off.
    nxt = re.search(r'override\s+fun\s+\w+\s*\(', src[m.end():])
    body = src[m.end():m.end() + nxt.start()] if nxt else src[m.end():]
    if INJECTION_RESET_CALL not in body:
        problems.append(
            f'{MAIN_ACTIVITY}: `onPageStarted` does not call {INJECTION_RESET_CALL} - the '
            f'injection-readiness flag would never reset on a page load (the settings page '
            f'would report "ready" for a fresh document, and commands sent during a reload '
            f'window could be swallowed). If the reset moved into a helper, update this '
            f'check; do not delete it')


def function_body(src: str, name: str):
    """Return a function's brace body from comment/literal-stripped Kotlin."""
    code = strip_noncode(src)
    match = re.search(r'\bfun\s+' + re.escape(name) + r'\s*\(', code)
    if not match:
        return None
    start = code.find('{', match.end())
    if start < 0:
        return None
    depth = 0
    for index in range(start, len(code)):
        char = code[index]
        if char == '{':
            depth += 1
        elif char == '}':
            depth -= 1
            if depth == 0:
                return code[start + 1:index]
    return None


def check_native_core_service_wiring(problems: list) -> None:
    """关掉原生核心必须同时停服务、清队列，并拒绝服务自重启。

    这几条都跨 Android 生命周期/主线程 Handler/WebView 桥线程，纯 JVM 单测碰不到
    `ShellRuntime`（它一初始化就要 Android Looper）。因此这里钉的是接线：删掉停止
    请求、队列清理或服务内守卫时，CI 必须直接失败，而不是等真机看到常驻通知复活。
    """
    sources = {}
    for path in (SHELL_RUNTIME, KEEP_ALIVE_SERVICE):
        if not os.path.exists(path):
            problems.append(f'{path}: missing (native-core lifecycle wiring lives here)')
            return
        sources[path] = open(path, encoding='utf-8').read()

    runtime = sources[SHELL_RUNTIME]
    required_calls = {
        'setNativeCoreEnabled': ('clearPendingNotificationUpdates()', 'stopKeepAliveService()'),
        'clearPendingNotificationUpdates': (
            'mainHandler.removeCallbacks(completionFlush)',
            'pendingFlush?.let { mainHandler.removeCallbacks(it) }',
            'notifier.clearAll()',
        ),
        'stopKeepAliveService': ('appContext.stopService(', 'serviceRunning = false'),
    }
    for name, calls in required_calls.items():
        body = function_body(runtime, name)
        if body is None:
            problems.append(f'{SHELL_RUNTIME}: no `fun {name}(` - update this check, do not drop it')
            continue
        compact = re.sub(r'\s+', '', body)
        for call in calls:
            if re.sub(r'\s+', '', call) not in compact:
                problems.append(
                    f'{SHELL_RUNTIME}: `{name}` does not call {call} - closing native core '
                    f'would leave the foreground service or queued notifications alive')

    guards = {
        'ensureServiceRunning': 'if(!prefs.nativeCore||serviceRunning)return',
        'updateServiceNotification': 'if(!prefs.nativeCore||!serviceRunning)return',
        'applyUpdate': 'if(!prefs.nativeCore)return',
        'flushOngoing': 'if(!prefs.nativeCore)',
        'onPageReloaded': 'if(!prefs.nativeCore)return',
        'acceptNativeSessions': 'if(!prefs.nativeCore)return',
    }
    for name, guard in guards.items():
        body = function_body(runtime, name)
        if body is None:
            problems.append(f'{SHELL_RUNTIME}: no `fun {name}(` - update this check, do not drop it')
            continue
        if re.sub(r'\s+', '', guard) not in re.sub(r'\s+', '', body):
            problems.append(
                f'{SHELL_RUNTIME}: `{name}` lacks native-core guard `{guard}` - a late '
                f'callback can recreate a notification after the switch is off')

    service_body = function_body(sources[KEEP_ALIVE_SERVICE], 'onStartCommand')
    if service_body is None:
        problems.append(f'{KEEP_ALIVE_SERVICE}: no `fun onStartCommand(` - update this check')
    else:
        compact = re.sub(r'\s+', '', service_body)
        for snippet in ('if(!ShellRuntime.prefs().nativeCore)', 'stopSelf()', 'returnSTART_NOT_STICKY'):
            if snippet not in compact:
                problems.append(
                    f'{KEEP_ALIVE_SERVICE}: `onStartCommand` lacks `{snippet}` - a sticky '
                    f'restart can recreate the foreground notification while native core is off')


def check_blob_save_wiring(problems: list) -> None:
    """4.0「另存为」的页面 hook、JavaBridge 与系统选择器必须连成一条线。

    这几处分别跨 document-start、WebView 桥线程和 Activity Result；JVM 单测
    只能覆盖 URL/文件名策略，碰不到接线。任何一段被误删，页面仍会显示
    「已开始下载」，但 WebView 永远生不出文件，因此这里直接钉住。
    """
    required = (MAIN_ACTIVITY, WEB_APP_BRIDGE, BLOB_SAVE_MANAGER, BLOB_SAVE_SCRIPT)
    missing = [path for path in required if not os.path.exists(path)]
    if missing:
        problems.append('Blob 保存接线缺失：' + ', '.join(missing))
        return
    activity = open(MAIN_ACTIVITY, encoding='utf-8').read()
    bridge = open(WEB_APP_BRIDGE, encoding='utf-8').read()
    manager = open(BLOB_SAVE_MANAGER, encoding='utf-8').read()
    script = open(BLOB_SAVE_SCRIPT, encoding='utf-8').read()

    activity_calls = {
        'onCreate': ('BlobSaveManager', 'restoreState'),
        'configureWebView': ('setDownloadListener', 'BlobSavePolicy', 'begin'),
        'ensureInjectionScript': ('readAsset',),
        'setBridgeAttached': ('addJavascriptInterface', 'WebAppBridge', 'blobSaveManager'),
        'onSaveInstanceState': ('blobSaveManager', 'saveState'),
        'onDestroy': ('blobSaveManager', 'onDestroy'),
    }
    for name, calls in activity_calls.items():
        body = function_body(activity, name)
        if body is None:
            problems.append(f'{MAIN_ACTIVITY}: no `fun {name}(` - Blob 保存接线检查失效')
            continue
        compact = re.sub(r'\s+', '', body)
        for call in calls:
            if re.sub(r'\s+', '', call) not in compact:
                problems.append(
                    f'{MAIN_ACTIVITY}: `{name}` 缺少 {call} - Blob 保存链路断开')

    for snippet in (
        'ActivityResultContracts.CreateDocument(',
        'blobSaveManager?.onDocumentSelected(uri)',
        'readAsset("blob-save.js")',
        'WebAppBridge(prefs, blobSaveManager)',
        'BlobSavePolicy.isAllowedUrl(url)',
        'blobSaveManager?.begin(url, name, mimeType)',
    ):
        if snippet not in activity:
            problems.append(f'{MAIN_ACTIVITY}: 缺少 Blob 保存接线 `{snippet}`')
    blob_first = activity.find('readAsset("blob-save.js")')
    protocol_next = activity.find('readAsset("zcode-protocol.js")')
    if blob_first < 0 or protocol_next < 0 or blob_first >= protocol_next:
        problems.append(
            f'{MAIN_ACTIVITY}: blob-save.js 必须在 zcode-protocol.js 之前注入，'
            '才能先于页面脚本安装 click 捕获器')

    delegates = {
        'beginBlobSave': 'begin',
        'appendBlobChunk': 'append',
        'finishBlobSave': 'finish',
        'cancelBlobSave': 'cancel',
    }
    for bridge_name, manager_name in delegates.items():
        pattern = (r'@JavascriptInterface\s+fun\s+' + re.escape(bridge_name) +
                   r'\s*\([^)]*\)\s*(?::\s*\w+\s*)?' +
                   r'(?:=\s*blobSaveManager\?\.' + re.escape(manager_name) +
                   r'|\{\s*blobSaveManager\?\.' + re.escape(manager_name) + r')')
        if not re.search(pattern, bridge):
            problems.append(
                f'{WEB_APP_BRIDGE}: `{bridge_name}` 未作为 JavaBridge 委托给 '
                f'BlobSaveManager.{manager_name}')
    for name in ('begin', 'append', 'finish', 'cancel', 'onDocumentSelected'):
        if not re.search(r'\bfun\s+' + re.escape(name) + r'\s*\(', manager):
            problems.append(f'{BLOB_SAVE_MANAGER}: 缺少 `fun {name}(`')
    for snippet in (
        "document.addEventListener('click'",
        "typeof bridge.beginBlobSave !== 'function'",
        'event.preventDefault()',
        'event.stopImmediatePropagation()',
    ):
        if snippet not in script:
            problems.append(f'{BLOB_SAVE_SCRIPT}: 缺少 Blob 点击接管片段 `{snippet}`')


def main() -> int:
    files = sorted(glob.glob('app/src/**/*.kt', recursive=True))
    problems = []
    for f in files:
        src = open(f, encoding='utf-8').read()
        code = strip_noncode(src)
        for open_c, close_c, label in [('{', '}', 'brace'), ('(', ')', 'paren'), ('[', ']', 'bracket')]:
            depth = code.count(open_c) - code.count(close_c)
            if depth != 0:
                problems.append(f'{f}: unbalanced {label} ({depth:+d})')
        m = re.search(r'^package\s+([\w.]+)', src, re.M)
        if not m:
            problems.append(f'{f}: no package declaration')
        else:
            expected = os.path.dirname(f).split('java' + os.sep, 1)[1].replace(os.sep, '.')
            if m.group(1) != expected:
                problems.append(f'{f}: package {m.group(1)} != directory {expected}')
        # 重复判定按「名字 + 参数列表」：重载（同名不同参）是合法 Kotlin，
        # 真正要抓的是手改事故里那种连参数都一模一样的复制粘贴重复。
        # 括号前的空白用 [ \t]*（不许跨行）——\s* 会吃掉换行和下一行缩进，
        # 让后面那条声明的 ^ 行首断言失配、整条漏检。
        decls = re.findall(
            r'^\s*(?:private |internal |public )?(?:fun|class|object|data class|enum class|interface)'
            r'\s+(\w+)[ \t]*(?:\(([^)]*)\))?',
            src, re.M)
        sigs = [name + '(' + (params or '') + ')' for name, params in decls]
        dupes = sorted({sig.rsplit('(', 1)[0] for sig in sigs if sigs.count(sig) > 1})
        if dupes:
            problems.append(f'{f}: duplicate declaration(s) {dupes}')
        # Leftovers from editing that would be a compile error or a silent hole.
        for marker in ['<<<<<<<', '>>>>>>>', 'TODO(', 'FIXME(', 'XXX']:
            if marker in src:
                problems.append(f'{f}: contains {marker}')

    check_injection_reset_wiring(problems)
    check_native_core_service_wiring(problems)
    check_blob_save_wiring(problems)

    print(f'kotlin files checked: {len(files)}')
    if problems:
        print('PROBLEMS:')
        for p in problems:
            print('  -', p)
        return 1
    print('structure OK: balanced delimiters, package matches directory, no duplicates, '
          'no merge markers, page-load callback resets injection readiness, '
          'native-core switch stops service and notification queues, '
          'Blob save hook/bridge/picker wiring intact')
    return 0


if __name__ == '__main__':
    sys.exit(main())
