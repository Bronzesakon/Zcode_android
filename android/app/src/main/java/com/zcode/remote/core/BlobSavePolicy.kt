package com.zcode.remote.core

import java.net.URI

/**
 * Blob 保存的纯校验：地址、文件名与体积上限都不依赖 Android。
 *
 * 4.0.0 文件菜单的「另存为」会在页面里生成 `blob:https://…/<uuid>`，再点一个
 * `<a download>`。Blob 地址只在当前 WebView 文档内有效，不能交给 DownloadManager；
 * 但可以安全地交给本页 JS 去 fetch，因此这里只放行可信 https 来源。
 */
object BlobSavePolicy {

    /** 与官方页面 KRt/uxr 的 50 MiB 上限保持一致。 */
    const val MAX_BYTES: Long = 50L * 1024L * 1024L

    fun isAllowedUrl(url: String?): Boolean {
        val trimmed = url?.trim().orEmpty()
        if (!trimmed.startsWith("blob:", ignoreCase = true)) return false
        val embedded = try {
            URI(trimmed.substringAfter(':')).apply { normalize() }
        } catch (e: Exception) {
            return false
        }
        val host = embedded.host?.lowercase() ?: return false
        return embedded.scheme?.lowercase() == "https" && RemoteUrl.isTrustedHost(host)
    }
}
