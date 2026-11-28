package aikayun.muchen.shop

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import java.util.Locale
import java.util.concurrent.Executors

/** A document identity survives reauthorization, but never a navigation or a new WebView. */
data class FilePage(val web: WebView, val origin: String, val viewId: Long, val documentId: Long)

internal data class FileAccept(val tokens: List<String>) {
    val mimes = tokens.mapNotNull { token ->
        if (!token.startsWith('.')) token else when (token) {
            ".heic" -> "image/heic"
            ".heif" -> "image/heif"
            ".avif" -> "image/avif"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(token.drop(1))
        }
    }.distinct()
    val images = tokens.isNotEmpty() && mimes.size > 0 && tokens.all { token ->
        token.startsWith("image/") || token.startsWith('.') && listOfMime(token).startsWith("image/")
    }
    fun matches(name: String, mime: String): Boolean = tokens.isEmpty() || tokens.any {
        it == "*/*" || if (it.startsWith('.')) name.lowercase(Locale.ROOT).endsWith(it)
        else it == mime || it.endsWith("/*") && mime.startsWith(it.substringBefore('/') + "/")
    }
    companion object {
        private fun listOfMime(token: String): String = when (token) {
            ".heic" -> "image/heic"; ".heif" -> "image/heif"; ".avif" -> "image/avif"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(token.drop(1)) ?: "application/octet-stream"
        }
        fun parse(types: Array<String>) = FileAccept(types.flatMap { it.split(',') }.map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.matches(Regex("(?:\\.[a-z0-9]+|[a-z0-9!#$&^_.+-]+/(?:[a-z0-9!#$&^_.+-]+|\\*)|\\*/\\*)")) }.distinct())
    }
}

/** Launchers are registered once, in a fixed order, before Activity STARTED. */
class WebFileChooser(
    private val activity: ComponentActivity,
    private val same: (FilePage) -> Boolean,
    private val allowed: (FilePage) -> Boolean,
) {
    private data class Operation(val id: Long, val page: FilePage, val accept: FileAccept, val multiple: Boolean,
        val callback: ValueCallback<Array<Uri>>, var next: (() -> Unit)? = null)
    private var sequence = 0L
    private var pending: Operation? = null
    private var flight: Long? = null
    private var dialog: AlertDialog? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val preferences = activity.getSharedPreferences("file-chooser", 0)
    private val permissions = activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val id = flight; flight = null
        pending?.takeIf { it.id == id }?.let { op -> op.next = { sources(op) } }
        resume()
    }
    private val photo = activity.registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { result -> returned(listOfNotNull(result)) }
    private val photos = activity.registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { result -> returned(result) }
    private val documents = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val uris = if (result.resultCode != android.app.Activity.RESULT_OK) emptyList() else
            data?.clipData?.let { clip -> (0 until clip.itemCount).map { clip.getItemAt(it).uri } } ?: listOfNotNull(data?.data)
        returned(uris)
    }

    fun show(page: FilePage, callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams): Boolean {
        cancel()
        if (!allowed(page) || params.mode !in listOf(WebChromeClient.FileChooserParams.MODE_OPEN, WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE)) {
            callback.onReceiveValue(null); return true
        }
        val op = Operation(++sequence, page, FileAccept.parse(params.acceptTypes), params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE, callback)
        pending = op
        op.next = {
            if (op.accept.images && !preferences.getBoolean("prompted", false) && mediaAccess() == "denied") requestPermissions(op)
            else if (op.accept.images) sources(op) else openDocuments(op)
        }
        resume()
        return true
    }

    fun mediaAccess(): String = when {
        activity.checkSelfPermission(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED -> "full"
        Build.VERSION.SDK_INT >= 34 && activity.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED -> "partial"
        else -> "denied"
    }

    private fun requestPermissions(op: Operation) {
        preferences.edit().putBoolean("prompted", true).apply()
        flight = op.id
        val names = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        permissions.launch(names)
    }

    private fun sources(op: Operation) {
        dialog = AlertDialog.Builder(activity).setItems(arrayOf("选择照片", "从文件选择", "相册权限")) { _, which ->
            when (which) {
                0 -> runOrWait(op) { openPhotos(op) }
                1 -> runOrWait(op) { openDocuments(op) }
                else -> runOrWait(op) {
                    if (mediaAccess() == "full") {
                        activity.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")))
                        op.next = { sources(op) }
                    } else requestPermissions(op)
                }
            }
        }.setNegativeButton("取消") { _, _ -> settle(op, null) }.setOnCancelListener { settle(op, null) }.show()
    }

    private fun openPhotos(op: Operation) {
        flight = op.id
        try {
            val mime = op.accept.mimes.singleOrNull()?.takeIf { it != "image/*" }
            val request = PickVisualMediaRequest(if (mime != null) ActivityResultContracts.PickVisualMedia.SingleMimeType(mime) else ActivityResultContracts.PickVisualMedia.ImageOnly)
            if (op.multiple) photos.launch(request) else photo.launch(request)
        } catch (_: android.content.ActivityNotFoundException) { flight = null; openDocuments(op) }
        catch (_: IllegalArgumentException) { flight = null; openDocuments(op) }
    }

    private fun openDocuments(op: Operation, fallback: Boolean = false) {
        flight = op.id
        val intent = Intent(if (fallback) Intent.ACTION_GET_CONTENT else Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            val unknownExtension = op.accept.tokens.any { it.startsWith('.') && MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.drop(1)) == null && it !in listOf(".heic", ".heif", ".avif") }
            // Downloads' image-filtered view can omit SVG and unindexed images. The explicit
            // file route uses the document view; readable() still enforces the original accept.
            val documentsView = unknownExtension || op.accept.images
            type = if (documentsView) "*/*" else op.accept.mimes.singleOrNull() ?: "*/*"
            if (!documentsView && op.accept.mimes.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, op.accept.mimes.toTypedArray())
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, op.multiple)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try { documents.launch(intent) }
        catch (_: android.content.ActivityNotFoundException) {
            flight = null
            if (!fallback) openDocuments(op, true) else { toast("没有可用的文件选择器"); settle(op, null) }
        }
    }

    private fun returned(values: List<Uri>) {
        val id = flight; flight = null
        val op = pending?.takeIf { it.id == id }
        if (op == null) { resume(); return }
        if (values.isEmpty()) { settle(op, null); return } // Cancellation never launches a fallback.
        val distinct = values.distinct()
        if (!op.multiple && distinct.size != 1) { settle(op, null); return }
        worker.execute {
            val valid = runCatching { distinct.all { readable(it, op.accept) } }.getOrDefault(false)
            activity.runOnUiThread {
                if (pending !== op) return@runOnUiThread
                if (!valid) { toast("所选文件无法读取或类型不符"); settle(op, null) }
                else runOrWait(op) { settle(op, distinct.toTypedArray()) }
            }
        }
    }

    internal fun readable(uri: Uri, accept: FileAccept): Boolean {
        if (uri.scheme != "content" || uri.authority.isNullOrEmpty()) return false
        val provider = activity.packageManager.resolveContentProvider(uri.authority!!, 0)
        if (provider?.applicationInfo?.uid == android.os.Process.myUid()) return false
        val resolver = activity.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: return false
        if (name.isBlank() || name.any { it == '/' || it == '\\' || it.isISOControl() }) return false
        val mime = resolver.getType(uri)?.lowercase(Locale.ROOT)?.substringBefore(';') ?: "application/octet-stream"
        if (!accept.matches(name, mime)) return false
        return resolver.openInputStream(uri)?.use { it.read(); true } ?: false
    }

    private fun runOrWait(op: Operation, action: () -> Unit) { op.next = action; resume() }
    fun resume() {
        val op = pending ?: return
        if (!same(op.page)) { settle(op, null); return }
        if (flight == null && allowed(op.page)) { val next = op.next; op.next = null; next?.invoke() }
    }
    private fun settle(op: Operation, values: Array<Uri>?) {
        if (pending !== op) return
        pending = null; dialog?.dismiss(); dialog = null
        op.callback.onReceiveValue(values)
    }
    fun cancel() { pending?.let { settle(it, null) } }
    fun close() { cancel(); worker.shutdownNow() }
    private fun toast(message: String) { Toast.makeText(activity, message, Toast.LENGTH_SHORT).show() }
}
