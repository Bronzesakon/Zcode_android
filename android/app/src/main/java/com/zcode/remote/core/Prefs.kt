package com.zcode.remote.core

import android.content.Context
import android.content.SharedPreferences

/**
 * Persisted shell settings.
 *
 * Deliberately tiny, and deliberately NOT backed up: the stored URL contains
 * session credentials, and res/xml/data_extraction_rules.xml excludes this
 * preference file from both cloud backup and device transfer.
 *
 * 只剩两个键：远程链接与 WebView 远程调试开关。原生核心相关的键
 * （被动旁观、原生核心总开关、通知权限、离开时视图快照、对话恢复记账）已随原生核心一起
 * 删除——旧键不再读写：留一条已死的 SharedPreferences 对壳无害。
 */
class Prefs(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** The remote-control URL, credentials and all. */
    var remoteUrl: String?
        get() = prefs.getString(KEY_REMOTE_URL, null)
        set(value) {
            prefs.edit().apply {
                if (value.isNullOrEmpty()) remove(KEY_REMOTE_URL) else putString(KEY_REMOTE_URL, value)
            }.apply()
        }

    /** Enables WebView remote debugging in release builds (troubleshooting). */
    var webViewDebugging: Boolean
        get() = prefs.getBoolean(KEY_WEBVIEW_DEBUG, false)
        set(value) = prefs.edit().putBoolean(KEY_WEBVIEW_DEBUG, value).apply()

    companion object {
        private const val NAME = "zcode_remote"
        private const val KEY_REMOTE_URL = "remote_url"
        private const val KEY_WEBVIEW_DEBUG = "webview_debugging"
    }
}
