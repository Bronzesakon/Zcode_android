/**
 * 4.0「另存为」的 Blob 兜底。
 *
 * 页面 uxr() 会创建 `<a download href="blob:…">` 并 click()。安卓 WebView 的
 * DownloadManager 不能重放 blob:，所以这里在捕获阶段把这类点击交给原生桥；
 * 原生立即 fetch 同一 object URL，分块写入缓存后再弹系统保存选择器。
 *
 * 非 blob、没有 download 属性、桥未挂载或原生未接受时，一律放行原页面行为。
 */
(function () {
    'use strict';
    var G = typeof globalThis !== 'undefined' ? globalThis : window;
    if (G.__zcodeShellBlobSaveInstalled || typeof document === 'undefined') return;
    G.__zcodeShellBlobSaveInstalled = true;

    function anchorOf(target) {
        if (!target) return null;
        if (target.nodeType === 1 && target.tagName &&
            String(target.tagName).toLowerCase() === 'a') return target;
        if (typeof target.closest === 'function') {
            try { return target.closest('a[download]'); } catch (e) {}
        }
        var node = target;
        while (node) {
            if (node.nodeType === 1 && node.tagName &&
                String(node.tagName).toLowerCase() === 'a') return node;
            node = node.parentNode;
        }
        return null;
    }

    document.addEventListener('click', function (event) {
        try {
            var anchor = anchorOf(event.target);
            if (!anchor || !anchor.hasAttribute('download')) return;
            var href = String(anchor.href || '');
            if (href.slice(0, 5).toLowerCase() !== 'blob:') return;
            var bridge = G.ZCodeShell;
            if (!bridge || typeof bridge.beginBlobSave !== 'function') return;
            var token = bridge.beginBlobSave(
                href, anchor.download || '', 'application/octet-stream');
            if (!token) return;
            event.preventDefault();
            event.stopImmediatePropagation();
        } catch (e) {
            // 注入层绝不打断页面；桥失败时保留浏览器默认下载路径。
        }
    }, true);
})();
