package com.zcode.remote

import android.webkit.JavascriptInterface

/**
 * 页面可调用的桥，暴露为 `window.ZCodeShell`。
 *
 * 只有 5 个方法：[postMessage]（页面 → 原生的 6 种事件）与 4 个 Blob 方法
 * （`beginBlobSave` / `appendBlobChunk` / `finishBlobSave` / `cancelBlobSave`）——它们是
 * 4.0 `platform.saveFile` 的原生半身：页面自己分块取 object URL，[BlobSaveManager] 写缓存
 * 文件后再打开系统选择器。
 *
 * 同步查询 `config()` 已随原生核心一起删除：注入层不再需要任何原生配置。
 *
 * 这些方法跑在 WebView 的 JavaBridge 线程上，所以碰到的任何东西都必须线程安全
 * （见 ShellRuntime、Diagnostics 与 BlobSaveManager）。
 *
 * 安全提示：`addJavascriptInterface` 把这些方法暴露给 WebView 加载的任何页面，所以壳拒绝
 * 导航到 *.z.ai 之外（见 MainActivity.shouldOverrideUrlLoading）。
 */
class WebAppBridge(
    private val blobSaveManager: BlobSaveManager?,
) {

    @JavascriptInterface
    fun postMessage(json: String) {
        ShellRuntime.onBridgeMessage(json)
    }

    @JavascriptInterface
    fun beginBlobSave(url: String, suggestedName: String?, mimeType: String?): String =
        blobSaveManager?.begin(url, suggestedName, mimeType).orEmpty()

    @JavascriptInterface
    fun appendBlobChunk(token: String, base64Chunk: String): Boolean =
        blobSaveManager?.append(token, base64Chunk) == true

    @JavascriptInterface
    fun finishBlobSave(token: String): Boolean =
        blobSaveManager?.finish(token) == true

    @JavascriptInterface
    fun cancelBlobSave(token: String) {
        blobSaveManager?.cancel(token)
    }
}
