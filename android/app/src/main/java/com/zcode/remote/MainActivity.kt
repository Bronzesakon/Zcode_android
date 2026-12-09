package com.zcode.remote

import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.zcode.remote.core.BlobSavePolicy
import com.zcode.remote.core.Diagnostics
import com.zcode.remote.core.DownloadPlan
import com.zcode.remote.core.PageBarColor
import com.zcode.remote.core.PageBarState
import com.zcode.remote.core.PageTheme
import com.zcode.remote.core.Prefs
import com.zcode.remote.core.RemoteUrl
import com.zcode.remote.core.UploadMime
import com.zcode.remote.core.VersionedUrl
import com.zcode.remote.core.enableThemeEdgeToEdge
import com.zcode.remote.core.padForStatusBarAndIme
import com.zcode.remote.databinding.ActivityMainBinding

/**
 * The shell: a WebView on the real remote page, plus the native pieces the page
 * cannot provide (QR onboarding, file upload/download, Blob save, status-bar fit).
 *
 * Three things in here are load-bearing and easy to break by "cleaning up":
 *
 *  1. The document-start script must be installed BEFORE loadUrl, and must not
 *     be re-installed for the same URL.
 *  2. `webView.onPause()` must never be called. It suspends the WebView's
 *     timers, which stops the page's own relay heartbeat.
 *  3. Back does not finish the Activity: it backgrounds the task, so the page
 *     survives the way it does in the HarmonyOS build.
 *
 * There is no app bar. The page starts directly under the status bar, and the
 * strip above it is painted with the page's own top-surface colour, which the
 * injected layer reports by name (see core/PageBarColor.kt). The former overflow
 * menu's three actions live on the launcher long-press menu instead
 * (res/xml/shortcuts.xml) plus the two native panels.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs

    /**
     * The live WebView. It is normally the one inflated from the layout, but
     * `onRenderProcessGone` **destroys** that instance (a WebView whose renderer
     * died cannot be reused) and puts a fresh one in its place, so every use
     * site has to read this field rather than `binding.webview`.
     */
    private lateinit var webView: WebView

    /** Which page state the status-bar strip is currently painted for. */
    private var pageBarState: PageBarState = PageBarState.DEFAULT

    /** The theme the page resolved for itself; null until it says. */
    private var pageTheme: PageTheme? = null

    /** 最近一次状态栏档位判定的落地 URL：旋转跨 512dp 阈值时用它重算登录面档位。 */
    private var lastSurfaceUri: Uri? = null

    /**
     * 注入脚本缓存。每次主帧加载有三道时机（见 installInjection / injectStable），
     * 都用同一份脚本；只在首次成功读取时缓存，读失败不缓存（下次加载重试）。
     */
    private var injectionScript: String? = null
    private var injectionRegistered = false

    /**
     * Console lines captured from the page for this load. The page is a chatty
     * production SPA and this log is also written to a file that the user is
     * expected to share, so the capture is capped per load rather than endless.
     */
    private var consoleLines = 0

    /** Uptime at onPageStarted, for the "how long did the page take" line. */
    private var pageStartedAt = 0L

    /**
     * onPageFinished callbacks seen for the current document. WebView fires it
     * more than once (SPA history changes, late subframes), and only the first
     * one can be compared against the load start — see onPageFinished.
     */
    private var finishCallbacks = 0

    /**
     * Whether [BRIDGE_NAME] is currently attached to the WebView.
     *
     * The bridge is only for the remote-control page. OAuth pages now load in
     * this same WebView (they must, or the callback cannot read the
     * sessionStorage nonce), so the bridge is detached for them and reattached
     * before the remote page's document-start script runs.
     *
     * **必须从 `false` 起步**：新 WebView 里没有任何 `addJavascriptInterface`。
     * 这里若写 `true`，冷启动第一次 `setBridgeAttached(true)` 会因"状态未变"早退，
     * 桥永远挂不上 —— 注入层照常跑（DOM 注入都生效），但所有 `post()` 静默丢帧：
     * 状态栏条带停在 boot-shell #FAFAFA、通知/诊断全无，且**只有**先经过一次
     * 登录页（detach 把值改成 false）再回来才会自愈（2026-11-05 真机 CDP 实证）。
     */
    private var bridgeAttached = false

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (contents.isNullOrEmpty()) {
            return@registerForActivityResult
        }
        val url = RemoteUrl.extractFromScannedText(contents)
        if (url == null) {
            toast(getString(R.string.error_bad_url))
        } else {
            Diagnostics.info("扫码得到有效链接")
            applyUrl(url)
        }
    }

    /**
     * The `<input type="file">` callback currently waiting for a pick. It lives
     * here rather than in the dialog because the result arrives after the dialog
     * is gone, and it must be invoked exactly once or the page's upload hangs.
     */
    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null

    // Four launchers rather than two: FileChooserParams says whether the page
    // asked for one file or many, and each picker has its own contract. Both
    // photo contracts fall back to ACTION_OPEN_DOCUMENT by themselves on devices
    // without the photo picker, so no manual fallback is needed.

    private val photoPickerSingle = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri -> deliverPickedFiles(uri?.let { listOf(it) }.orEmpty()) }

    private val photoPickerMultiple = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(MAX_UPLOAD_ITEMS),
    ) { uris -> deliverPickedFiles(uris) }

    private val documentPickerSingle = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> deliverPickedFiles(uri?.let { listOf(it) }.orEmpty()) }

    private val documentPickerMultiple = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> deliverPickedFiles(uris) }

    /** 4.0「另存为」生成的 Blob 经页面桥分块写入缓存后，由这个选择器落盘。 */
    private val createDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri -> blobSaveManager?.onDocumentSelected(uri) }

    private var blobSaveManager: BlobSaveManager? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        // Must precede setContentView: see enableThemeEdgeToEdge().
        enableThemeEdgeToEdge()
        super.onCreate(savedInstanceState)
        ShellRuntime.init(this)
        prefs = ShellRuntime.prefs()

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        webView = binding.webview
        blobSaveManager = BlobSaveManager(this, { webView }, createDocumentLauncher)
        savedInstanceState?.let { blobSaveManager?.restoreState(it) }
        // targetSdk 35 forces edge-to-edge. The top inset becomes the page's top
        // padding so the page's own header is not covered by the status bar's
        // clock; the bottom is left immersed on purpose (see the function).
        binding.root.padForStatusBarAndIme()
        // Before the page says anything, the strip takes the boot surface for the
        // *current* system appearance, so there is never a frame with light icons
        // on a light strip.
        applyStatusBarSurface()

        binding.btnScan.setOnClickListener { startScan() }
        binding.btnPaste.setOnClickListener { pasteFromClipboard() }
        binding.btnManual.setOnClickListener { showManualEntry() }
        binding.btnRetry.setOnClickListener { reloadPage() }
        binding.btnChangeUrl.setOnClickListener { showSetup() }
        binding.btnSettings.setOnClickListener { openSettings() }

        configureWebView()
        installBackHandling()
        // 求值通道必须先于 handleIntent 注册：ACTION_DIAG 会在同一个调用栈里走到
        // ShellRuntime.dispatchJsDiag，而它在 jsEvaluator 为空时**直接放弃、不排队**
        // ——冷启动的第一条诊断指令会这样丢掉，偏偏冷启动正是那个重试队列存在的理由。
        // （configureWebView 已跑过，webView 就绪。）
        ShellRuntime.setJsEvaluator { script -> webView.evaluateJavascript(script, null) }
        ShellRuntime.setPageReloader {
            ShellRuntime.onPageStarted()
            webView.reload()
        }
        // The intent may already have decided what the screen should be — asking
        // for a new link must not be undone by the automatic load right below.
        val intentHandled = handleIntent(intent)
        // 页面状态上报不必跟着提前：它只由注入层从页面里报来，而 handleIntent 里那次
        // loadUrl 的新文档至少还要一个主循环轮次才 boot，届时这里早已注册完。
        ShellRuntime.setPageStateListener { state, theme ->
            onPageStateReported(state, theme)
        }

        if (!intentHandled) {
            val stored = prefs.remoteUrl
            if (stored == null) {
                showSetup()
            } else {
                applyUrl(stored)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    // --------------------------------------------------------------- web view

    private fun configureWebView() {
        val webView = this.webView
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // WebSQL 已废弃但在受支持范围内仍生效（setter 默认为 false）；本行是唯一开启点，故抑制而非删除。
            @Suppress("DEPRECATION")
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            // Deliberately NOT setting useWideViewPort / loadWithOverviewMode:
            // they exist to make legacy desktop pages fit, and on a responsive
            // SPA they can make the viewport width disagree with the visible
            // area (content then looks off-centre relative to the scrollbar).
            // The default UA is kept deliberately: the page does its own mobile
            // feature detection and a custom UA could change its behaviour.
        }
        // 桥（ZCodeShell）**不在这里挂**：它由 setBridgeAttached 独占管理，按落地 URL
        // 在 onPageStarted / shouldOverrideUrlLoading 决定挂/摘。这里无条件挂会让
        // 登录/授权页也拿到桥（审查 P1-5：重建后 bridgeAttached=false 与实参 false
        // 相等，setBridgeAttached 早退，接口就留在 OAuth 文档上了）。
        if (BuildConfig.DEBUG || prefs.webViewDebugging) {
            WebView.setWebContentsDebuggingEnabled(true)
            Diagnostics.info("WebView 远程调试已启用")
        }
        // §5.5: stops the renderer being deprioritised/reclaimed while the app
        // is backgrounded. This is an INSTANCE method — verified against AOSP
        // WebView.java (`public void setRendererPriorityPolicy(int, boolean)`),
        // not the static call the migration doc's shorthand suggested.
        webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)

        // 滚动条只归注入层管（见 assets/inject.js 第 7 节）：网页自己的
        // `::-webkit-scrollbar{width:14px}` 决定了布局要留出 14px，而 Chromium 在
        // 安卓上不画自己的合成器滚动条——官方源码注释写得很直白：
        // `// Android WebView uses system scrollbars, so make ours invisible.`
        // （codereview.chromium.org/2620743003）。所以那条"默认样式"的滚动条是
        // **Android View 画的**，网页 CSS 只能决定它占多宽。
        //
        // 注入层负责把宽度归零（布局回正）并自绘一条与网页同款式的悬浮指示条；
        // 这里再把 View 层那条多余的默认条关掉，否则它会压在指示条旁边一起显示。
        // 关掉它不影响滚动本身，也不影响页面内其它滚动容器的可用性。
        webView.isVerticalScrollBarEnabled = false
        webView.scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                if (!request.isForMainFrame) return false
                // D2：子资源与下载一律放行 —— 只有「非可信域 + 主框架 + 非下载」
                // 三条同时成立才把用户交给系统浏览器。
                if (RemoteUrl.isDownloadUrl(request.url.toString())) {
                    Diagnostics.info("下载链接留在 WebView（不拦截）")
                    return false
                }
                val uri = request.url
                if (RemoteUrl.isTrustedNavigation(uri)) {
                    // OAuth 页面（chat.z.ai 授权、bigmodel.cn 登录、zcode.z.ai 回调）
                    // 必须留在本 WebView：网页把登录 nonce 存在 sessionStorage，回调页
                    // 只有共用同一存储上下文才能校验通过。桥只给远程页，登录页不暴露。
                    val allowed = RemoteUrl.isAllowed(uri)
                    if (!allowed) {
                        // 离开远程页前焚掉 pin 标记（审查注入层 P2-3）：登录/回调不该把
                        // "上次在对话页"带进下一轮。best-effort——JS 一般赶在导航提交前跑完；
                        // 就算没赶上，document-start 的"用完即焚"也兜底。
                        webView.evaluateJavascript(PIN_CLEAR_JS, null)
                    }
                    setBridgeAttached(allowed)
                    return false
                }
                // 其余外部链接交给系统浏览器。**先启动、成功才焚 pin**（审查2 Kotlin P2-E）：
                // 启动失败（ActivityNotFoundException）时哪儿都没去，白焚会丢一次窄窗口恢复。
                Diagnostics.info("外部链接交给系统浏览器: ${uri.host}")
                val started = try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (e: ActivityNotFoundException) {
                    true
                }
                if (started) {
                    webView.evaluateJavascript(PIN_CLEAR_JS, null)
                }
                return started
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                consoleLines = 0
                finishCallbacks = 0
                pageStartedAt = SystemClock.elapsedRealtime()
                Diagnostics.info("网页开始加载")
                // 兜底：服务端重定向未必经过 shouldOverrideUrlLoading，
                // 这里按落地的文档再对齐一次桥的挂载状态。
                setBridgeAttached(RemoteUrl.isAllowed(Uri.parse(url)))
                // 闸门②的替代：页面自己把 app_version 换对之后，把那条 URL 记下来。
                maybePersistVersionedUrl(url)
                // D5：登录/授权面没有注入层 ⇒ 状态名与色值只能在这里按 URL 先给，
                // 否则整条登录链路都停在 boot 色上（`pageTheme` 恒 null，深色下还会
                // 因 D8 那个 bug 变成"深图标压深底"）。页面回推（远程页）时照常纠正。
                onPageStartedSurface(Uri.parse(url))
                // 与上面那条 boot 底色同理：上一份文档的注入层已随文档一起销毁，
                // 「已就绪」标记必须同时归零。
                // 这是该标记**唯一**的复位点——此前零调用者，于是一旦置真就永不回落：
                // 重载后设置页误报「已就绪」，而据此放行的重试闸门——
                // ShellRuntime.dispatchJsDiag（诊断指令唯一的队列）——会把指令发进
                // 注入层还没 boot 的新文档，`window.__zcodeShell*` 尚不存在，静默丢弃。
                // 复位**必须在下面补注之前**：新文档的 ready 由注入层跑完后异步重报
                // （inject.js 末尾 post('ready') → ShellRuntime 的 "ready" 分支），
                // 先复位再补注，复位就不可能盖掉一条活着的注入。
                ShellRuntime.onPageStarted()
                // 稳定注入第二道：document-start 因任何形态失效时，这里以最早
                // 可得的时机补注。幂等守卫让已注入的文档近乎零成本地跳过。
                injectStable(view, url)
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                super.onPageCommitVisible(view, url)
                // 登录面之间的 SPA 跳转不会再触发 onPageStarted（审查 Kotlin P2-4）：
                // 首帧可见时按落地 URL 再对一次状态栏档位（幂等；远程页随后被页面回推纠正）。
                onPageStartedSurface(Uri.parse(url))
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                finishCallbacks += 1
                val elapsed = if (pageStartedAt > 0L) {
                    SystemClock.elapsedRealtime() - pageStartedAt
                } else {
                    -1L
                }
                // Only the FIRST finish callback can be measured against the load
                // start. Later ones (SPA route changes, late frames) share that
                // start point, so measuring them produced absurd numbers like
                // "用时 736007 ms" for a document whose own timing said ttfb=397 ms.
                // Report the index instead and let the number stand alone.
                if (elapsed >= 0L) {
                    pageStartedAt = 0L
                }
                // The console count is printed on purpose: it is the one number
                // that says whether the page's own logs are reaching the file at
                // all, which a silent "0 行" makes obvious.
                Diagnostics.info(
                    "网页加载完成(第 ${finishCallbacks} 次回调)" +
                        (if (elapsed >= 0L) "，用时 $elapsed ms" else "") +
                        " · ${RemoteUrl.toDisplayString(url)}" +
                        " · 控制台已捕获 $consoleLines 行",
                )
                hideError()
                // 稳定注入第三道：加载完成再兜一次（幂等）。
                injectStable(view, url)
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                super.onReceivedError(view, request, error)
                if (!request.isForMainFrame) return
                val description = error.description?.toString().orEmpty()
                Diagnostics.log("warn", "网页加载失败: $description")
                showError(getString(R.string.error_network) + if (description.isEmpty()) "" else "\n($description)")
            }

            /**
             * 渲染进程死亡（OOM / 崩溃）：返回 true **阻止系统杀掉整个应用**，然后换一个
             * 新 WebView 把原 URL 重新装上——旧实例连同它的渲染器一起不可再用。
             *
             * 不落冷启动、不闪失败页：重建后按原 URL 直接重新加载。
             */
            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail,
            ): Boolean {
                Diagnostics.log(
                    "warn",
                    "渲染进程终止（crashed=${detail.didCrash()}）——重建 WebView 并恢复原 URL",
                )
                // Activity 已经结束/销毁时不能再往死窗口上加 WebView；返回 true 只是
                // 阻止系统连带杀进程，不需要（也无法）重建（审查 P1-4）。
                if (isFinishing || isDestroyed) return true
                rebuildWebViewAfterRendererGone(view)
                return true
            }
        }

        // File uploads. WebView ships no default chooser, so without this the
        // page's <input type="file"> silently does nothing.
        webView.webChromeClient = object : WebChromeClient() {
            /**
             * The page's own console, routed into the shell's diagnostics.
             *
             * This exists because the questions that matter here — "why does a
             * conversation take ten seconds to open", "what did the app do when
             * the fluid cloud showed up" — are answered by the page's own logs,
             * and the shell has no other way to see them: without adb there is no
             * remote inspector, and the log file is the only channel the phone
             * can hand back. The injected script reports its own numbers the same
             * way (see assets/inject.js), so both land in one timeline.
             */
            override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                val level = when (msg.messageLevel()) {
                    ConsoleMessage.MessageLevel.ERROR -> "error"
                    ConsoleMessage.MessageLevel.WARNING -> "warn"
                    else -> "web"
                }
                if (consoleLines > MAX_CONSOLE_LINES) {
                    return true
                }
                consoleLines += 1
                if (consoleLines == MAX_CONSOLE_LINES + 1) {
                    Diagnostics.log(
                        "info",
                        "[web] 控制台输出已达 ${MAX_CONSOLE_LINES} 行上限，本次加载后续省略",
                    )
                    return true
                }
                Diagnostics.log(level, "[web:${msg.lineNumber()}] ${condense(msg.message())}")
                return true
            }

            override fun onProgressChanged(view: WebView, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                if (newProgress == 100) {
                    Diagnostics.info("网页渲染进度 100%")
                }
            }

            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: WebChromeClient.FileChooserParams,
            ): Boolean {
                if (fileChooserParams.mode == WebChromeClient.FileChooserParams.MODE_SAVE) {
                    // Saving is a separate flow (ACTION_CREATE_DOCUMENT) and is
                    // not implemented yet. Returning false keeps the previous
                    // behaviour instead of holding a callback we never fire.
                    Diagnostics.log("warn", "网页请求保存文件，暂未实现（MODE_SAVE）")
                    return false
                }
                // A second request while one is still pending would strand the
                // first callback and freeze that input.
                if (pendingFileCallback != null) {
                    Diagnostics.log("warn", "上传请求：上一个选择仍未返回，先取消它")
                }
                pendingFileCallback?.onReceiveValue(null)
                pendingFileCallback = filePathCallback
                showUploadSourceDialog(fileChooserParams)
                return true
            }
        }

        // 系统下载器：WebView 自己不带下载器，页面点下载链接时没有 listener 就会
        // 停在空白页（D2 只是把链接"放行"进 WebView，真正把文件拿下来靠这里）。
        // configureWebView() 在首建与渲染器重建两条路径上都会跑，所以 listener 两边都在。
        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (BlobSavePolicy.isAllowedUrl(url)) {
                // 正常路径由 document-start 的 anchor click hook 接走；这里兜住
                // 任何仍触发 DownloadListener 的 blob:，文件名只能退回 header/通配。
                val name = DownloadPlan.fileNameOf(
                    "https://blob.invalid/download", contentDisposition, mimeType,
                )
                blobSaveManager?.begin(url, name, mimeType)
            } else {
                enqueueDownload(url, userAgent, contentDisposition, mimeType)
            }
        }
    }

    /**
     * 把一次下载交给系统 `DownloadManager`：带 WebView 的 cookie 与 UA（页面下载几乎
     * 都要登录态，缺了就是 401/403），落到公共 Downloads 目录（API ≤28 退应用私有目录，
     * 本应用不申请存储权限）。进度与完成通知由 DownloadManager 自己发。
     *
     * 日志只记文件名与 host——URL 里的凭证（sid/mid/token）严禁进日志。
     */
    private fun enqueueDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
    ) {
        val plan = DownloadPlan.of(url, contentDisposition, mimeType)
        if (plan == null) {
            Diagnostics.log("warn", "下载：非 http(s) 链接（无重放地址），不交给下载器")
            return
        }
        try {
            val request = DownloadManager.Request(Uri.parse(plan.url))
                .setTitle(plan.fileName)
                .setDescription(plan.host)
                .setMimeType(plan.mimeType)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setAllowedOverMetered(true)
            CookieManager.getInstance().getCookie(plan.url)?.let {
                request.addRequestHeader("Cookie", it)
            }
            if (!userAgent.isNullOrBlank()) {
                request.addRequestHeader("User-Agent", userAgent)
            }
            if (Build.VERSION.SDK_INT >= 29) {
                request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, plan.fileName)
            } else {
                // API ≤28 写公共 Downloads 要 WRITE_EXTERNAL_STORAGE（本应用不申请）；
                // 退到应用私有目录，完成通知仍能直接打开文件。
                request.setDestinationInExternalFilesDir(this, Environment.DIRECTORY_DOWNLOADS, plan.fileName)
            }
            val id = (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            Diagnostics.log("info", "下载已交给系统下载器：${plan.fileName}（${plan.host}，id=$id）")
        } catch (e: Exception) {
            Diagnostics.log("warn", "下载入队失败：${e.javaClass.simpleName}")
        }
    }

    /**
     * 渲染器死了之后换一个新的 WebView。
     *
     * 旧实例**必须销毁**（它的渲染器进程已经不在，继续用只会一直空白），新实例插回
     * 根布局的第 0 层（WebView 在最底下，面板仍在上面），然后把 document-start
     * 注入与桥重新装上、按原 URL 加载。
     */
    private fun rebuildWebViewAfterRendererGone(dead: WebView) {
        val candidate = dead.url?.takeIf { it.isNotEmpty() } ?: prefs.remoteUrl
        // 只恢复远程页：about:blank / chrome-error:// / 一次性 OAuth 回调（带 code，
        // 重放会得到授权失败页）都不能原样重放。校验不过就回扫码页（审查 P1-4）。
        val url = candidate?.takeIf { RemoteUrl.isAllowed(Uri.parse(it)) }
        detachAndDestroy(dead)
        // webView 字段必须指向**活**实例：接入页的扫码/粘贴/手动入口与后续任何
        // evaluateJavascript 都打在它上；留着死实例 = 壳卡死在接入页（审查2 P1-1）。
        installFreshWebView()
        if (url == null) {
            Diagnostics.log("warn", "渲染进程终止时页面不是可恢复的远程页，回接入页")
            showSetup()
            return
        }
        setBridgeAttached(RemoteUrl.isAllowed(Uri.parse(url)))
        applyStatusBarSurface()
        Diagnostics.info("重建完成，重新加载: ${RemoteUrl.toDisplayString(url)}")
        webView.loadUrl(url)
    }

    /** 造一个全新 WebView 并接好全部宿主配置（配置/注入注册/下载器），塞回根布局第 0 层。 */
    private fun installFreshWebView() {
        val fresh = WebView(this)
        fresh.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        binding.root.addView(fresh, 0)
        webView = fresh
        // 新实例上没有 document-start 注册，也没有桥：两份守卫都归零后重装。
        injectionRegistered = false
        bridgeAttached = false
        configureWebView()
        installInjection()
    }

    /** 把死掉的 WebView 从布局摘掉并销毁；重建的两个出口（可恢复 / 不可恢复）共用。 */
    private fun detachAndDestroy(dead: WebView) {
        try {
            binding.root.removeView(dead)
        } catch (e: Exception) {
            Diagnostics.log("debug", "移除旧 WebView 失败: ${e.message}")
        }
        try {
            dead.destroy()
        } catch (e: Exception) {
            Diagnostics.log("warn", "销毁旧 WebView 失败: ${e.message}")
        }
    }

    /**
     * 稳定注入：任何一次主帧加载都有三道互相独立的时机，缺哪道都兜得住——
     *   1. document-start（addDocumentStartJavaScript）：主道，抢在页面任何
     *      脚本之前，能拿到首帧 WebSocket。注册挂在 WebView 实例上、跨 loadUrl
     *      持续生效，同一实例只注册一次，避免重载累积注册。
     *   2. onPageStarted：页面开始加载即补注。document-start 因任何未知的
     *      上层/引擎形态没有生效时，这里是最早的可得时机。
     *   3. onPageFinished：加载完成再兜一道。
     * 脚本自带 __zcodeShellInstalled 幂等守卫：已注入的文档里重复执行近零成本。
     * 后两道只在 document-start 失效时才真正装上（会漏首帧、通知恢复延迟，
     * inject.js 会打「注入未在 document-start 生效」的取证行）——远好于整层缺席。
     */
    private fun ensureInjectionScript(): String? {
        injectionScript?.let { return it }
        val body = (readAsset("blob-save.js") ?: "") + "\n" + (readAsset("inject.js") ?: "")
        if (body.isBlank()) return null
        // 路径闸：document-start 的规则覆盖整个 *.z.ai，而登录授权页（chat.z.ai）
        // 和回调页（zcode.z.ai/web-remote/callback）现在也留在本 WebView 里。
        // 注入层只服务远程控制页，其它路径直接退出，不装观察器、不碰 DOM。
        val script = "(function(){if(window.__zcodeShellInstalled)return;" +
            "if(location.pathname.indexOf('/remote')!==0)return;\n$body\n})();"
        injectionScript = script
        return script
    }

    private fun installInjection() {
        if (injectionRegistered) return
        val script = ensureInjectionScript()
        if (script == null) {
            Diagnostics.log("error", "注入脚本缺失，界面贴合与 Blob 保存将不可用")
            return
        }
        val webView = this.webView
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            val rules = setOf("https://$ALLOWED_ROOT", "https://*.$ALLOWED_ROOT")
            WebViewCompat.addDocumentStartJavaScript(webView, script, rules)
            injectionRegistered = true
            Diagnostics.info("已安装 document-start 注入 (${rules.joinToString()})")
        } else {
            Diagnostics.log(
                "warn",
                "系统 WebView 不支持 document-start 注入，依赖加载期补注（可能漏首帧）",
            )
        }
    }

    private fun setBridgeAttached(attached: Boolean) {
        if (attached == bridgeAttached) return
        if (attached) {
            webView.addJavascriptInterface(
                WebAppBridge(blobSaveManager), BRIDGE_NAME,
            )
        } else {
            webView.removeJavascriptInterface(BRIDGE_NAME)
        }
        bridgeAttached = attached
        Diagnostics.info("页面桥: ${if (attached) "已挂载" else "已摘除"}")
    }

    private fun injectStable(view: WebView, url: String) {
        // 只给远程页注入。OAuth 页面（chat.z.ai / bigmodel.cn / 回调页）虽然也
        // 留在本 WebView，但它们不是远程控制页，没有 __zcodeShell* 的消费者；
        // 把任务数据相关的注入层带进登录页既无收益，也扩大了暴露面。
        if (!RemoteUrl.isAllowed(Uri.parse(url))) return
        val script = ensureInjectionScript() ?: return
        view.evaluateJavascript(script, null)
    }

    private fun readAsset(name: String): String? = try {
        assets.open(name).bufferedReader().use { it.readText() }
    } catch (e: Exception) {
        Diagnostics.log("error", "读取 $name 失败: ${e.message}")
        null
    }

    // ------------------------------------------------------------------- url

    /**
     * 把页面自己换过的 URL 记下来（闸门②的替代，2026-12-09）。
     *
     * 页面在 bootstrap 里发现 URL 的 `app_version` 与桌面版本不一致时，会
     * `location.replace()` 成带正确值的 URL（4.2.0 仍在，见
     * docs/android/web-4.2.0-shell-compat-audit.md）。壳不学习版本（那需要逐帧观测
     * WebSocket），于是每次启动都会再撞一次闸门、闪一次整页导航——除非记住页面换出来
     * 的那条 URL。这里在**原生侧**记：只读导航回调，不碰任何帧。
     *
     * 只接受"仅 app_version 不同"的替换：scheme/host/path 与其余参数必须逐字相同，
     * 且新 URL 仍须过 [RemoteUrl.isAllowed]。登录回调（`state` / `code`）、换工作区、
     * 页面内跳转都会改动别的参数，因此天然被挡住，不会把凭据或另一条链接写进 Prefs。
     */
    private fun maybePersistVersionedUrl(raw: String) {
        val stored = prefs.remoteUrl ?: return
        if (raw == stored) return
        // 形状判定在纯逻辑里（core/VersionedUrl，有 JVM 单测）：只接受"仅 app_version
        // 不同"的替换。这里再套一次白名单，保证写进 Prefs 的一定还是 z.ai 远控链接。
        val candidate = VersionedUrl.replacedAppVersionOnly(stored, raw) ?: return
        val uri = try {
            Uri.parse(candidate)
        } catch (e: Exception) {
            return
        }
        if (!RemoteUrl.isAllowed(uri)) return
        prefs.remoteUrl = candidate
        Diagnostics.info(
            "版本闸门换 URL：已回写 app_version=${uri.getQueryParameter("app_version")}（下次启动不再触发）",
        )
    }

    private fun applyUrl(url: String) {
        prefs.remoteUrl = url
        Diagnostics.info("加载远程页面: ${RemoteUrl.toDisplayString(url)}")
        webView.visibility = View.VISIBLE
        binding.setupPanel.visibility = View.GONE
        hideError()
        // document-start 注册跨重载保留；加载开始/完成的补注仍兜住引擎失效。
        installInjection()
        // 桥必须在 loadUrl **之前**挂：addJavascriptInterface 只有在文档的 JS 上下文
        // 建立时在场，才能保证 document-start 的注入层第一次 post() 就找得到它。
        // 只靠 onPageStarted 对齐时，冷启动首份文档会整段丢失（2026-11-05 真机实证）。
        setBridgeAttached(RemoteUrl.isAllowed(Uri.parse(url)))
        webView.loadUrl(url)
    }

    private fun reloadPage() {
        val url = prefs.remoteUrl ?: return showSetup()
        hideError()
        installInjection()
        // 同 applyUrl：重载是一次新文档，桥应当在 loadUrl 前就在位。
        setBridgeAttached(RemoteUrl.isAllowed(Uri.parse(url)))
        // 已经在远程页上时走 reload() 而不是 loadUrl：loadUrl 会垫一条**同 URL、
        // state 为空**的新历史条目，后台交还自愈后用户按返回键，第一下会落回垫层
        // 下面那条旧 chat 条目——页面重新进对话，看起来就是"返回键无效"
        // （用户 2026-11-07 指认的残留场景）。reload() 原地刷新：history.state
        // 保留（页面自己回到对话），后退栈不被污染。
        val current = webView.url
        val onRemotePage = current != null &&
            RemoteUrl.isAllowed(Uri.parse(current)) &&
            RemoteUrl.authSurfaceOf(Uri.parse(current)) == null
        if (onRemotePage) {
            webView.reload()
        } else {
            webView.loadUrl(url)
        }
    }

    private fun showSetup() {
        webView.visibility = View.GONE
        binding.errorPanel.visibility = View.GONE
        binding.setupPanel.visibility = View.VISIBLE
    }

    private fun showError(message: String) {
        webView.visibility = View.GONE
        binding.setupPanel.visibility = View.GONE
        binding.errorPanel.visibility = View.VISIBLE
        binding.errorText.text = message
    }

    private fun hideError() {
        binding.errorPanel.visibility = View.GONE
        if (prefs.remoteUrl != null) {
            webView.visibility = View.VISIBLE
        }
    }

    private fun startScan() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt(getString(R.string.setup_scan))
            setBeepEnabled(false)
            setOrientationLocked(false)
            setBarcodeImageEnabled(false)
        }
        try {
            scanLauncher.launch(options)
        } catch (e: Exception) {
            Diagnostics.log("warn", "无法启动扫码: ${e.message}")
            toast(getString(R.string.error_no_scanner))
        }
    }

    private fun pasteFromClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()
        val url = RemoteUrl.extractFromScannedText(text)
        if (url == null) {
            toast(getString(R.string.error_clipboard_empty))
        } else {
            applyUrl(url)
        }
    }

    private fun showManualEntry() {
        val input = EditText(this).apply {
            hint = getString(R.string.setup_manual_hint)
            setSingleLine(true)
        }
        val container = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.setup_manual_title)
            .setView(container)
            .setPositiveButton(R.string.setup_ok) { _, _ ->
                val url = RemoteUrl.normalize(input.text?.toString())
                if (url == null) toast(getString(R.string.error_bad_url)) else applyUrl(url)
            }
            .setNegativeButton(R.string.setup_cancel, null)
            .show()
    }

    // ------------------------------------------------------- status bar surface
    //
    // The app bar is gone, so the strip behind the status bar *is* the top of the
    // page's own chrome and has to be painted with the page's top-surface colour.
    // The injected layer reports names (which page state, which theme) and the
    // fixed table in core/PageBarColor.kt turns them into literals — the shell
    // never reads a colour out of the page at runtime, same rule as the
    // HarmonyOS build.

    /**
     * Called from the WebView's bridge thread. Hop to the main thread before
     * touching views; the state is deduped there too, because a busy page emits
     * several reports per second.
     */
    private fun onPageStateReported(stateToken: String?, themeToken: String?) {
        runOnUiThread {
            val state = PageBarColor.stateOf(stateToken)
            val theme = PageBarColor.themeOf(themeToken)
            if (state == pageBarState && theme == pageTheme) {
                return@runOnUiThread
            }
            pageBarState = state
            pageTheme = theme
            applyStatusBarSurface()
        }
    }

    private fun applyStatusBarSurface() {
        val surfaceState = pageBarState
        // D8：颜色与图标必须用**同一个**解析结果。登录页 `pageTheme` 恒 null，
        // 旧代码颜色按系统夜景、图标按「页面说浅色」⇒ 深色下深图标压在 #171717 上。
        // 与鸿蒙同一条规则：运行时零取色，状态名/主题 → 固定色表。
        val dark = PageBarColor.darkFor(surfaceState, pageTheme, isSystemDark())
        val color = PageBarColor.resolve(surfaceState, dark)
        // The strip is the root's own background: the root is padded down by the
        // status bar inset, so this colour shows exactly in that strip and
        // nowhere else (the WebView covers everything below it).
        binding.root.setBackgroundColor(color)
        // WebView 首绘之前的底色也要与条带同色：冷启动时条带已画上 shell 色，而
        // WebView 默认底是白——用户看到的就是「状态栏一条色、屏幕一张白」的开屏缝
        //（2026-09-28 真机截图）。页面预渲染壳的首帧底色就是 shell 色（:root 兜底的
        // neutral-50/900，与色表逐项一致），所以缝只存在于首绘之前；页面完成首绘后
        // 自己的背景盖掉这个底色。深色主题顺带消灭开屏白闪。
        if (::webView.isInitialized) webView.setBackgroundColor(color)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.isAppearanceLightStatusBars = PageBarColor.appearanceLightStatusBars(dark)
        // The gesture bar floats over the page, so its icons have to agree with
        // the page too. Only matters for 3-button navigation (API 26+).
        controller.isAppearanceLightNavigationBars = PageBarColor.appearanceLightStatusBars(dark)
        Diagnostics.info(PageBarColor.describe(surfaceState, pageTheme, color))
    }

    /**
     * 新文档起步时该用的那一档表面。
     *
     * 远程页：回到 boot-shell（壳在、主题类未挂），否则重载会留着**上一份文档**的
     * 头部色；登录/授权面：按 URL 直接给 D4 的专用色，不等一个永远不会来的回推。
     */
    private fun onPageStartedSurface(uri: Uri) {
        lastSurfaceUri = uri
        val surface = RemoteUrl.authSurfaceOf(uri)
        if (surface == null) {
            pageTheme = null
            pageBarState = PageBarState.BOOT_SHELL
            applyStatusBarSurface()
            return
        }
        val narrow = resources.configuration.screenWidthDp <= AUTH_NARROW_MAX_DP
        val state = PageBarColor.authStateFor(surface, isSystemDark(), narrow)
        Diagnostics.info("登录/授权面：${surface.name} → ${state.token}")
        pageTheme = null
        pageBarState = state
        applyStatusBarSurface()
    }

    private fun isSystemDark(): Boolean =
        (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    override fun onResume() {
        super.onResume()
        // The page's theme can have changed while the app was away, and a system
        // dark-mode switch does not mutate its DOM — so ask for a fresh report
        // instead of waiting for the observer. `pagestate` 是注入层诊断指令之一，
        // 排队/重放统一由 ShellRuntime.dispatchJsDiag 负责。
        ShellRuntime.dispatchJsDiag("pagestate")
    }

    override fun onPause() {
        // Intentionally NOT calling webView.onPause(): it would suspend the
        // page's timers (including its relay heartbeat).
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // `uiMode` 在 manifest 里声明为不重建（保活窗口），系统深浅切换不会走
        // Activity 重建：登录面又没有注入层回推，条带/图标会停在旧值（审查 Kotlin P2-2）。
        // 这里按当前状态重算一次（幂等；auth 面是 fixedDark，远程页由页面回推纠正）。
        applyStatusBarSurface()
        // 旋转跨 512dp 阈值会换登录面的窄/宽档（审查2 Kotlin P2-6）：按最后落地的
        // URL 重算一次；远程页 onPageStartedSurface 会落回 BOOT_SHELL，同样幂等。
        lastSurfaceUri?.let { onPageStartedSurface(it) }
    }

    private fun installBackHandling() {
        onBackPressedDispatcher.addCallback(this) {
            if (webView.visibility == View.VISIBLE && webView.canGoBack()) {
                webView.goBack()
                return@addCallback
            }
            if (binding.setupPanel.visibility == View.VISIBLE) {
                finish()
                return@addCallback
            }
            // Background the task instead of finishing: keeping the Activity
            // alive is what keeps the WebView (and its socket) alive.
            moveTaskToBack(true)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        blobSaveManager?.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        blobSaveManager?.onDestroy(isFinishing)
        // A callback that outlives the WebView would leak it, and the page would
        // sit waiting on that input forever.
        pendingFileCallback?.onReceiveValue(null)
        pendingFileCallback = null
        // Drop the evaluator: it closes over this Activity's binding.
        ShellRuntime.setJsEvaluator(null)
        ShellRuntime.setPageReloader(null)
        ShellRuntime.setPageStateListener(null)
        super.onDestroy()
    }

    // --------------------------------------------------------------- intents

    /**
     * Acts on the intent the Activity was started (or re-started) with.
     *
     * @return true when the intent has already put the screen into the state the
     *   user asked for, so [onCreate] must not run its automatic "load the stored
     *   URL" step on top of it. The two shortcut actions return opposite values
     *   on purpose: 换个链接 replaces the screen (so it must win), while 打开设置
     *   just pushes a screen on top (so the page still has to load underneath).
     */
    private fun handleIntent(intent: Intent?): Boolean {
        if (intent?.action == ACTION_DIAG) {
            // adb 驱动的诊断测试点（KICK 实验 / 手动轻推 / 体征快照）：
            //   adb shell am start -n com.zcode.remote/.MainActivity \
            //       -a com.zcode.remote.action.DIAG --es diag_cmd kick_test
            runDiagCommand(intent.getStringExtra(EXTRA_DIAG_CMD).orEmpty())
            return false
        }
        if (intent?.action == ACTION_RELOAD) {
            reloadPage()
            return prefs.remoteUrl != null
        }
        if (intent?.action == ACTION_SCAN) {
            // Launcher long-press -> 重新扫码. With no stored link the setup panel
            // *is* the scanner entry, so going there is the same action; with one
            // stored, the page keeps loading behind the scanner.
            if (prefs.remoteUrl == null) {
                showSetup()
                return true
            }
            startScan()
            return false
        }
        if (intent?.action == ACTION_OPEN_SETTINGS) {
            openSettings()
            return false
        }
        if (intent?.action == SettingsActivity.ACTION_CHANGE_URL) {
            // The settings screen asked for a new link.
            showSetup()
            return true
        }
        return false
    }

    // --------------------------------------------------------------- diag adb

    /**
     * 前台诊断入口（adb `am start … -a com.zcode.remote.action.DIAG --es diag_cmd <cmd>`）。
     *
     * 只把指令交给 [ShellRuntime.dispatchJsDiag]（注入层 `__zcodeShellDiag`，只支持
     * `pagestate` 与 `scrollbar` 两个指令）：排队与重放统一在那里——注入层要等页面 boot
     * 完才就绪，这份「就绪后再发、最多 40 次 × 600ms」的重试只有一处。
     */
    private fun runDiagCommand(cmd: String) {
        if (cmd.isEmpty()) return
        Diagnostics.log("info", "诊断指令: $cmd")
        // 原生侧只剩 WebView 远程调试这一组（DiagReceiver 随原生核心删除后，
        // 这是它唯一的入口）；其余全部交给注入层。
        when (cmd) {
            "wvdebug_on" -> {
                try {
                    prefs.webViewDebugging = true
                    WebView.setWebContentsDebuggingEnabled(true)
                    Diagnostics.log(
                        "warn",
                        "WebView 远程调试已开启（CDP）——adb forward 后可用 tools/cdp.mjs 驱动页面",
                    )
                } catch (e: Exception) {
                    Diagnostics.log("warn", "开启 WebView 远程调试失败: ${e.message}")
                }
                return
            }
            "wvdebug_off" -> {
                try {
                    prefs.webViewDebugging = false
                    Diagnostics.log("warn", "WebView 远程调试开关已关闭（重启应用后生效）")
                } catch (e: Exception) {
                    Diagnostics.log("warn", "关闭 WebView 远程调试失败: ${e.message}")
                }
                return
            }
        }
        ShellRuntime.dispatchJsDiag(cmd)
    }

    // ------------------------------------------------------------- file upload

    /**
     * Mirrors the HarmonyOS build: a modal offering 相册 or 文件, then the matching
     * system picker. Neither path needs a storage permission — the photo picker
     * grants access to just the chosen media, and SAF grants access to just the
     * chosen documents.
     */
    private fun showUploadSourceDialog(params: WebChromeClient.FileChooserParams) {
        val multiple = params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val pickMode = if (multiple) "多选" else "单选"
        val mimeTypes = UploadMime.normalisePlatform(params.acceptTypes?.toList())
        val request = PickVisualMediaRequest(visualMediaTypeFor(mimeTypes))
        Diagnostics.info("上传请求：网页打开选择器（$pickMode）accept=${mimeTypes.joinToString()}")

        UploadSourceDialog(
            context = this,
            onPickImages = {
                Diagnostics.info("上传方式：相册（$pickMode）")
                try {
                    if (multiple) {
                        photoPickerMultiple.launch(request)
                    } else {
                        photoPickerSingle.launch(request)
                    }
                } catch (e: Exception) {
                    Diagnostics.log("warn", "相册选择器打不开：${e.message}")
                    deliverPickedFiles(emptyList())
                }
            },
            onPickFiles = {
                Diagnostics.info("上传方式：文件（$pickMode）accept=${mimeTypes.joinToString()}")
                try {
                    if (multiple) {
                        documentPickerMultiple.launch(mimeTypes)
                    } else {
                        documentPickerSingle.launch(mimeTypes)
                    }
                } catch (e: Exception) {
                    Diagnostics.log("warn", "文件选择器打不开：${e.message}")
                    deliverPickedFiles(emptyList())
                }
            },
            onCancelled = { deliverPickedFiles(emptyList()) },
        ).show()
    }

    /**
     * The 相册 tile opens the photo picker, which only handles image/video. This
     * mirrors the HarmonyOS build's IMAGE_TYPE, except that an explicitly
     * video-only `accept` gets the video grid rather than a photo-only one.
     */
    private fun visualMediaTypeFor(
        mimeTypes: Array<String>,
    ): ActivityResultContracts.PickVisualMedia.VisualMediaType =
        if (mimeTypes.isNotEmpty() && mimeTypes.all { it.startsWith("video/") }) {
            ActivityResultContracts.PickVisualMedia.VideoOnly
        } else {
            ActivityResultContracts.PickVisualMedia.ImageOnly
        }

    /**
     * Hands the pick back to the WebView. The contract is that the callback is
     * invoked exactly once, with null meaning "cancelled" — never invoking it is
     * what leaves an `<input type="file">` permanently stuck.
     */
    private fun deliverPickedFiles(uris: List<Uri>) {
        val callback = pendingFileCallback ?: return
        pendingFileCallback = null
        Diagnostics.info(
            if (uris.isEmpty()) "文件选择已取消"
            else "已选择 ${uris.size} 个文件，交回网页：${describePickedFiles(uris)}"
        )
        callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    /**
     * 一行、有界的选择结果：每个文件 名称（mime，大小），最多列 5 个。这是
     * 「安卓端 pick 到网页内发送」链条的安卓侧终点——文件是否按预期到达网页，
     * 类型/大小对不对，看这一行就够。
     */
    private fun describePickedFiles(uris: List<Uri>): String {
        val parts = uris.take(5).map { uri ->
            try {
                var name = ""
                var size = -1L
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (cursor.moveToFirst()) {
                        if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: ""
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                    }
                }
                if (name.length > 40) {
                    name = name.take(40) + "…"
                }
                "$name（${contentResolver.getType(uri) ?: "?"}, ${humanSize(size)}）"
            } catch (e: Exception) {
                "（读取失败：${e.message}）"
            }
        }
        val more = if (uris.size > 5) " …共 ${uris.size} 个" else ""
        return parts.joinToString() + more
    }

    private fun humanSize(bytes: Long): String = when {
        bytes < 0 -> "大小未知"
        bytes < 1024 -> "${bytes}B"
        bytes < 1024 * 1024 -> "%.1fKB".format(bytes / 1024.0)
        else -> "%.1fMB".format(bytes / 1024.0 / 1024.0)
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    /**
     * One line, bounded. A page console message can carry a whole stack trace or
     * a multi-line object dump, and both the ring buffer and the shared log file
     * are meant to stay readable.
     */
    private fun condense(message: String): String {
        val single = message.replace('\n', ' ').replace('\r', ' ').trim()
        return if (single.length > MAX_CONSOLE_CHARS) {
            single.take(MAX_CONSOLE_CHARS) + "…(共 ${single.length} 字符)"
        } else {
            single
        }
    }

    companion object {
        const val ACTION_RELOAD = "com.zcode.remote.action.RELOAD"

        /** 离开远程页（登录/外域导航）时焚掉注入层的 pin 标记（审查注入层 P2-3）。 */
        private const val PIN_CLEAR_JS = "try{sessionStorage.removeItem('zcodeShellPinChat')}catch(e){}"

        /** Launcher long-press shortcut: rescan the desktop's QR code. */
        const val ACTION_SCAN = "com.zcode.remote.action.SCAN"

        /** Launcher long-press shortcut: open the settings screen. */
        const val ACTION_OPEN_SETTINGS = "com.zcode.remote.action.OPEN_SETTINGS"

        /** adb 驱动的诊断测试点（--es diag_cmd）。 */
        const val ACTION_DIAG = "com.zcode.remote.action.DIAG"
        const val EXTRA_DIAG_CMD = "diag_cmd"

        private const val BRIDGE_NAME = "ZCodeShell"
        private const val ALLOWED_ROOT = "z.ai"

        /**
         * D4：`chat.z.ai` 登录页在 ≤512 CSS px 时卡片转纯白（鸿蒙口径）。原生只能拿
         * `screenWidthDp` 近似——两者在 1x 设备上等价，高 dpr 设备上会略有偏差。
         */
        private const val AUTH_NARROW_MAX_DP = 512

        /** Console capture budget for one page load (see onConsoleMessage). */
        private const val MAX_CONSOLE_LINES = 200
        private const val MAX_CONSOLE_CHARS = 400

        /** Mirrors the HarmonyOS build's PhotoViewPicker maxSelectNumber. */
        private const val MAX_UPLOAD_ITEMS = 5
    }
}
