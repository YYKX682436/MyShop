package aikayun.muchen.shop

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/** One bounded, acknowledged file stream, available only to the exact authorized top document. */
@android.annotation.SuppressLint("RequiresFeature") // Cached checks below gate registration, binary messages and all replies.
class WebFileBridge(private val web: android.webkit.WebView, private val origin: String,
    private val actions: WebFileActions, private val same: (FilePage) -> Boolean, private val allowed: (FilePage) -> Boolean) {
    private val handler = Handler(Looper.getMainLooper())
    private var page: FilePage? = null
    private var document = ""
    private var operation: Transfer? = null
    private var delayed: (() -> Unit)? = null
    private var timeout: Runnable? = null
    private var closed = false
    private val supported = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    private val binary = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)
    private class Transfer(val id: String, val page: FilePage, val name: String, val mime: String, val length: Long,
        val action: String, val reply: JavaScriptReplyProxy) {
        var file: File? = null
        var stream: FileOutputStream? = null
        var written = 0L
        var sequence = 0
        var waiting = true
        @Volatile var cancelled = false
        var cancelDelivery: (() -> Unit)? = null
    }
    init {
        if (supported) WebViewCompat.addWebMessageListener(web, "AikayunFilePort", setOf(origin.trimEnd('/'))) { view, message, source, main, reply ->
            val current = page
            if (closed || view !== web || !main || source.toString() != origin.trimEnd('/') || current == null || !same(current)) return@addWebMessageListener
            // A single unacknowledged message may wait for normal foreground reauthorization.
            if (!allowed(current)) {
                if (operation != null && delayed == null) delayed = { receive(message, reply, current) }
                else reply.postMessage(JSONObject().put("status", "error").put("error", "请等待授权完成后重试").toString())
            } else receive(message, reply, current)
        }
    }
    fun documentStarted(current: FilePage) {
        cancel("页面已变化"); page = current; document = UUID.randomUUID().toString()
    }
    fun install() {
        val current = page ?: return
        if (!supported || !allowed(current) || !same(current)) return
        val script = web.context.assets.open("native-files.js").bufferedReader().use { it.readText() }
        web.evaluateJavascript("($script)(${JSONObject.quote(document)},${WebFileActions.MAX_FILE},$binary)", null)
    }
    fun local(url: String, action: String) {
        val current = page ?: return
        if (!supported || !allowed(current)) { actions.feedback("文件交接不可用，可在浏览器中打开"); return }
        if (operation != null) { actions.feedback("请等待当前文件处理完成"); return }
        actions.feedback("正在处理…")
        web.evaluateJavascript("window.aikayunFiles?.fromUrl(${JSONObject.quote(url)},${JSONObject.quote(action)})", null)
    }
    private fun receive(message: WebMessageCompat, reply: JavaScriptReplyProxy, current: FilePage) {
        try {
            if (message.type == WebMessageCompat.TYPE_ARRAY_BUFFER) {
                require(binary)
                val bytes = message.arrayBuffer
                require(bytes.size in 41..(WebFileActions.CHUNK + 40)) { "文件块过大" }
                val id = bytes.copyOfRange(0, 36).toString(Charsets.US_ASCII)
                val sequence = java.nio.ByteBuffer.wrap(bytes, 36, 4).int
                val op = operation ?: error("文件任务已结束")
                require(op.id == id && same(op.page)) { "文件任务不匹配" }
                chunk(op, sequence, bytes.copyOfRange(40, bytes.size)); return
            }
            val text = message.data ?: return
            require(text.length <= WebFileActions.CHUNK * 2) { "消息过大" }
            val data = JSONObject(text)
            require(data.getString("document") == document) { "文档已过期" }
            val id = data.getString("id")
            require(id.matches(Regex("[a-f0-9-]{36}"))) { "任务标识无效" }
            if (data.getString("type") == "begin") {
                require(operation == null) { "请等待当前文件处理完成" }
                val length = data.getLong("length")
                require(length in 0..WebFileActions.MAX_FILE) { "文件超过 32 MiB 上限" }
                val mime = data.getString("mime").substringBefore(';').lowercase()
                require(mime.matches(Regex("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+")) && mime !in setOf("text/html", "application/xhtml+xml")) { "文件类型无效" }
                val action = data.getString("action"); require(action == "save" || action == "share")
                val name = data.getString("name"); require(name.length <= 512)
                val op = Transfer(id, current, WebFileActions.safeName(name, mime), mime, length, action, reply)
                operation = op; armTimeout(op)
                actions.worker.execute {
                    val result = runCatching {
                        check(!op.cancelled)
                        op.file = actions.temporary(); op.stream = FileOutputStream(op.file!!)
                        check(!op.cancelled)
                    }
                    handler.post { if (operation === op) result.fold({ op.waiting = false; ack(op, "ready") }, { fail(op, "无法创建临时文件") }) }
                }
                return
            }
            val op = operation ?: error("文件任务已结束")
            require(op.id == id && same(op.page)) { "文件任务不匹配" }
            when (data.getString("type")) {
                "chunk" -> {
                    val encoded = data.getString("data"); require(encoded.length <= (WebFileActions.CHUNK + 2) / 3 * 4)
                    chunk(op, data.getInt("sequence"), android.util.Base64.decode(encoded, android.util.Base64.NO_WRAP))
                }
                "end" -> {
                    require(!op.waiting && op.written == op.length && data.getInt("sequence") == op.sequence) { "文件长度不符" }
                    op.waiting = true; clearTimeout()
                    actions.worker.execute {
                        val result = runCatching { op.stream?.fd?.sync(); op.stream?.close(); op.stream = null; check(!op.cancelled) }
                        handler.post {
                            if (operation !== op) return@post
                            result.fold({
                                op.cancelDelivery = actions.complete(op.page, WebFileActions.Prepared(op.file!!, op.name, op.mime, op.action)) { outcome ->
                                    if (operation === op) {
                                        outcome.fold({ ack(op, "done") }, { ack(op, "error", it.message ?: "文件处理失败") })
                                        operation = null
                                    }
                                }
                            }, { fail(op, "文件未完整写入") })
                        }
                    }
                }
                "cancel" -> fail(op, "操作已取消", "cancelled")
                else -> error("不支持的文件操作")
            }
        } catch (error: Exception) {
            // Invalid messages cannot settle an unrelated operation.
            reply.postMessage(JSONObject().put("status", "error").put("error", error.message ?: "文件交接失败").toString())
        }
    }
    private fun chunk(op: Transfer, sequence: Int, bytes: ByteArray) {
        require(!op.waiting && sequence == op.sequence && bytes.isNotEmpty() && bytes.size <= WebFileActions.CHUNK && op.written + bytes.size <= op.length) { "文件块顺序或长度无效" }
        op.waiting = true
        actions.worker.execute {
            val result = runCatching { check(!op.cancelled); op.stream!!.write(bytes) }
            handler.post {
                if (operation !== op) return@post
                result.fold({ op.written += bytes.size; op.sequence++; op.waiting = false; armTimeout(op); ack(op, "chunk") }, { fail(op, "文件写入失败") })
            }
        }
    }
    private fun ack(op: Transfer, status: String, error: String? = null) {
        val send = {
            if (same(op.page) && allowed(op.page)) op.reply.postMessage(JSONObject().put("id", op.id).put("status", status).put("sequence", op.sequence).put("error", error).toString())
        }
        if (allowed(op.page)) send() else delayed = send
    }
    private fun clearTimeout() { timeout?.let(handler::removeCallbacks); timeout = null }
    private fun armTimeout(op: Transfer) { clearTimeout(); timeout = Runnable { if (operation === op) fail(op, "文件交接超时") }.also { handler.postDelayed(it, 90_000) } }
    private fun fail(op: Transfer, error: String, status: String = "error") {
        if (operation !== op) return
        operation = null; clearTimeout(); op.cancelled = true; op.cancelDelivery?.invoke(); ack(op, status, error)
        actions.worker.execute { runCatching { op.stream?.close() }; op.file?.delete() }
    }
    fun resume() { val current = page ?: return; if (allowed(current) && same(current)) { val task = delayed; delayed = null; task?.invoke() } }
    fun cancel(reason: String) { delayed = null; operation?.let { fail(it, reason, "cancelled") }; clearTimeout() }
    fun close() { closed = true; cancel("页面已关闭"); if (supported) WebViewCompat.removeWebMessageListener(web, "AikayunFilePort"); page = null }
}
