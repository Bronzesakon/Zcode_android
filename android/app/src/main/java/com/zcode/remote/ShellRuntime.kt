package com.zcode.remote

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.zcode.remote.core.Diagnostics
import com.zcode.remote.core.InjectionReadiness
import com.zcode.remote.core.Prefs
import org.json.JSONObject

/**
 * 壳的进程级运行时。**只做三件事**：注入就绪位、诊断指令队列、页面状态转发。
 *
 * 后端原生核心（relay 直连承载、任务状态、通知、前台保活、交接/恢复策略）已整体删除：
 * 壳现在是纯粹的 WebView 宿主，不再监听页面 socket、不再跑后台承载、不再发通知。
 * 页面 → 原生的桥事件只剩 6 种（见 [onBridgeMessage]），原生 → 页面只剩
 * `window.__zcodeShellDiag(cmd)`（见 [dispatchJsDiag]）。
 *
 * 仍是单例而不是绑定服务：全进程只有一个 Activity、一个 WebView。桥回调跑在 WebView 的
 * JavaBridge 线程上，所以需要与主线程对齐的事情（诊断指令重试、脚本求值）都走
 * [mainHandler]。
 */
object ShellRuntime {

    /** 诊断指令的注入未就绪重试：每 600ms 一次，最多 40 次。 */
    private const val DIAG_RETRY_MS = 600L
    private const val DIAG_MAX_ATTEMPTS = 40

    private lateinit var prefsStore: Prefs

    /**
     * 本类调度用主线程 Handler。API 28+ 用异步 Handler：普通消息在窗口不可见时**不会**被
     * 投递（Choreographer 的 sync barrier 会饿死它），诊断重试因此可能无限期推迟。
     */
    private val mainHandler: Handler =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Handler.createAsync(Looper.getMainLooper())
        } else {
            Handler(Looper.getMainLooper())
        }

    /**
     * 注入就绪位。持有一个 [InjectionReadiness] 实例而不是自己留字段：这段状态放在 core
     * 是为了能在纯 JVM 上单测（本 `object` 一初始化就要 `Looper.getMainLooper()`）。
     *
     * ⚠️ 它的清除点是 [onPageStarted]，而调用者是 `MainActivity` 的 `onPageStarted` 回调。
     * 历史 bug 就出在这里：清除一度没有调用者，就绪位永久 latch 在 `true`，诊断指令被
     * 发进注入层还没 boot 的新文档里，静默丢弃。**一次页面加载必须能把就绪位清掉。**
     */
    private val injectionReadiness = InjectionReadiness()

    /** 只有持有 WebView 的 Activity 注册求值通道，运行时自己不持有任何 View。 */
    @Volatile
    private var jsEvaluator: ((String) -> Unit)? = null

    /** 页面重载通道（契约保留；当前没有原生侧触发点，由宿主注册）。 */
    @Suppress("unused")
    @Volatile
    private var pageReloader: (() -> Unit)? = null

    /** (page state token, theme token) -> 负责给状态栏条带取色的 Activity。 */
    @Volatile
    private var pageStateListener: ((String, String) -> Unit)? = null

    // ------------------------------------------------------------- lifecycle

    fun init(context: Context) {
        if (::prefsStore.isInitialized) return
        prefsStore = Prefs(context.applicationContext)
    }

    fun prefs(): Prefs = prefsStore

    fun setJsEvaluator(evaluator: ((String) -> Unit)?) {
        jsEvaluator = evaluator
    }

    fun setPageReloader(reloader: (() -> Unit)?) {
        pageReloader = reloader
    }

    fun setPageStateListener(listener: ((String, String) -> Unit)?) {
        pageStateListener = listener
    }

    fun isInjectedReady(): Boolean = injectionReadiness.isReady()

    /**
     * 页面开始（重新）加载：注入层从零开始，就绪位必须回到未就绪。
     *
     * 调用者：`MainActivity` 的 `WebViewClient.onPageStarted`。**这条调用不能删**——
     * 就绪位只在这里清，缺了它就会跨页面加载一直留着（见 [injectionReadiness]）。
     */
    fun onPageStarted() {
        injectionReadiness.reset()
    }

    /** 新文档的注入层已报到（由 [onBridgeMessage] 的 `ready` 分支调用）。 */
    fun onPageReloaded() {
        Diagnostics.log("debug", "新文档已报到")
    }

    // ------------------------------------------------------------ bridge input

    /**
     * 注入层上报的唯一入口。永不抛异常：一条畸形消息不能弄坏 WebView 的 JS 桥。
     *
     * 只认 6 种事件：`ready{href,documentId}`、`diag{level,message}`、
     * `pagelog{level,args}`、`pagestate{state,theme,documentId}`、`versiongate{blocked}`；
     * 任何其它事件名记一行 warn（注入层已瘦到只剩这几种，出现别的就是接线漂移）。
     */
    fun onBridgeMessage(json: String) {
        try {
            val root = JSONObject(json)
            val event = root.optString("event")
            when (event) {
                "ready" -> {
                    val data = root.optJSONObject("data") ?: return
                    injectionReadiness.markReady()
                    onPageReloaded()
                    // href 可能带 sid：日志只落到 path，query 一律不进日志。
                    val href = data.optString("href")
                    val safePage = href.substringBefore('?').substringBefore('#').ifEmpty { "?" }
                    Diagnostics.log("info", "注入脚本已就绪 (page=$safePage)")
                }
                "diag" -> {
                    val data = root.optJSONObject("data") ?: return
                    Diagnostics.log(data.optString("level", "info"), data.optString("message", ""))
                }
                "pagelog" -> {
                    // 页面自己的日志汇（window.zcode.log）。生产构建里 console 被短路，
                    // 这是页面生命周期事件唯一的出口。
                    val data = root.optJSONObject("data") ?: return
                    val args = data.optJSONArray("args")
                    val parts = ArrayList<String>(args?.length() ?: 0)
                    for (i in 0 until (args?.length() ?: 0)) {
                        val part = args!!.optString(i)
                        if (part.isNotEmpty()) parts.add(part)
                    }
                    Diagnostics.log(
                        data.optString("level", "info"),
                        "页面: " + parts.joinToString(" ").take(600),
                    )
                }
                "pagestate" -> {
                    // 只收名字（状态名 + 主题名）：色表在 core/PageBarColor.kt，
                    // 壳从不从页面里运行时取色。
                    val data = root.optJSONObject("data") ?: return
                    onPageState(data.optString("state"), data.optString("theme"))
                }
                "versiongate" -> {
                    // 版本闸门阻断式 modal 的出现/消失，注入层在同一拍里探一次。
                    val data = root.optJSONObject("data") ?: return
                    val blocked = data.optBoolean("blocked")
                    Diagnostics.log(
                        if (blocked) "warn" else "info",
                        if (blocked) "版本闸门阻断：页面停在「桌面版本已更新」" else "版本闸门解除",
                    )
                }
                else -> Diagnostics.log("warn", "未知桥事件: $event")
            }
        } catch (e: Exception) {
            Diagnostics.log("warn", "无法解析注入脚本消息: ${e.message}")
        }
    }

    private fun onPageState(state: String, theme: String) {
        if (state.isEmpty()) return
        try {
            pageStateListener?.invoke(state, theme)
        } catch (e: Exception) {
            // 监听者抛异常不能弄坏 WebView 的 JS 桥。
            Diagnostics.log("warn", "应用页面状态失败: ${e.message}")
        }
    }

    // ------------------------------------------------------------------- js

    /**
     * 把指令转给注入层（`window.__zcodeShellDiag`）。注入脚本要等页面 boot 完才就绪，
     * 所以自带重试（最多 40 次 × 600ms）——adb 前台通道（`MainActivity.runDiagCommand`）
     * 也委派到这里，两处不留两份口径。
     */
    fun dispatchJsDiag(cmd: String, attempt: Int = 0) {
        if (jsEvaluator == null) {
            Diagnostics.log("warn", "诊断指令无处执行（JS 求值通道未就绪）：$cmd")
            return
        }
        if (!isInjectedReady()) {
            if (attempt >= DIAG_MAX_ATTEMPTS) {
                Diagnostics.log("warn", "放弃诊断指令（注入脚本未就绪）：$cmd")
                return
            }
            mainHandler.postDelayed({ dispatchJsDiag(cmd, attempt + 1) }, DIAG_RETRY_MS)
            return
        }
        evaluateJs(
            "window.__zcodeShellDiag && window.__zcodeShellDiag(" + JSONObject.quote(cmd) + ");",
        )
    }

    fun evaluateJs(script: String) {
        val evaluator = jsEvaluator
        if (evaluator == null) {
            Diagnostics.log("debug", "尚无 WebView，跳过脚本执行")
            return
        }
        mainHandler.post {
            try {
                evaluator(script)
            } catch (e: Exception) {
                Diagnostics.log("warn", "执行注入脚本失败: ${e.message}")
            }
        }
    }
}
