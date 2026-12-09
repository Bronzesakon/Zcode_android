package com.zcode.remote.core

import java.net.URI

/**
 * 页面版本闸门换出来的 URL：是否只是把 `app_version` 换成了正确值。
 *
 * 为什么需要它（2026-12-09）：页面在 bootstrap 里发现 URL 的 `app_version` 与桌面
 * `desktopAppVersion` 不一致时，会 `location.replace()` 成带正确值的 URL
 * （4.2.0 仍如此，见 docs/android/web-4.2.0-shell-compat-audit.md）。轻壳不学习版本
 * （那需要逐帧观测 WebSocket），所以每次启动都会再撞一次闸门、闪一次整页导航——
 * 除非把页面换出来的那条 URL 记下来。
 *
 * 但这里**绝不能宽进**：URL 里带着 `sid` / `mid` 等凭据，而登录回调（`state` +
 * `code`）、换工作区、页面内其它跳转也都会经过同一条导航回调。所以只接受一种形状：
 * scheme / host / raw path 逐字相同，**参数集合完全一致**，且除 `app_version` 外
 * 每个值都逐字相同，并且新的 `app_version` 非空、与旧值不同。
 *
 * 用 `java.net.URI` 而不是 `android.net.Uri`：这段判定要在纯 JVM 单测里逐条钉死
 * （android.jar 的桩让 Uri 在单测里 parse 成 null，测不了）。
 */
object VersionedUrl {

    /** 换成了新 `app_version` 的 [raw]；任何其它差异一律 null（表示"不要写回"）。 */
    fun replacedAppVersionOnly(stored: String?, raw: String?): String? {
        val old = stored?.trim().orEmpty()
        val next = raw?.trim().orEmpty()
        if (old.isEmpty() || next.isEmpty() || old == next) return null

        val oldUri = parse(old) ?: return null
        val nextUri = parse(next) ?: return null

        if (oldUri.scheme != nextUri.scheme) return null
        if (!oldUri.host.equals(nextUri.host, ignoreCase = true)) return null
        if (oldUri.rawPath.orEmpty() != nextUri.rawPath.orEmpty()) return null

        val oldParams = queryOf(oldUri.rawQuery)
        val nextParams = queryOf(nextUri.rawQuery)
        if (oldParams.keys != nextParams.keys) return null

        val newVersion = nextParams[KEY_VERSION].orEmpty()
        if (newVersion.isEmpty()) return null
        if (oldParams[KEY_VERSION] == newVersion) return null

        for ((key, value) in oldParams) {
            if (key == KEY_VERSION) continue
            if (nextParams[key] != value) return null
        }
        return next
    }

    private const val KEY_VERSION = "app_version"

    private fun parse(value: String): URI? = try {
        URI(value)
    } catch (e: Exception) {
        null
    }

    /**
     * `key=value` 逐段拆开。不做百分号解码：比的是**原始字节**，解码只会掩盖差异
     * （例如 `%2F` 与 `/` 在解码后相等，但它们在 URL 里不是同一条）。
     * 同名键重复出现时保留第一个——与页面拼 URL 的方式一致，也不至于悄悄合并。
     */
    private fun queryOf(rawQuery: String?): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val query = rawQuery.orEmpty()
        if (query.isEmpty()) return out
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val index = part.indexOf('=')
            val key = if (index < 0) part else part.substring(0, index)
            val value = if (index < 0) "" else part.substring(index + 1)
            if (!out.containsKey(key)) out[key] = value
        }
        return out
    }
}
