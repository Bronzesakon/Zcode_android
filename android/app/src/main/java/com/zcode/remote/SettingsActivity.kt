package com.zcode.remote

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowInsetsControllerCompat
import com.zcode.remote.core.Diagnostics
import com.zcode.remote.core.RemoteUrl
import com.zcode.remote.core.ShellLog
import com.zcode.remote.core.enableThemeEdgeToEdge
import com.zcode.remote.core.padForStatusBarAndIme
import com.zcode.remote.databinding.ActivitySettingsBinding

/**
 * Settings, and — more importantly — the only window into what the injected
 * script is doing on a real device.
 *
 * The shell cannot be built or debugged on a development machine, so every runtime
 * question has to be answered from the phone itself: hence the diagnostics viewer
 * and the log export, because the file survives the process and can be shared
 * without a computer.
 *
 * 后端原生核心已删除，所以这里**没有**通知权限、清空通知、原生核心开关、电池白名单与
 * 存活读数；剩下的只有：当前链接、重载网页、诊断日志查看/分享/清空、版本号。
 *
 * The screen is laid out in the MiuiX design language (see
 * res/values/miuix_styles.xml for the metric and colour sourcing): a small top
 * app bar with a back arrow, sections introduced by a small bold title, and one
 * 16dp-rounded card per section holding title + summary rows with a chevron on
 * the right.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        enableThemeEdgeToEdge()
        super.onCreate(savedInstanceState)
        ShellRuntime.init(this)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.padForStatusBarAndIme()
        // A native screen: the strip behind the status bar is the page's own
        // surface colour of this screen, and the icons follow the system theme.
        // (The main screen overrides both from what the page reports.)
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, binding.root).isAppearanceLightStatusBars = !dark
        binding.root.setBackgroundColor(
            ContextCompat.getColor(this, R.color.miuix_surface)
        )

        binding.btnBack.setOnClickListener { finish() }

        binding.currentUrl.text = ShellRuntime.prefs().remoteUrl
            ?.let { RemoteUrl.toDisplayString(it) }
            ?: getString(R.string.settings_current_url_none)

        binding.rowChangeUrl.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java).setAction(ACTION_CHANGE_URL))
            finish()
        }

        binding.rowReloadWeb.setOnClickListener {
            startActivity(Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_RELOAD))
            finish()
        }

        binding.rowDiagnostics.setOnClickListener { showDiagnostics() }
        binding.rowShareLog.setOnClickListener { shareLog() }
        binding.rowClearDiagnostics.setOnClickListener {
            Diagnostics.clear()
            toast(getString(R.string.settings_diagnostics_cleared))
        }

        binding.versionText.text = versionText()
    }

    private fun versionText(): String {
        val name = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (e: Exception) {
            "?"
        }
        val debug = if (BuildConfig.DEBUG) " (debug)" else ""
        return "v$name$debug · ${Build.MANUFACTURER} ${Build.MODEL} · API ${Build.VERSION.SDK_INT}"
    }

    // ---------------------------------------------------------------- actions

    /**
     * The diagnostics viewer: live buffer plus the copy/share actions that make a
     * log pullable without a computer.
     */
    private fun showDiagnostics() {
        val container = ScrollView(this)
        val text = TextView(this).apply {
            textSize = 11f
            setTextIsSelectable(true)
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            text = buildDiagnosticsText()
        }
        container.addView(text)
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_diagnostics_title)
            .setView(container)
            .setPositiveButton(R.string.settings_diag_copy) { _, _ ->
                copyToClipboard(ShellLog.exportText(this))
            }
            .setNeutralButton(R.string.settings_diag_share) { _, _ -> shareLog() }
            .setNegativeButton(R.string.settings_diag_close, null)
            .show()
    }

    private fun buildDiagnosticsText(): String {
        val builder = StringBuilder()
        builder.append("注入脚本：")
            .append(if (ShellRuntime.isInjectedReady()) "已就绪" else "未就绪")
            .append("\n")
        ShellLog.currentFile()?.let { file ->
            builder.append("日志文件：").append(file.absolutePath)
                .append(" (").append(file.length() / 1024).append(" KB)\n")
        }
        builder.append("\n【本次会话日志】\n")
        builder.append(Diagnostics.asText())
        return builder.toString()
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("zcode-log", text))
        toast(getString(R.string.copied))
    }

    private fun shareLog() {
        val file = ShellLog.exportToFile(this)
        if (file == null) {
            toast(getString(R.string.error_export_log))
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "ZCode 远程 诊断日志")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.settings_share_log)))
        } catch (e: Exception) {
            Diagnostics.log("warn", "分享日志失败: ${e.message}")
            copyToClipboard(ShellLog.exportText(this))
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val ACTION_CHANGE_URL = "com.zcode.remote.action.CHANGE_URL"
    }
}
