package aikayun.muchen.shop

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.test.InstrumentationTestCase
import android.view.MotionEvent
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@Suppress("DEPRECATION")
class PhaseThreeTest : InstrumentationTestCase() {
    private val context get() = instrumentation.targetContext
    private var activity: ShopActivity? = null
    private var clipboardBefore: android.content.ClipData? = null
    private var copiedText = false
    private lateinit var web: WebView
    private fun ui(action: () -> Unit) { var error: Throwable? = null; instrumentation.runOnMainSync { try { action() } catch (e: Throwable) { error = e } }; error?.let { throw it } }
    private fun waitFor(label: String, timeout: Long = 15_000, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + timeout
        while (SystemClock.uptimeMillis() < end) { if (condition()) return; Thread.sleep(80) }
        val file = java.io.File(context.getExternalFilesDir(null), "p3-failed.png")
        instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
        fail(label)
    }
    private fun js(script: String): String {
        val latch = CountDownLatch(1); var value = ""
        ui { web.evaluateJavascript(script) { value = it; latch.countDown() } }
        assertTrue("JS reply", latch.await(5, TimeUnit.SECONDS)); return value
    }
    private fun shell(command: String): String = instrumentation.uiAutomation.executeShellCommand(command).use { android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText() }
    private fun native(label: String, minTop: Int = 0, maxTop: Int = Int.MAX_VALUE): Rect? {
        fun find(node: android.view.accessibility.AccessibilityNodeInfo?): Rect? {
            if (node == null) return null
            var found: Rect? = null
            if (node.isVisibleToUser && (node.text?.toString()?.trim() == label || node.contentDescription?.toString()?.trim() == label)) {
                val rect = Rect(); node.getBoundsInScreen(rect); if (!rect.isEmpty && rect.top in minTop..maxTop) found=rect
            }
            // Drawers are later siblings of their dimmed content; prefer the topmost matching control.
            for (i in 0 until node.childCount) find(node.getChild(i))?.let { found=it }; return found
        }
        return find(instrumentation.uiAutomation.rootInActiveWindow) ?:
            instrumentation.uiAutomation.windows.filter { it.isActive || it.isFocused }.firstNotNullOfOrNull { find(it.root) }
    }
    private fun tap(rect: Rect, long: Boolean = false) {
        if (!long) {
            shell("input tap ${rect.centerX()} ${rect.centerY()}")
            Thread.sleep(550)
            return
        }
        val down = SystemClock.uptimeMillis()
        instrumentation.uiAutomation.injectInputEvent(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, rect.exactCenterX(), rect.exactCenterY(), 0).apply { source=android.view.InputDevice.SOURCE_TOUCHSCREEN },true)
        Thread.sleep(if (long) 800 else 60)
        instrumentation.uiAutomation.injectInputEvent(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, rect.exactCenterX(), rect.exactCenterY(), 0).apply { source=android.view.InputDevice.SOURCE_TOUCHSCREEN },true)
        Thread.sleep(550)
    }
    private fun click(label: String) { waitFor("native control $label") { native(label) != null }; tap(native(label)!!) }
    private fun pick(id: String) {
        js("scrollTo(0,0);void 0")
        tap(element(id))
    }
    private fun fixtureDirectory(name: String = "phase3-lab") {
        waitFor("system Documents window") { instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString()?.endsWith("documentsui")==true }
        shell("input tap 80 160")
        waitFor("Downloads drawer item") { native("下载内容",500)!=null }
        tap(native("下载内容",500)!!)
        waitFor("Downloads root title") { native("下载内容",0,214)!=null }
        click("phase3-files")
        waitFor("fixture root title") { native("phase3-files",0,214)!=null }
        click(name)
        waitFor("fixture folder title") { native(name,0,214)!=null }
    }
    private fun element(id: String): Rect {
        val values = JSONArray(js("(()=>{const r=document.getElementById('$id').getBoundingClientRect();return [r.x,r.y,r.width,r.height,innerWidth,innerHeight]})()"))
        val location = IntArray(2); var width = 0; var height = 0
        ui { web.getLocationOnScreen(location); width = web.width; height = web.height }
        val sx = width / values.getDouble(4); val sy = sx
        val rect = Rect((location[0] + values.getDouble(0)*sx).toInt(), (location[1] + values.getDouble(1)*sy).toInt(),
            (location[0] + (values.getDouble(0)+values.getDouble(2))*sx).toInt(), (location[1] + (values.getDouble(1)+values.getDouble(3))*sy).toInt())
        if (id in listOf("avatar","generic","support")) rect.right = minOf(rect.right, rect.left + 200)
        return rect
    }
    private fun launch(): ShopActivity {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        val monitor = instrumentation.addMonitor(FixtureActivity::class.java.name, null, false)
        shell("am start -W -f 0x10008000 -n ${context.packageName}/${FixtureActivity::class.java.name}")
        val current = monitor.waitForActivityWithTimeout(5000) as ShopActivity; instrumentation.removeMonitor(monitor); activity = current
        ui {
            current.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            current.findViewById<EditText>(R.id.origin_input).setText("files.fixture.test")
            current.findViewById<Button>(R.id.confirm).performClick()
        }
        waitFor("authorized file document") {
            var ready = false
            ui { current.findViewById<WebView>(R.id.browser)?.let { web = it; ready = it.visibility == android.view.View.VISIBLE } }
            ready && js("typeof window.aikayunFiles?.transfer") == "\"function\""
        }
        ready()
        return current
    }
    private fun ready() { waitFor("interactive authorized document") {
        var value=false
        ui {
            val appearance=ShopActivity::class.java.getDeclaredField("appearance").apply { isAccessible=true }.get(activity) as ShellAppearance
            value=appearance.ready && !appearance.gate && ShopActivity::class.java.getDeclaredField("authorized").apply { isAccessible=true }.getBoolean(activity)
        };value
    } }
    private fun dismissPicker() {
        repeat(6) {
            var foreground=false
            ui { foreground=ShopActivity::class.java.getDeclaredField("foreground").apply { isAccessible=true }.getBoolean(activity) }
            if (foreground && instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString()==context.packageName) return
            shell("input keyevent KEYCODE_BACK");Thread.sleep(500)
        }
    }
    override fun setUp() {
        super.setUp(); FixtureActivity.reset()
        context.getSharedPreferences("binding", 0).edit().clear().commit()
        context.getSharedPreferences("file-chooser", 0).edit().putBoolean("prompted", true).commit()
        instrumentation.uiAutomation.serviceInfo = instrumentation.uiAutomation.serviceInfo.apply { flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
    }
    override fun tearDown() {
        FixtureActivity.authWait?.countDown()
        if(copiedText) ui { context.getSystemService(android.content.ClipboardManager::class.java).let { clipboard -> clipboardBefore?.let { clipboard.setPrimaryClip(it) } ?: clipboard.clearPrimaryClip() } }
        shell("input keyevent KEYCODE_BACK")
        activity?.let { ui { it.finish() } }; instrumentation.waitForIdleSync()
        super.tearDown()
    }
    private fun capture(name: String) {
        val file = java.io.File(context.getExternalFilesDir(null), "$name.png")
        instrumentation.uiAutomation.takeScreenshot()?.let { bitmap -> file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) };bitmap.recycle() }
    }
    private fun saved(name: String, images: Boolean = false): Uri? {
        val collection = if (images) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Downloads.EXTERNAL_CONTENT_URI
        return context.contentResolver.query(collection, arrayOf("_id"), "_display_name=?", arrayOf(name), "_id DESC")?.use {
            if (it.moveToFirst()) android.content.ContentUris.withAppendedId(collection, it.getLong(0)) else null
        }
    }
    private fun bytes(uri: Uri) = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
    private fun resultDone() {
        waitFor("native transfer reply", 30_000) { js("window.result") !in listOf("\"working\"", "\"\"") }
        assertEquals("native transfer result", "\"done\"", js("window.result"))
    }

    fun testUtf8SvgLargeAndRecovery() {
        launch()
        js("saveKeys();void 0"); resultDone()
        val keys = saved("p3-卡密.txt")!!
        assertEquals("中文卡密\n卡号：甲123\n密码：乙456\n第二行：完整内容\n", bytes(keys).toString(Charsets.UTF_8))
        println("P3_UTF8 bytes=${bytes(keys).size} sha256=" + java.security.MessageDigest.getInstance("SHA-256").digest(bytes(keys)).joinToString("") { "%02x".format(it) })
        js("saveSvg();void 0"); resultDone()
        val svg = saved("p3-私有附件.svg")!!; assertTrue(bytes(svg).toString(Charsets.UTF_8).startsWith("<svg"))
        js("saveLarge();void 0"); resultDone()
        val large = saved("p3-大附件.png", true)!!
        assertEquals(10*1024*1024-1024, bytes(large).size)
        val expected = ByteArray(10*1024*1024-1024).apply { context.assets.open("file-samples/p3-test.png").use { it.readBytes() }.copyInto(this) }
        assertTrue(java.security.MessageDigest.getInstance("SHA-256").digest(expected).contentEquals(java.security.MessageDigest.getInstance("SHA-256").digest(bytes(large))))
        println("P3_LARGE bytes=${bytes(large).size} sha256=" + java.security.MessageDigest.getInstance("SHA-256").digest(bytes(large)).joinToString("") { "%02x".format(it) })
        assertEquals("\"image/png\"", js("new Blob([raw],{type:'image/png'}).type"))
        js("run(new Blob([new Uint8Array(33554433)]),'too-large.bin');void 0")
        waitFor("clear limit error") { js("window.result.includes('32 MiB')") == "true" }
        js("run(new Blob(['<html>login</html>'],{type:'image/png'}),'bad.png');void 0")
        waitFor("reject HTML masquerading as image") { js("window.result.includes('有效图片')") == "true" }
        assertNull(saved("bad.png", true))
        js("saveKeys();void 0"); resultDone()
        listOf(keys, svg, large).forEach { context.contentResolver.delete(it, null, null) }
    }
    fun testImageHitLinkedImageAndShareBytes() {
        launch()
        for (id in listOf("image", "linked", "private")) {
            tap(element(id), true); click("保存图片")
            waitFor("saved image $id") { saved("图片.png", true) != null }
            val uri = saved("图片.png", true)!!
            assertTrue(context.assets.open("file-samples/p3-test.png").use { it.readBytes() }.contentEquals(bytes(uri)))
            context.contentResolver.delete(uri, null, null)
        }
        // Non-image hit tests must remain available for the platform text selection action mode.
        val copyPoint=element("copy").apply { right=left+160;bottom=top+45 }
        tap(copyPoint, true)
        waitFor("native text selection") { js("getSelection().toString().length>0") == "true" }
        capture("text-selection")
        val selectedText=JSONArray("["+js("getSelection().toString()")+"]").getString(0)
        ui {
            val clipboard=context.getSystemService(android.content.ClipboardManager::class.java);clipboardBefore=clipboard.primaryClip;copiedText=true
            val mode=(web as ObservedWebView).selectionActionMode!!
            val item=(0 until mode.menu.size()).map { mode.menu.getItem(it) }.first { it.title.toString().trim() in listOf("复制","Copy") }
            assertTrue(mode.menu.performIdentifierAction(item.itemId,0))
        }
        waitFor("native copy populated clipboard") {
            var copied="";ui { copied=context.getSystemService(android.content.ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty() };copied==selectedText
        }
        tap(copyPoint,true)
        waitFor("selection opened again") { js("getSelection().toString().length>0") == "true" }
        shell("input keyevent KEYCODE_BACK")
        ready()
        val shareStarted=System.currentTimeMillis()
        tap(element("private"), true); click("分享图片")
        waitFor("system share sheet") { native("P3 文件接收端") != null || native("分享图片") != null }
        capture("share-sheet")
        click("P3 文件接收端")
        var size=0;var mime="";var hash=""
        waitFor("external UID recipient read the granted content URI") {
            context.contentResolver.query(Uri.parse("content://aikayun.muchen.shop.phase1test.test.chooser/share"),null,null,null,null)?.use { row ->
                if(row.moveToFirst() && row.getLong(3)>=shareStarted) { hash=row.getString(0);size=row.getInt(1);mime=row.getString(2);return@waitFor true }
            };false
        }
        assertEquals(221,size);assertEquals("image/png",mime)
        println("P3_EXTERNAL_SHARE size=$size mime=$mime hash=$hash")
    }
    fun testAcceptAndAbnormalUri() {
        launch()
        val accept = FileAccept.parse(arrayOf(".JPG,.heic", "image/png", ".heif", "image/png"))
        assertTrue(accept.images); assertEquals(4, accept.tokens.size)
        assertTrue("image/heic" in accept.mimes && "image/heif" in accept.mimes)
        assertTrue(accept.matches("原图.HEIC", "image/heic")); assertFalse(accept.matches("not.txt", "text/plain"))
        val field = ShopActivity::class.java.getDeclaredField("fileChooser").apply { isAccessible = true }
        val chooser = field.get(activity) as WebFileChooser
        assertFalse(chooser.readable(Uri.parse("file:///data/data/${context.packageName}/shared_prefs/binding.xml"), accept))
        assertFalse(chooser.readable(Uri.parse("content://${context.packageName}.files/shared/secret"), accept))
        assertEquals("_bad_name.svg", WebFileActions.safeName("../bad\nname", "image/svg+xml"))
    }
    fun testOldDocumentAndIframeCannotSave() {
        launch()
        js("window.oldDocument=aikayunFiles.documentId;window.replies=[];AikayunFilePort.onmessage=e=>replies.push(JSON.parse(e.data));AikayunFilePort.postMessage(JSON.stringify({type:'begin',document:'stale',id:crypto.randomUUID(),name:'evil.txt',mime:'text/plain',length:1,action:'save'}));void 0")
        waitFor("old document rejected") { js("replies[0]?.status") == "\"error\"" }
        js("const frame=document.createElement('iframe');frame.srcdoc='<script>if(window.AikayunFilePort)AikayunFilePort.postMessage(JSON.stringify({type:\"begin\",document:parent.oldDocument,id:crypto.randomUUID(),name:\"iframe.txt\",mime:\"text/plain\",length:0,action:\"save\"}));<\\/script>';document.body.append(frame);void 0")
        Thread.sleep(400); assertNull(saved("evil.txt")); assertNull(saved("iframe.txt"))
    }
    fun testChooserSafCancelAndSameFileTwice() {
        launch()
        pick("avatar"); click("从文件选择")
        waitFor("system documents") { native("最近") != null || native("Recent") != null || native("下载内容") != null || native("phase3-lab") != null }
        dismissPicker()
        waitFor("reauthorized original document") { js("typeof aikayunFiles") == "\"object\"" }
        ready()
        assertEquals("[]", js("selected"))
        repeat(2) {
            pick("generic")
            fixtureDirectory()
            click("搜索");shell("input text p3-test.txt");shell("input keyevent KEYCODE_ENTER")
            waitFor("text document") { native("p3-test.txt",232)!=null };tap(native("p3-test.txt",232)!!)
            waitFor("URI read without allowContentAccess") { js("selected.length") == "1" }
            val selected = JSONObject(JSONArray(js("selected")).getJSONObject(0).toString())
            assertEquals("p3-test.txt", selected.getString("name")); assertTrue(selected.getInt("size") > 0)
            println("P3_SELECTED $selected")
            // Only this isolated debug form permits loopback HTTP to the controlled byte-echo server.
            ui { web.settings.mixedContentMode=android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW }
            js("window.echo=null;uploadGeneric();void 0")
            waitFor("server received exact selected bytes") { js("window.echo!==null") == "true" }
            val received=JSONObject(js("window.echo"));assertFalse(received.toString(),received.has("error"))
            assertEquals(selected.getString("hash"),received.getJSONArray("files").getJSONObject(0).getString("hash"))
            println("P3_SERVER_ECHO $received")
            ui { web.settings.mixedContentMode=android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW }
            js("selected=[];void 0")
            ready()
        }
        ui { assertFalse(web.settings.allowFileAccess); assertFalse(web.settings.allowContentAccess) }
        for ((input,name) in listOf("generic" to "p3-test.pdf","generic" to "p3-test.zip","support" to "p3-test.svg","avatar" to "p3-test.png","avatar" to "p3-test.jpg","avatar" to "p3-test.heic")) {
            js("selected=[];void 0");ready()
            pick(input)
            if(input!="generic") click("从文件选择")
            if(input=="support") ui {
                val chooser=ShopActivity::class.java.getDeclaredField("fileChooser").apply { isAccessible=true }.get(activity)
                val op=WebFileChooser::class.java.getDeclaredField("pending").apply { isAccessible=true }.get(chooser)!!
                val accept=op.javaClass.getDeclaredField("accept").apply { isAccessible=true }.get(op) as FileAccept
                assertTrue("support input accepts SVG: $accept", "image/svg+xml" in accept.mimes)
            }
            fixtureDirectory()
            if(input=="generic") ui {
                val chooser=ShopActivity::class.java.getDeclaredField("fileChooser").apply { isAccessible=true }.get(activity)
                val op=WebFileChooser::class.java.getDeclaredField("pending").apply { isAccessible=true }.get(chooser)!!
                val accept=op.javaClass.getDeclaredField("accept").apply { isAccessible=true }.get(op) as FileAccept
                assertEquals(emptyList<String>(),accept.tokens)
            }
            click("搜索");shell("input text $name");shell("input keyevent KEYCODE_ENTER")
            waitFor("document $name") { native(name,232)!=null }
            tap(native(name,232)!!)
            waitFor("selected $name") { js("selected.length")=="1" }
            val row=JSONArray(js("selected")).getJSONObject(0)
            val expected=context.assets.open("file-samples/$name").use { it.readBytes() }
            val hash=java.security.MessageDigest.getInstance("SHA-256").digest(expected).joinToString("") { "%02x".format(it) }
            assertEquals(name,row.getString("name"));assertEquals(expected.size,row.getInt("size"));assertEquals(hash,row.getString("hash"))
            val mime=mapOf("pdf" to "application/pdf","zip" to "application/zip","svg" to "image/svg+xml","png" to "image/png","jpg" to "image/jpeg","heic" to "image/heic").getValue(name.substringAfterLast('.'))
            assertEquals(mime,row.getString("type"))
            ui { web.settings.mixedContentMode=android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW }
            js("window.echo=null;uploadGeneric();void 0");waitFor("echo $name") { js("window.echo!==null")=="true" }
            val received=JSONObject(js("window.echo"));assertEquals(received.toString(),hash,received.getJSONArray("files").getJSONObject(0).getString("hash"))
            ui { web.settings.mixedContentMode=android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW }
            capture("selected-"+name.substringAfterLast('.'))
        }
        js("selected=[];void 0");ready();pick("support");click("从文件选择")
        ui {
            val chooser=ShopActivity::class.java.getDeclaredField("fileChooser").apply { isAccessible=true }.get(activity)
            val op=WebFileChooser::class.java.getDeclaredField("pending").apply { isAccessible=true }.get(chooser)!!
            assertTrue("support input requests multiple files",op.javaClass.getDeclaredField("multiple").apply { isAccessible=true }.getBoolean(op))
        }
        fixtureDirectory("p3-multiple");click("更多选项");click("全选")
        waitFor("confirm multiple files") { native("选择")!=null || native("打开")!=null || native("完成")!=null }
        when { native("选择")!=null -> click("选择");native("打开")!=null -> click("打开");else -> click("完成") }
        waitFor("two original image URIs returned") { js("selected.length")=="2" }
        capture("support-multiple-files")
    }
    fun testChooserResultWaitsForAuthorizationAndDenialCancelsOnce() {
        val current = launch()
        var count = 0; var cancelled = false
        val chooser = ShopActivity::class.java.getDeclaredField("fileChooser").apply { isAccessible = true }.get(current) as WebFileChooser
        val page = FilePage(web, "https://files.fixture.test/", fieldLong("viewId"), fieldLong("documentId"))
        // The lifecycle is the actual Activity's gate; only the controlled result is injected.
        val params = object : android.webkit.WebChromeClient.FileChooserParams() {
            override fun getMode() = MODE_OPEN
            override fun getAcceptTypes() = arrayOf("text/plain")
            override fun isCaptureEnabled() = false
            override fun getTitle(): CharSequence? = null
            override fun getFilenameHint(): String? = null
            override fun createIntent() = Intent(Intent.ACTION_OPEN_DOCUMENT).setType("text/plain")
        }
        ui { chooser.show(page, { count++; cancelled = it == null }, params) }
        waitFor("system picker backgrounded the Activity") { var stopped=false;ui { stopped=!ShopActivity::class.java.getDeclaredField("foreground").apply { isAccessible=true }.getBoolean(current) };stopped }
        dismissPicker()
        waitFor("cancel settled once") { count == 1 }; assertTrue(cancelled)
        FixtureActivity.result = Authorization.Denied("not_authorized")
        ui { instrumentation.callActivityOnStop(current); instrumentation.callActivityOnStart(current) }
        waitFor("denial destroys old document") { fieldLong("viewId") != page.viewId }
        assertEquals(1, count)
    }
    private fun fieldLong(name: String) = ShopActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.getLong(activity)

    fun testBase64FallbackCancelAndRetry() {
        launch()
        val document = js("aikayunFiles.documentId")
        val script = context.assets.open("native-files.js").bufferedReader().use { it.readText() }
        js("delete window.aikayunFiles;($script)($document,33554432,false);void 0")
        js("saveLarge();void 0"); resultDone()
        js("window.abortFile=new AbortController();window.result='working';aikayunFiles.transfer(new Blob([new Uint8Array(1000000)]),'cancel.bin','save',abortFile.signal).then(()=>result='done',e=>result=e.message);abortFile.abort();void 0")
        waitFor("cancel receipt") { js("window.result.includes('取消')") == "true" }
        Thread.sleep(300); assertNull(saved("cancel.bin"))
        js("saveKeys();void 0"); resultDone()
        assertEquals(0, java.io.File(context.cacheDir, "file-transfers").listFiles()?.size ?: 0)
    }

    fun testMediaPermissionDeniedDoesNotBlockSaf() {
        val current = launch()
        context.getSharedPreferences("file-chooser",0).edit().putBoolean("prompted",false).commit()
        pick("avatar")
        waitFor("media permission dialog") { native("拒绝") != null || native("不允许") != null }
        capture("media-permission")
        if (native("拒绝") != null) click("拒绝") else click("不允许")
        click("从文件选择")
        waitFor("documents still available after denial") { native("最近") != null || native("p3-test.txt") != null || native("phase3-lab") != null }
        dismissPicker()
        waitFor("normal authorization after cancel") { var allowed=false;ui { allowed=ShopActivity::class.java.getDeclaredField("authorized").apply { isAccessible=true }.getBoolean(current) };allowed }
        ready()
        pick("avatar"); click("从文件选择") // No permission loop.
        Thread.sleep(250);dismissPicker()
    }

    fun testPublicHttpsDownloadManagerCompletes() {
        launch()
        val manager = context.getSystemService(android.app.DownloadManager::class.java)
        js("const a=document.createElement('a');a.id='public';a.href='https://www.w3.org/WAI/ER/tests/xhtml/testfiles/resources/pdf/dummy.pdf';a.download='p3-public.pdf';a.textContent='下载公开 PDF';document.body.append(a);a.scrollIntoView();void 0")
        tap(element("public"))
        var id = -1L;var uri: Uri? = null
        waitFor("DownloadManager completed", 60_000) {
            manager.query(android.app.DownloadManager.Query())?.use { cursor ->
                if(cursor.moveToLast()) {
                    id=cursor.getLong(cursor.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_ID))
                    if(cursor.getInt(cursor.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_STATUS))==android.app.DownloadManager.STATUS_SUCCESSFUL) { uri=manager.getUriForDownloadedFile(id);return@waitFor true }
                }
            };false
        }
        assertTrue(bytes(uri!!).toString(Charsets.ISO_8859_1).startsWith("%PDF-"))
        android.graphics.pdf.PdfRenderer(manager.openDownloadedFile(id)).use { assertTrue(it.pageCount>0) }
        manager.remove(id)
    }

    fun testEarlyResultAwaitsAllowedAndNetworkRetry() {
        val current = launch()
        val chooser = ShopActivity::class.java.getDeclaredField("fileChooser").apply { isAccessible=true }.get(current) as WebFileChooser
        val page = FilePage(web,"https://files.fixture.test/",fieldLong("viewId"),fieldLong("documentId"))
        val returned = WebFileChooser::class.java.getDeclaredMethod("returned",List::class.java).apply { isAccessible=true }
        val uri = Uri.parse("content://aikayun.muchen.shop.phase1test.test.chooser/selected")
        val provider=context.packageManager.resolveContentProvider(uri.authority!!,0)
        println("P3_PROVIDER process=${android.os.Process.myUid()} provider=${provider?.applicationInfo?.uid} type=${context.contentResolver.getType(uri)} bytes="+context.contentResolver.openInputStream(uri)?.use { it.readBytes().size })
        assertTrue("controlled external provider is readable",chooser.readable(uri,FileAccept.parse(arrayOf("text/plain"))))
        val params = object : android.webkit.WebChromeClient.FileChooserParams() {
            override fun getMode() = MODE_OPEN
            override fun getAcceptTypes() = arrayOf("text/plain")
            override fun isCaptureEnabled() = false
            override fun getTitle(): CharSequence? = null
            override fun getFilenameHint(): String? = null
            override fun createIntent() = Intent(Intent.ACTION_OPEN_DOCUMENT).setType("text/plain")
        }
        for (networkFailure in listOf(false,true)) {
            var count=0;var values: Array<Uri>?=null
            FixtureActivity.result = if(networkFailure) Authorization.Failed("受控网络失败") else Authorization.Allowed()
            val latch=CountDownLatch(1);FixtureActivity.authWait=latch
            ui { chooser.show(page,{ count++;values=it;println("P3_EARLY_RESULT failure=$networkFailure values=${it?.toList()}") },params) }
            waitFor("picker backgrounded") { var stopped=false;ui { stopped=!ShopActivity::class.java.getDeclaredField("foreground").apply { isAccessible=true }.getBoolean(current) };stopped }
            // Inject only the external picker result; authorization and restoration remain the real Activity's.
            ui { returned.invoke(chooser,listOf(uri)) }
            Thread.sleep(250);assertEquals(0,count)
            dismissPicker()
            Thread.sleep(200);assertEquals(0,count)
            latch.countDown();FixtureActivity.authWait=null
            if(networkFailure) {
                waitFor("retry gate") { var status="";ui { status=(ShopActivity::class.java.getDeclaredField("status").apply { isAccessible=true }.get(current) as android.widget.TextView).text.toString() };status.contains("受控网络失败") }
                assertEquals(0,count);FixtureActivity.result=Authorization.Allowed()
                ui { (ShopActivity::class.java.getDeclaredField("confirm").apply { isAccessible=true }.get(current) as Button).performClick() }
            }
            waitFor("one result after Allowed") { count==1 }
            assertEquals(uri,values!!.single());Thread.sleep(150);assertEquals(1,count)
        }
    }

    fun testZPartialAndFullGrantStillOpenSystemPhotoPicker() {
        if(android.os.Build.VERSION.SDK_INT<34) return
        launch()
        val chooser=ShopActivity::class.java.getDeclaredField("fileChooser").apply { isAccessible=true }.get(activity) as WebFileChooser
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName,android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        assertEquals("partial",chooser.mediaAccess())
        for (state in listOf("partial","full")) {
            if(state=="full") instrumentation.uiAutomation.grantRuntimePermission(context.packageName,android.Manifest.permission.READ_MEDIA_IMAGES)
            assertEquals(state,chooser.mediaAccess());ready();pick("avatar");click("选择照片")
            waitFor("system photo picker $state") { instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString()?.let { it!=context.packageName }==true }
            capture("photo-picker-$state")
            dismissPicker();ready();assertEquals("[]",js("selected"))
        }
    }
}
