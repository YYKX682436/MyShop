package aikayun.muchen.shop

import android.app.Dialog
import android.app.DownloadManager
import android.content.*
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors

/** Storage and sharing contain no webpage authentication or JavaScript protocol. */
class WebFileActions(private val activity: ComponentActivity, private val same: (FilePage) -> Boolean,
    private val allowed: (FilePage) -> Boolean) {
    companion object {
        const val MAX_FILE = 32L * 1024 * 1024
        const val CHUNK = 48 * 1024
        private const val CACHE_LIMIT = 128L * 1024 * 1024
        fun safeName(raw: String, mime: String): String {
            val name = raw.replace(Regex("[\\p{Cntrl}/\\\\:*?\"<>|]"), "_").trim().trim('.').take(160).ifBlank { "附件" }
            val ext = when (mime.substringBefore(';')) {
                "image/jpeg" -> "jpg"; "image/svg+xml" -> "svg"
                else -> MimeTypeMap.getSingleton().getExtensionFromMimeType(mime.substringBefore(';'))
            }
            return if (ext != null && !name.endsWith(".$ext", true) && (mime.startsWith("image/") || '.' !in name)) "$name.$ext" else name
        }
    }
    private var imageDialog: Dialog? = null
    private val handler = Handler(Looper.getMainLooper())
    internal val worker = Executors.newSingleThreadExecutor()
    private val transfers by lazy { File(activity.cacheDir, "file-transfers").apply { mkdirs() } }
    private val shared by lazy { File(activity.cacheDir, "shared").apply { mkdirs() } }
    private class Job(val page: FilePage, val done: (Result<String>) -> Unit, @Volatile var cancelled: Boolean = false,
        var ready: (() -> Unit)? = null, var temporary: File? = null)
    private val jobs = mutableSetOf<Job>()
    private val downloads = mutableSetOf<Long>()
    private val manager = activity.getSystemService(DownloadManager::class.java)
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
            if (id !in downloads) return
            manager.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
                if (cursor.moveToFirst()) when (cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))) {
                    DownloadManager.STATUS_SUCCESSFUL -> { downloads.remove(id); feedback("已保存到 下载/aikayun") }
                    DownloadManager.STATUS_FAILED -> { downloads.remove(id); feedback("下载失败，请重试") }
                }
            }
        }
    }
    init {
        androidx.core.content.ContextCompat.registerReceiver(activity, receiver, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        worker.execute { prune() }
    }
    fun feedback(message: String) { Toast.makeText(activity, message, Toast.LENGTH_SHORT).show() }
    internal fun temporary(): File {
        check(transfers.usableSpace >= MAX_FILE * 2) { "存储空间不足" }
        check((transfers.listFiles()?.sumOf { it.length() } ?: 0) < MAX_FILE) { "请等待当前文件处理完成" }
        return File.createTempFile("incoming-", ".part", transfers)
    }
    private fun prune() {
        val now = System.currentTimeMillis()
        transfers.listFiles()?.filter { now - it.lastModified() > 60 * 60 * 1000 }?.forEach { it.delete() }
        var size = shared.listFiles()?.sumOf { it.length() } ?: 0
        shared.listFiles()?.sortedBy { it.lastModified() }?.forEach {
            // Never remove a fresh share: recipients may open it after the sheet closes.
            if (now - it.lastModified() > 24 * 60 * 60 * 1000 || size > CACHE_LIMIT && now - it.lastModified() > 60 * 60 * 1000) {
                val length = it.length(); if (it.delete()) size -= length
            }
        }
    }

    fun imageMenu(page: FilePage, url: String, local: (String, String) -> Unit) {
        if (!allowed(page)) return
        imageDialog?.dismiss()
        val dialog = Dialog(activity)
        imageDialog = dialog
        val dark = activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
        val textColor = android.graphics.Color.parseColor(if (dark) "#F1F3F7" else "#182033")
        val surface = android.graphics.Color.parseColor(if (dark) "#222834" else "#FFFFFF")
        fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
        fun panel() = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply { setColor(surface); cornerRadius = dp(24).toFloat() }
            clipToOutline = true
        }
        fun row(label: String, icon: Int?, click: () -> Unit) = android.widget.TextView(activity).apply {
            text = label; textSize = 16f; setTextColor(textColor)
            gravity = android.view.Gravity.CENTER_VERTICAL or if (icon == null) android.view.Gravity.CENTER_HORIZONTAL else android.view.Gravity.START
            setPadding(dp(22), 0, dp(22), 0)
            if (icon != null) {
                val drawable = activity.getDrawable(icon)!!.mutate().apply {
                    setTint(android.graphics.Color.rgb(48,103,232)); setBounds(0,0,dp(23),dp(23))
                }
                setCompoundDrawablesRelative(drawable,null,null,null); compoundDrawablePadding = dp(16)
            }
            val value = android.util.TypedValue()
            activity.theme.resolveAttribute(android.R.attr.selectableItemBackground,value,true)
            foreground = activity.getDrawable(value.resourceId)
            isClickable = true; setOnClickListener { dialog.dismiss(); click() }
            layoutParams = android.widget.LinearLayout.LayoutParams(-1,dp(58))
        }
        val content = android.widget.LinearLayout(activity).apply { orientation = android.widget.LinearLayout.VERTICAL }
        val actions = panel()
        fun select(action: String) {
            if (!allowed(page)) return
            when (Uri.parse(url).scheme) {
                "https" -> fetch(page, url, null, null, true, action)
                "blob", "data" -> local(url, action)
                else -> feedback("无法读取此图片，可在浏览器中打开")
            }
        }
        actions.addView(row("保存图片",android.R.drawable.ic_menu_save) { select("save") })
        actions.addView(android.view.View(activity).apply { setBackgroundColor(if(dark) 0xFF343B48.toInt() else 0xFFEEF0F4.toInt()) },android.widget.LinearLayout.LayoutParams(-1,dp(1)).apply { marginStart=dp(22);marginEnd=dp(22) })
        actions.addView(row("分享图片",R.drawable.ic_action_share) { select("share") })
        content.addView(actions)
        content.addView(panel().apply { addView(row("取消",null) {}) },android.widget.LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(8) })
        dialog.setContentView(content)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.25f)
            setGravity(android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL)
        }
        dialog.setOnDismissListener { if(imageDialog === dialog) imageDialog=null }
        dialog.show()
        dialog.window?.apply {
            setLayout(minOf(activity.resources.displayMetrics.widthPixels-dp(24),dp(420)),-2)
            attributes = attributes.apply { y=dp(12) }
        }
    }

    fun download(page: FilePage, url: String, userAgent: String?, disposition: String?, mime: String?, local: (String, String) -> Unit) {
        if (!allowed(page)) return
        if (url.startsWith("blob:") || url.startsWith("data:")) { local(url, "save"); return }
        if (!validHttps(url)) { feedback("不支持此下载地址"); return }
        val cookie = if (OriginPolicy.normalize(url) == page.origin) CookieManager.getInstance().getCookie(url) else null
        if (!cookie.isNullOrBlank()) { fetch(page, url, disposition, mime, false, "save"); return }
        runCatching {
            val name = safeName(URLUtil.guessFileName(url, disposition, mime), mime ?: "application/octet-stream")
            val request = DownloadManager.Request(Uri.parse(url)).setTitle(name)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "aikayun/${UUID.randomUUID().toString().take(8)}-$name")
            if (!userAgent.isNullOrBlank()) request.addRequestHeader("User-Agent", userAgent)
            if (!mime.isNullOrBlank()) request.setMimeType(mime)
            downloads.add(manager.enqueue(request)); feedback("已开始下载")
        }.onFailure { feedback("无法开始下载，请重试") }
    }
    private fun validHttps(url: String): Boolean = runCatching { val uri = java.net.URI(url); uri.scheme == "https" && uri.host != null && uri.rawUserInfo == null }.getOrDefault(false)

    private fun fetch(page: FilePage, url: String, disposition: String?, declaredMime: String?, image: Boolean, action: String) {
        val cookie = if (OriginPolicy.normalize(url) == page.origin) CookieManager.getInstance().getCookie(url) else null
        val ua = page.web.settings.userAgentString
        val job = Job(page, { result -> result.onFailure { feedback(it.message ?: "文件处理失败") } })
        jobs.add(job); feedback("正在处理…")
        worker.execute {
            var file: File? = null
            val result = runCatching {
                var target = url; var connection: HttpURLConnection? = null
                try {
                    for (redirect in 0..5) {
                        check(!job.cancelled && validHttps(target)) { "下载已取消" }
                        val current = URL(target).openConnection() as HttpURLConnection
                        connection = current
                        current.instanceFollowRedirects = false; current.connectTimeout = 15_000; current.readTimeout = 20_000
                        current.setRequestProperty("User-Agent", ua)
                        if (!cookie.isNullOrBlank() && OriginPolicy.normalize(target) == page.origin) current.setRequestProperty("Cookie", cookie)
                        val code = current.responseCode
                        if (code in listOf(301, 302, 303, 307, 308)) {
                            check(redirect < 5) { "下载重定向过多" }
                            target = URL(URL(target), current.getHeaderField("Location") ?: error("下载重定向无效")).toString()
                            current.disconnect(); continue
                        }
                        check(code in 200..299) { "下载失败（HTTP $code）" }
                        val type = (current.contentType ?: declaredMime ?: "application/octet-stream").substringBefore(';').lowercase()
                        check(type !in listOf("text/html", "application/xhtml+xml", "application/json")) { "服务器未返回文件" }
                        if (image) check(type.startsWith("image/")) { "服务器未返回图片" }
                        // Session-bound downloads are streamed, not constrained by the Blob bridge's memory cap.
                        file = temporary()
                        current.inputStream.use { input -> file!!.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024); var total = 0L
                            while (true) {
                                check(!job.cancelled) { "下载已取消" }; val count = input.read(buffer); if (count < 0) break
                                if (image) check(total + count <= MAX_FILE) { "图片超过 32 MiB，可使用浏览器保存" }
                                output.write(buffer, 0, count); total += count
                            }
                            if (current.contentLengthLong >= 0) check(total == current.contentLengthLong) { "文件不完整" }
                            check(total > 0) { "文件为空" }
                        } }
                        val name = URLUtil.guessFileName(target, current.getHeaderField("Content-Disposition") ?: disposition, type)
                        return@runCatching Prepared(file!!, safeName(name, type), checkedMime(file!!, type), action)
                    }
                    error("下载失败")
                } finally { connection?.disconnect() }
            }
            handler.post {
                result.fold({ deliver(job, it) }, { file?.delete(); finish(job, Result.failure(it)) })
            }
        }
    }
    internal data class Prepared(val file: File, val name: String, val mime: String, val action: String)
    internal fun complete(page: FilePage, prepared: Prepared, done: (Result<String>) -> Unit): () -> Unit {
        val job = Job(page, done); jobs.add(job); deliver(job, prepared)
        return { cancel(job) }
    }
    private fun deliver(job: Job, prepared: Prepared) {
        job.temporary = prepared.file
        if (job.cancelled || !same(job.page)) { prepared.file.delete(); finish(job, Result.failure(IllegalStateException("页面已变化"))); return }
        job.ready = {
            worker.execute {
                val result = runCatching {
                    check(!job.cancelled) { "操作已取消" }
                    val mime = checkedMime(prepared.file, prepared.mime)
                    val name = safeName(prepared.name, mime)
                    if (prepared.action == "share") {
                        prune()
                        check((shared.listFiles()?.sumOf { it.length() } ?: 0) + prepared.file.length() <= CACHE_LIMIT) { "分享缓存已满，请稍后重试" }
                        val destination = File(shared, "${UUID.randomUUID().toString().take(8)}-$name")
                        prepared.file.copyTo(destination)
                        check(!job.cancelled) { destination.delete(); "操作已取消" }
                        destination
                    } else {
                        save(prepared.file, name, mime) { !job.cancelled }; null
                    }
                }
                prepared.file.delete()
                handler.post {
                    result.fold({ share ->
                        val finishUi = {
                            val outcome = runCatching {
                                if (share != null) {
                                    val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.files", share)
                                    val intent = Intent(Intent.ACTION_SEND).setType(prepared.mime).putExtra(Intent.EXTRA_STREAM, uri)
                                        .apply { clipData = ClipData.newUri(activity.contentResolver, nameFor(prepared), uri) }.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    activity.startActivity(Intent.createChooser(intent, "分享图片").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                                    "已打开分享面板"
                                } else if (raster(prepared.mime)) "已保存到 相册/Pictures/aikayun" else "已保存到 下载/aikayun"
                            }
                            if (!job.cancelled) outcome.onSuccess(::feedback)
                            finish(job, outcome)
                        }
                        if (job.cancelled || !same(job.page)) { share?.delete(); finish(job, Result.failure(IllegalStateException("操作已取消"))) }
                        else { job.ready = finishUi; resume() }
                    }, { finish(job, Result.failure(it)) })
                }
            }
        }
        resume()
    }
    private fun nameFor(prepared: Prepared) = safeName(prepared.name, prepared.mime)
    private fun raster(mime: String) = mime in setOf("image/jpeg", "image/png", "image/webp", "image/gif", "image/avif", "image/heic", "image/heif")
    internal fun checkedMime(file: File, declared: String): String {
        val mime = declared.substringBefore(';').trim().lowercase()
        require(mime.matches(Regex("[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+")) && mime !in setOf("text/html", "application/xhtml+xml")) { "文件类型无效" }
        if (!mime.startsWith("image/")) return mime
        val prefix = file.inputStream().use { input -> val bytes = ByteArray(512); val count = input.read(bytes); bytes.copyOf(count.coerceAtLeast(0)) }
        val ascii = prefix.toString(Charsets.ISO_8859_1)
        val actual = when {
            prefix.size >= 8 && prefix.take(8) == listOf(137,80,78,71,13,10,26,10).map { it.toByte() } -> "image/png"
            prefix.size >= 3 && prefix[0] == 0xff.toByte() && prefix[1] == 0xd8.toByte() && prefix[2] == 0xff.toByte() -> "image/jpeg"
            ascii.startsWith("GIF87a") || ascii.startsWith("GIF89a") -> "image/gif"
            ascii.startsWith("RIFF") && ascii.substring(8.coerceAtMost(ascii.length)).startsWith("WEBP") -> "image/webp"
            ascii.length >= 16 && ascii.substring(4,8) == "ftyp" && ("avif" in ascii || "avis" in ascii) -> "image/avif"
            ascii.length >= 16 && ascii.substring(4,8) == "ftyp" && listOf("heic", "heix", "hevc", "hevx").any { it in ascii } -> "image/heic"
            ascii.length >= 16 && ascii.substring(4,8) == "ftyp" && ("mif1" in ascii || "msf1" in ascii) -> "image/heif"
            mime == "image/svg+xml" && Regex("<(?:[a-zA-Z]+:)?svg(?:\\s|>)").containsMatchIn(prefix.toString(Charsets.UTF_8)) -> mime
            else -> error("文件不是有效图片")
        }
        require(mime == actual || mime in setOf("image/heic", "image/heif") && actual in setOf("image/heic", "image/heif")) { "图片内容与类型不符" }
        return actual
    }
    private fun save(file: File, name: String, mime: String, live: () -> Boolean) {
        val image = raster(mime)
        val collection = if (image) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, (if (image) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS) + "/aikayun")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = activity.contentResolver
        val uri = resolver.insert(collection, values) ?: error("无法创建文件")
        try {
            resolver.openOutputStream(uri)?.use { output -> file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) { check(live()) { "操作已取消" }; val count = input.read(buffer); if (count < 0) break; output.write(buffer, 0, count) }
            } } ?: error("无法写入文件")
            check(live()) { "操作已取消" }
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1) { "无法完成保存" }
        } catch (error: Exception) { resolver.delete(uri, null, null); throw error }
    }
    fun resume() { jobs.toList().forEach { job -> if (same(job.page) && allowed(job.page) && !job.cancelled) { val action = job.ready; job.ready = null; action?.invoke() } } }
    private fun finish(job: Job, result: Result<String>) { if (jobs.remove(job)) job.done(result) }
    private fun cancel(job: Job) {
        job.cancelled = true; job.ready = null
        worker.execute { job.temporary?.delete() }
        finish(job, Result.failure(IllegalStateException("操作已取消")))
    }
    fun cancel() { imageDialog?.dismiss(); jobs.toList().forEach(::cancel) }
    fun close() { cancel(); activity.unregisterReceiver(receiver); worker.shutdown() }
}
