package com.zcode.remote

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.activity.result.ActivityResultLauncher
import com.zcode.remote.core.BlobSavePolicy
import com.zcode.remote.core.Diagnostics
import com.zcode.remote.core.DownloadPlan
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Base64
import java.util.UUID

/**
 * 页面内 Blob 的保存桥。
 *
 * 4.0.0 的「另存为」最终会点一个 `blob:` 链接；这种地址只在当前 WebView 文档里有效，
 * DownloadManager 无法重放。这里由页面 JS 分块 fetch，经 [WebAppBridge] 写入缓存文件，
 * 再让用户用系统文档选择器落盘。单文件上限与官方页面一致：50 MiB。
 */
class BlobSaveManager(
    private val context: Context,
    private val webViewProvider: () -> WebView,
    private val launcher: ActivityResultLauncher<String>,
) {
    private data class Active(
        val token: String,
        val file: File,
        val output: FileOutputStream,
        val suggestedName: String,
        var bytes: Long = 0L,
    )

    private data class Pending(
        val file: File,
        val suggestedName: String,
    )

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var active: Active? = null
    private var pending: Pending? = null

    /** 在 WebView JavaBridge 线程调用；返回空串表示未接受，页面可继续走原下载行为。 */
    fun begin(url: String, suggestedName: String?, mimeType: String?): String {
        if (!BlobSavePolicy.isAllowedUrl(url)) {
            toast(R.string.save_file_invalid)
            return ""
        }
        val name = DownloadPlan.suggestedFileName(suggestedName, mimeType)
        synchronized(lock) {
            if (active != null || pending != null) {
                toast(R.string.save_file_busy)
                return ""
            }
            val file = try {
                File.createTempFile("zcode-blob-save-", ".tmp", context.cacheDir)
            } catch (e: IOException) {
                Diagnostics.log("warn", "Blob 保存：无法创建缓存文件：${e.javaClass.simpleName}")
                toast(R.string.save_file_failed)
                return ""
            }
            val output = try {
                file.outputStream()
            } catch (e: IOException) {
                file.delete()
                Diagnostics.log("warn", "Blob 保存：无法打开缓存文件：${e.javaClass.simpleName}")
                toast(R.string.save_file_failed)
                return ""
            }
            val token = UUID.randomUUID().toString()
            active = Active(token, file, output, name)
            val view = try {
                webViewProvider()
            } catch (e: Exception) {
                clearActiveLocked(token)
                toast(R.string.save_file_failed)
                return ""
            }
            view.post { streamFromWebView(token, url) }
            Diagnostics.info("Blob 保存：开始接收 $name（上限 50 MiB）")
            return token
        }
    }

    /** WebView JavaBridge 线程；每个分块独立解码，避免把 50 MiB 拼成一个大字符串。 */
    fun append(token: String, base64Chunk: String): Boolean = synchronized(lock) {
        val current = active?.takeIf { it.token == token }
        if (current == null) {
            false
        } else if (base64Chunk.length > MAX_BASE64_CHARS) {
            failActiveLocked(current)
            false
        } else {
            val chunk = try {
                Base64.getDecoder().decode(base64Chunk)
            } catch (e: IllegalArgumentException) {
                failActiveLocked(current)
                return@synchronized false
            }
            if (current.bytes + chunk.size > BlobSavePolicy.MAX_BYTES) {
                Diagnostics.log("warn", "Blob 保存：文件超过 50 MiB，已放弃")
                toast(R.string.save_file_too_large)
                failActiveLocked(current)
                false
            } else {
                try {
                    current.output.write(chunk)
                    current.bytes += chunk.size
                    true
                } catch (e: IOException) {
                    failActiveLocked(current)
                    false
                }
            }
        }
    }

    /** WebView JavaBridge 线程。 */
    fun finish(token: String): Boolean = synchronized(lock) {
        val current = active?.takeIf { it.token == token }
        if (current == null) {
            false
        } else {
            try {
                current.output.flush()
                current.output.close()
            } catch (e: IOException) {
                failActiveLocked(current)
                return@synchronized false
            }
            active = null
            pending = Pending(current.file, current.suggestedName)
            mainHandler.post {
                try {
                    launcher.launch(current.suggestedName)
                } catch (e: Exception) {
                    Diagnostics.log("warn", "Blob 保存：无法打开系统选择器：${e.javaClass.simpleName}")
                    synchronized(lock) { clearPendingLocked() }
                    toast(R.string.save_file_failed)
                }
            }
            true
        }
    }

    /** WebView JavaBridge 线程；fetch/读取失败时由页面脚本调用。 */
    fun cancel(token: String) {
        val current = synchronized(lock) {
            val value = active?.takeIf { it.token == token } ?: return
            failActiveLocked(value)
            value
        }
        Diagnostics.log("warn", "Blob 保存：页面读取失败：${current.suggestedName}")
        toast(R.string.save_file_failed)
    }

    /** 系统 CreateDocument 回调，只在主线程调用。 */
    fun onDocumentSelected(uri: Uri?) {
        val selected = synchronized(lock) {
            val value = pending ?: return
            pending = null
            value
        }
        if (uri == null) {
            selected.file.delete()
            Diagnostics.info("Blob 保存：用户取消：${selected.suggestedName}")
            return
        }
        Thread({
            var ok = false
            try {
                selected.file.inputStream().use { input ->
                    context.contentResolver.openOutputStream(uri)?.use { output ->
                        input.copyTo(output, DEFAULT_BUFFER_SIZE)
                        output.flush()
                        ok = true
                    } ?: throw IOException("openOutputStream returned null")
                }
            } catch (e: Exception) {
                Diagnostics.log(
                    "warn",
                    "Blob 保存：写入失败：${selected.suggestedName} · ${e.javaClass.simpleName}",
                )
            } finally {
                selected.file.delete()
            }
            mainHandler.post {
                toast(if (ok) R.string.save_file_saved else R.string.save_file_failed)
            }
        }, "zcode-blob-save").start()
    }

    fun saveState(out: Bundle) {
        synchronized(lock) {
            val value = pending ?: return
            out.putString(STATE_PATH, value.file.absolutePath)
            out.putString(STATE_NAME, value.suggestedName)
        }
    }

    fun restoreState(saved: Bundle) {
        synchronized(lock) {
            if (pending != null || active != null) return
            val path = saved.getString(STATE_PATH) ?: return
            val name = saved.getString(STATE_NAME) ?: return
            val file = File(path)
            if (!file.isFile || file.parentFile != context.cacheDir) return
            pending = Pending(file, name)
        }
    }

    /** Activity 销毁时中断传输；等待系统选择器的 pending 文件交给 savedInstanceState 恢复。 */
    fun onDestroy(finishing: Boolean) {
        synchronized(lock) {
            active?.let { failActiveLocked(it) }
            if (finishing) clearPendingLocked()
        }
    }

    private fun streamFromWebView(token: String, url: String) {
        val script = """
            (function(){
              const token=${JSONObject.quote(token)};
              const url=${JSONObject.quote(url)};
              (async()=>{
                try{
                  const response=await fetch(url);
                  if(!response.ok) throw new Error('blob_fetch_failed');
                  if(response.body && typeof response.body.getReader==='function'){
                    const reader=response.body.getReader();
                    const send=bytes=>{
                      for(let offset=0;offset<bytes.length;offset+=0x40000){
                        const chunk=bytes.subarray(offset,offset+0x40000);
                        let binary='';
                        for(let i=0;i<chunk.length;i+=0x8000){
                          binary+=String.fromCharCode.apply(null,chunk.subarray(i,i+0x8000));
                        }
                        if(!ZCodeShell.appendBlobChunk(token,btoa(binary))) throw new Error('blob_append_failed');
                      }
                    };
                    while(true){
                      const part=await reader.read();
                      if(part.done) break;
                      send(part.value);
                    }
                  }else{
                    const bytes=new Uint8Array(await response.arrayBuffer());
                    for(let i=0;i<bytes.length;i+=0x40000){
                      const chunk=bytes.subarray(i,i+0x40000);
                      let binary='';
                      for(let j=0;j<chunk.length;j+=0x8000){
                        binary+=String.fromCharCode.apply(null,chunk.subarray(j,j+0x8000));
                      }
                      if(!ZCodeShell.appendBlobChunk(token,btoa(binary))) throw new Error('blob_append_failed');
                    }
                  }
                  ZCodeShell.finishBlobSave(token);
                }catch(e){
                  ZCodeShell.cancelBlobSave(token);
                }
              })();
            })();
        """.trimIndent()
        try {
            webViewProvider().evaluateJavascript(script, null)
        } catch (e: Exception) {
            cancel(token)
        }
    }

    private fun failActiveLocked(current: Active) {
        if (active?.token == current.token) active = null
        try {
            current.output.close()
        } catch (e: IOException) {
            // 关闭失败也要继续删临时文件。
        }
        current.file.delete()
    }

    private fun clearActiveLocked(token: String) {
        active?.takeIf { it.token == token }?.let { failActiveLocked(it) }
    }

    private fun clearPendingLocked() {
        val value = pending ?: return
        pending = null
        value.file.delete()
    }

    private fun toast(resId: Int) {
        mainHandler.post {
            if (context is android.app.Activity && context.isFinishing) return@post
            android.widget.Toast.makeText(context, resId, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val MAX_BASE64_CHARS = 700 * 1024
        private const val STATE_PATH = "blobSavePath"
        private const val STATE_NAME = "blobSaveName"
    }
}
