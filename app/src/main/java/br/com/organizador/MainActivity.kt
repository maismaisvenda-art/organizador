package br.com.organizador

import kotlin.concurrent.thread
import androidx.activity.result.IntentSenderRequest
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.provider.MediaStore
import android.media.MediaScannerConnection
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Organizador — app Android.
 * A interface (pastas, senhas, editor) roda em index.html dentro de um WebView.
 * Esta classe dá ao app os poderes nativos do celular:
 *  - abrir as pastas reais (Downloads, Documentos, WhatsApp, Câmera…)
 *  - salvar arquivos em Download/Organizador
 *  - enviar arquivos e textos direto para o WhatsApp
 *  - seletor de arquivos do Android
 */
class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private class Tx(val file: File, val name: String, val mime: String)
    private val transfers = ConcurrentHashMap<String, Tx>()
    private val storageRoot: File get() = Environment.getExternalStorageDirectory()

    /* Google Drive: o próprio Android pede a autorização; o app só recebe um acesso temporário à sua pasta oculta */
    private val driveLogin = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val data = res.data
        if (data == null) sendDriveToken(null, "Entrada no Google cancelada")
        else try {
            sendDriveToken(Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data).accessToken, null)
        } catch (e: ApiException) {
            sendDriveToken(null, "O Google não autorizou (código ${e.statusCode})")
        }
    }

    private fun sendDriveToken(token: String?, erro: String?) {
        web.evaluateJavascript("window.__onDriveToken&&window.__onDriveToken(" +
            JSONObject.quote(token ?: "") + "," + JSONObject.quote(erro ?: "") + ")", null)
    }

    private fun askDriveToken(interactive: Boolean) {
        val request = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope("https://www.googleapis.com/auth/drive.appdata")))
            .build()
        Identity.getAuthorizationClient(this).authorize(request)
            .addOnSuccessListener { result ->
                val pending = result.pendingIntent
                if (!result.hasResolution() || pending == null) sendDriveToken(result.accessToken, null)
                else if (interactive) driveLogin.launch(IntentSenderRequest.Builder(pending.intentSender).build())
                else sendDriveToken(null, "Entre no Google pela tela Sincronização")
            }
            .addOnFailureListener { sendDriveToken(null, "Google: ${it.message}") }
    }

    private val chooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val cb = fileCallback
        fileCallback = null
        if (cb != null) {
            val uris = mutableListOf<Uri>()
            val data = res.data
            if (res.resultCode == RESULT_OK && data != null) {
                data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) }
                if (uris.isEmpty()) data.data?.let { uris.add(it) }
            }
            cb.onReceiveValue(uris.toTypedArray())
        }
    }

    private var pendingOpen: String? = null
    @Volatile private var inbox: JSONObject? = null
    private var shareLaunch = false

    private val notifPerm =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { notifyPermission() }

    private val legacyPerms =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { notifyPermission() }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingOpen = intent?.getStringExtra("open")
        Reminders.createChannel(this)
        File(cacheDir, "tx").deleteRecursively()
        File(cacheDir, "share").deleteRecursively()

        val root = FrameLayout(this)
        root.setBackgroundColor(ContextCompat.getColor(this, R.color.bg))
        web = WebView(this)
        root.addView(web, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/phone/", PhoneFiles())
            .addPathHandler("/inbox/", InboxFiles())
            .build()

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val u = request.url
                if (u.host == "appassets.androidplatform.net") return false
                if (u.scheme == "blob" || u.scheme == "data" || u.scheme == "about") return true
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, u))
                } catch (e: ActivityNotFoundException) {
                    Toast.makeText(this@MainActivity, "Nenhum app abre este link", Toast.LENGTH_SHORT).show()
                }
                return true
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                cb: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = cb
                val onlyImages = params.acceptTypes.any { it.startsWith("image") }
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = if (onlyImages) "image/*" else "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                }
                return try {
                    chooser.launch(intent); true
                } catch (e: Exception) {
                    fileCallback = null; false
                }
            }
        }

        web.addJavascriptInterface(Bridge(), "Android")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.__back?window.__back():false") { r ->
                    if (r != "true") moveTaskToBack(true)
                }
            }
        })

        if (savedInstanceState == null) web.loadUrl("https://appassets.androidplatform.net/assets/index.html")
        else web.restoreState(savedInstanceState)

        val a = intent?.action
        shareLaunch = a == Intent.ACTION_SEND || a == Intent.ACTION_SEND_MULTIPLE
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
        val id = intent.getStringExtra("open") ?: return
        if (::web.isInitialized) web.evaluateJavascript("window.__openItem&&window.__openItem(" + JSONObject.quote(id) + ")", null)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
        notifyPermission()
    }

    override fun onPause() {
        web.onPause()
        super.onPause()
    }

    /* ---------------- permissões ---------------- */

    private fun hasStorage(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun requestStorage() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            legacyPerms.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE))
        }
    }

    private fun notifyPermission() {
        if (::web.isInitialized) {
            web.evaluateJavascript("window.__onPermission&&window.__onPermission(${hasStorage()})", null)
            web.evaluateJavascript("window.__onNotifStatus&&window.__onNotifStatus()", null)
        }
    }

    /* ---------------- utilidades ---------------- */

    private fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun syncDir() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "Organizador")

    /** Caminho dentro da pasta de sincronização; recusa qualquer coisa que saia dela. */
    private fun syncFile(rel: String): File? {
        val parts = rel.split('/')
        if (rel.isBlank() || parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        return File(syncDir(), rel)
    }

    private fun safeName(n: String) = n.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "arquivo" }

    /** Armazenamento interno + cartão de memória (se houver). */
    private fun volumeRoots(): List<File> {
        val list = mutableListOf(storageRoot)
        try {
            for (d in getExternalFilesDirs(null)) {
                val p = d?.absolutePath ?: continue
                val i = p.indexOf("/Android/")
                if (i <= 0) continue
                val r = File(p.substring(0, i))
                if (r.isDirectory && list.none { it.absolutePath == r.absolutePath }) list.add(r)
            }
        } catch (_: Exception) { }
        return list
    }

    private fun allowed(f: File): Boolean = try {
        val c = f.canonicalPath
        volumeRoots().any { r -> val rc = r.canonicalPath; c == rc || c.startsWith("$rc/") }
    } catch (e: Exception) {
        false
    }

    private fun isRoot(f: File): Boolean = try {
        volumeRoots().any { it.canonicalPath == f.canonicalPath }
    } catch (e: Exception) {
        true
    }

    private fun scan(f: File) {
        try {
            val paths = if (f.isDirectory) f.walkTopDown().filter { it.isFile }.take(500).map { it.absolutePath }.toList()
            else listOf(f.absolutePath)
            if (paths.isNotEmpty()) MediaScannerConnection.scanFile(this, paths.toTypedArray(), null, null)
        } catch (_: Exception) { }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
        var n = 2
        while (f.exists()) f = File(dir, "$base ($n)$ext").also { n++ }
        return f
    }

    private fun uriFor(f: File): Uri = FileProvider.getUriForFile(this, "$packageName.files", f)

    private fun shareIntent(base: Intent, whatsapp: Boolean) {
        runOnUiThread {
            if (whatsapp) {
                for (pkg in listOf("com.whatsapp", "com.whatsapp.w4b")) {
                    try {
                        startActivity(Intent(base).setPackage(pkg))
                        return@runOnUiThread
                    } catch (_: ActivityNotFoundException) {
                    }
                }
                Toast.makeText(this, "WhatsApp não encontrado. Escolha outro app.", Toast.LENGTH_SHORT).show()
            }
            try {
                startActivity(Intent.createChooser(base, "Enviar com…"))
            } catch (_: Exception) {
            }
        }
    }

    private fun shareFile(f: File, mime: String, whatsapp: Boolean) {
        val i = Intent(Intent.ACTION_SEND).apply {
            type = mime.ifBlank { "*/*" }
            putExtra(Intent.EXTRA_STREAM, uriFor(f))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        shareIntent(i, whatsapp)
    }

    private fun viewFile(f: File, mime: String) {
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uriFor(f), mime.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runOnUiThread {
            try {
                startActivity(Intent.createChooser(i, "Abrir com…"))
            } catch (_: Exception) {
                Toast.makeText(this, "Nenhum app abre este arquivo", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun saveToDownloads(src: File, name: String, mime: String): String {
        val clean = safeName(name)
        if (Build.VERSION.SDK_INT >= 29) {
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, clean)
                put(MediaStore.MediaColumns.MIME_TYPE, mime.ifBlank { mimeOf(clean) })
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Organizador")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
                ?: throw Exception("O Android não deixou criar o arquivo")
            contentResolver.openOutputStream(uri)!!.use { out -> FileInputStream(src).use { it.copyTo(out) } }
            v.clear()
            v.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, v, null, null)
            return "Download/Organizador/$clean"
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            runOnUiThread { requestStorage() }
            throw Exception("Permita o acesso ao armazenamento e tente de novo")
        }
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Organizador")
        dir.mkdirs()
        val out = uniqueFile(dir, clean)
        src.copyTo(out)
        return "Download/Organizador/${out.name}"
    }

    /* ---------------- categorias e busca em todo o celular ---------------- */

    private val docExts = listOf("pdf", "doc", "docx", "odt", "rtf", "txt", "md", "xls", "xlsx", "ods", "csv",
        "ppt", "pptx", "odp", "epub", "pages", "numbers", "key", "hwp", "xml", "json", "html", "htm", "zip", "rar", "7z", "apk")

    private fun queryFiles(uri: Uri, selection: String?, args: Array<String>?): JSONArray {
        val arr = JSONArray()
        val proj = arrayOf(
            MediaStore.MediaColumns.DATA, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED
        )
        try {
            contentResolver.query(uri, proj, selection, args, MediaStore.MediaColumns.DATE_MODIFIED + " DESC")?.use { c ->
                val iD = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
                val iM = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                while (c.moveToNext() && arr.length() < 3000) {
                    val path = c.getString(iD) ?: continue
                    if (path.contains("/.")) continue
                    val f = File(path)
                    if (!f.isFile) continue
                    arr.put(
                        JSONObject().put("name", f.name).put("path", f.absolutePath).put("dir", false)
                            .put("size", f.length()).put("modified", c.getLong(iM) * 1000)
                    )
                }
            }
        } catch (_: Exception) {
        }
        return arr
    }

    private fun walkFiles(dir: File, keep: (File) -> Boolean): JSONArray {
        val arr = JSONArray()
        dir.walkTopDown().onEnter { !it.name.startsWith(".") && it.name != "data" && it.name != "obb" }
            .filter { it.isFile && !it.name.startsWith(".") && keep(it) }
            .sortedByDescending { it.lastModified() }.take(3000)
            .forEach { f ->
                arr.put(JSONObject().put("name", f.name).put("path", f.absolutePath).put("dir", false)
                    .put("size", f.length()).put("modified", f.lastModified()))
            }
        return arr
    }

    private fun extSelection(exts: List<String>): Pair<String, Array<String>> =
        exts.joinToString(" OR ") { "LOWER(" + MediaStore.MediaColumns.DISPLAY_NAME + ") LIKE ?" } to
            exts.map { "%.$it" }.toTypedArray()

    /* ---------------- receber arquivos pelo "Compartilhar" de outros apps ---------------- */

    @Suppress("DEPRECATION")
    private fun streamOf(i: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else i.getParcelableExtra(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun streamsOf(i: Intent): List<Uri>? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else i.getParcelableArrayListExtra(Intent.EXTRA_STREAM)

    private fun handleShare(intent: Intent?) {
        if (intent == null) return
        val act = intent.action
        if (act != Intent.ACTION_SEND && act != Intent.ACTION_SEND_MULTIPLE) return
        val uris = ArrayList<Uri>()
        try {
            if (act == Intent.ACTION_SEND) streamOf(intent)?.let { uris.add(it) }
            else streamsOf(intent)?.let { uris.addAll(it) }
        } catch (_: Exception) { }
        if (uris.isEmpty()) {
            val c = intent.clipData
            if (c != null) for (i in 0 until c.itemCount) c.getItemAt(i).uri?.let { uris.add(it) }
        }
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: ""
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT) ?: ""
        intent.action = Intent.ACTION_MAIN
        Thread {
            val dir = File(cacheDir, "inbox/" + UUID.randomUUID()).apply { mkdirs() }
            val files = JSONArray()
            for (u in uris) {
                try {
                    var name = ""
                    contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val i0 = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (i0 >= 0) name = c.getString(i0) ?: ""
                        }
                    }
                    if (name.isBlank()) name = (u.lastPathSegment ?: "arquivo").substringAfterLast('/')
                    val out = uniqueFile(dir, safeName(name))
                    val inp = contentResolver.openInputStream(u) ?: continue
                    inp.use { s -> FileOutputStream(out).use { o -> s.copyTo(o) } }
                    val mime = contentResolver.getType(u) ?: mimeOf(out.name)
                    files.put(
                        JSONObject().put("name", out.name).put("path", out.absolutePath)
                            .put("size", out.length()).put("mime", mime)
                    )
                } catch (_: Exception) { }
            }
            val box = JSONObject().put("files", files).put("text", if (files.length() == 0) text else "").put("subject", subject)
            if (files.length() == 0 && text.isBlank()) return@Thread
            inbox = box
            runOnUiThread {
                if (::web.isInitialized) web.evaluateJavascript("window.__onInbox&&window.__onInbox()", null)
            }
        }.start()
    }

    private inner class InboxFiles : WebViewAssetLoader.PathHandler {
        override fun handle(path: String): WebResourceResponse {
            return try {
                val p = String(Base64.decode(path, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
                val f = File(p)
                val root = File(cacheDir, "inbox").canonicalPath
                if (!f.canonicalPath.startsWith(root) || !f.isFile) notFound()
                else WebResourceResponse(mimeOf(f.name), null, FileInputStream(f))
            } catch (e: Exception) {
                notFound()
            }
        }

        private fun notFound() =
            WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    }

    /* ---------------- arquivos do celular servidos ao WebView ---------------- */

    private inner class PhoneFiles : WebViewAssetLoader.PathHandler {
        override fun handle(path: String): WebResourceResponse {
            return try {
                val p = String(Base64.decode(path, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
                val f = File(p)
                if (!hasStorage() || !allowed(f) || !f.isFile) notFound()
                else WebResourceResponse(mimeOf(f.name), null, FileInputStream(f))
            } catch (e: Exception) {
                notFound()
            }
        }

        private fun notFound() =
            WebResourceResponse("text/plain", "utf-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
    }

    /* ---------------- ponte com a interface (JavaScript) ---------------- */

    inner class Bridge {
        @JavascriptInterface
        fun driveToken(interactive: Boolean, oldToken: String) {
            thread {
                if (oldToken.isNotEmpty()) runCatching { GoogleAuthUtil.clearToken(this@MainActivity, oldToken) }
                runOnUiThread { askDriveToken(interactive) }
            }
        }

        @JavascriptInterface
        fun hasAllFiles(): Boolean = hasStorage()

        @JavascriptInterface
        fun requestAllFiles() = runOnUiThread { requestStorage() }

        @JavascriptInterface
        fun roots(): String {
            val r = storageRoot
            val list = listOf(
                "Downloads" to Environment.DIRECTORY_DOWNLOADS,
                "Documentos" to Environment.DIRECTORY_DOCUMENTS,
                "Câmera" to "DCIM/Camera",
                "Imagens" to Environment.DIRECTORY_PICTURES,
                "WhatsApp" to "Android/media/com.whatsapp/WhatsApp/Media",
                "WhatsApp (antigo)" to "WhatsApp/Media",
                "Músicas" to Environment.DIRECTORY_MUSIC,
                "Vídeos" to Environment.DIRECTORY_MOVIES,
                "Armazenamento interno" to ""
            )
            val out = JSONArray()
            for ((label, rel) in list) {
                val f = if (rel.isEmpty()) r else File(r, rel)
                if (f.isDirectory) out.put(JSONObject().put("name", label).put("path", f.absolutePath))
            }
            val extra = volumeRoots().drop(1)
            extra.forEachIndexed { i, v ->
                out.put(JSONObject().put("name", if (extra.size > 1) "Cartão de memória ${i + 1}" else "Cartão de memória").put("path", v.absolutePath))
            }
            return out.toString()
        }

        @JavascriptInterface
        fun listDir(path: String): String {
            val dir = File(path)
            if (!hasStorage()) return JSONObject().put("error", "Sem permissão").toString()
            if (!allowed(dir) || !dir.isDirectory) return JSONObject().put("error", "Pasta não encontrada").toString()
            val files = dir.listFiles() ?: return JSONObject().put("error", "O Android não deixou abrir esta pasta").toString()
            val arr = JSONArray()
            files.filter { !it.name.startsWith(".") }
                .sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
                .forEach { f ->
                    arr.put(
                        JSONObject().put("name", f.name).put("path", f.absolutePath)
                            .put("dir", f.isDirectory).put("size", if (f.isFile) f.length() else 0)
                            .put("modified", f.lastModified())
                    )
                }
            return JSONObject().put("path", dir.absolutePath).put("name", dir.name).put("entries", arr).toString()
        }

        @JavascriptInterface
        fun listTree(path: String): String {
            val top = File(path)
            if (!hasStorage() || !allowed(top) || !top.isDirectory) return JSONObject().put("error", "Pasta não encontrada").toString()
            val arr = JSONArray()
            val base = top.parentFile?.absolutePath?.length?.plus(1) ?: 0
            top.walkTopDown()
                .onEnter { !it.name.startsWith(".") || it == top }
                .filter { it.isFile && !it.name.startsWith(".") }
                .take(3000)
                .forEach { f ->
                    arr.put(
                        JSONObject().put("name", f.name).put("path", f.absolutePath)
                            .put("rel", f.absolutePath.substring(base)).put("size", f.length())
                            .put("modified", f.lastModified())
                    )
                }
            return JSONObject().put("files", arr).toString()
        }

        /** Recebe um arquivo do JavaScript em pedaços (base64). */
        @JavascriptInterface
        fun begin(name: String, mime: String): String {
            val dir = File(cacheDir, "tx").apply { mkdirs() }
            val id = UUID.randomUUID().toString()
            val f = File(dir, id)
            f.writeBytes(ByteArray(0))
            transfers[id] = Tx(f, name, mime)
            return id
        }

        @JavascriptInterface
        fun chunk(id: String, b64: String) {
            val tx = transfers[id] ?: return
            FileOutputStream(tx.file, true).use { it.write(Base64.decode(b64, Base64.DEFAULT)) }
        }

        @JavascriptInterface
        fun finish(id: String, action: String): String {
            val tx = transfers.remove(id) ?: return "erro:Transferência não encontrada"
            return try {
                when (action) {
                    "save" -> "ok:" + saveToDownloads(tx.file, tx.name, tx.mime)
                    "whatsapp", "share", "open" -> {
                        val dir = File(cacheDir, "share").apply { mkdirs() }
                        val f = File(dir, safeName(tx.name))
                        tx.file.copyTo(f, true)
                        val mime = tx.mime.ifBlank { mimeOf(f.name) }
                        if (action == "open") viewFile(f, mime) else shareFile(f, mime, action == "whatsapp")
                        "ok:"
                    }
                    else -> "erro:Ação desconhecida"
                }
            } catch (e: Exception) {
                "erro:" + (e.message ?: "Falha")
            } finally {
                tx.file.delete()
            }
        }

        @JavascriptInterface
        fun shareText(text: String) {
            val i = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }
            shareIntent(i, true)
        }

        @JavascriptInterface
        fun category(kind: String): String {
            if (!hasStorage()) return JSONObject().put("error", "Sem permissão").toString()
            val files = MediaStore.Files.getContentUri("external")
            val (name, arr) = when (kind) {
                "downloads" -> "Todos os downloads" to (
                    if (Build.VERSION.SDK_INT >= 29) queryFiles(MediaStore.Downloads.EXTERNAL_CONTENT_URI, null, null)
                    else walkFiles(File(storageRoot, Environment.DIRECTORY_DOWNLOADS)) { true })
                "documents" -> {
                    val (sel, args) = extSelection(docExts)
                    "Todos os documentos" to queryFiles(files, sel, args).let { r ->
                        if (r.length() > 0) r else walkFiles(storageRoot) { docExts.contains(it.extension.lowercase()) }
                    }
                }
                "images" -> "Imagens e fotos" to queryFiles(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, null, null)
                "videos" -> "Vídeos" to queryFiles(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, null, null)
                "audios" -> "Áudios e músicas" to queryFiles(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, null, null)
                else -> "" to JSONArray()
            }
            return JSONObject().put("name", name).put("entries", arr).toString()
        }

        @JavascriptInterface
        fun searchPhone(q: String): String {
            if (!hasStorage()) return JSONObject().put("error", "Sem permissão").toString()
            val term = q.trim()
            if (term.length < 2) return JSONObject().put("name", "Busca").put("entries", JSONArray()).toString()
            var arr = queryFiles(
                MediaStore.Files.getContentUri("external"),
                "LOWER(" + MediaStore.MediaColumns.DISPLAY_NAME + ") LIKE ?", arrayOf("%" + term.lowercase() + "%")
            )
            if (arr.length() == 0) arr = walkFiles(storageRoot) { it.name.contains(term, ignoreCase = true) }
            return JSONObject().put("name", "Busca: $term").put("entries", arr).toString()
        }

        /* ---------- lembretes ---------- */

        @JavascriptInterface
        fun takePendingOpen(): String {
            val s = pendingOpen ?: ""
            pendingOpen = null
            return s
        }

        @JavascriptInterface
        fun syncReminders(json: String) {
            try { Reminders.replaceAll(this@MainActivity, JSONArray(json)) } catch (_: Exception) { }
        }

        @JavascriptInterface
        fun setReminder(json: String): Double {
            return try {
                val r = JSONObject(json)
                Reminders.save(this@MainActivity, r)
                Reminders.schedule(this@MainActivity, r).toDouble()
            } catch (e: Exception) {
                -1.0
            }
        }

        @JavascriptInterface
        fun cancelReminder(id: String) = Reminders.remove(this@MainActivity, id)

        @JavascriptInterface
        fun notifStatus(): String {
            val am = getSystemService(AlarmManager::class.java)
            val pm = getSystemService(PowerManager::class.java)
            return JSONObject()
                .put("notif", Reminders.canNotify(this@MainActivity))
                .put("exact", Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms())
                .put("battery", pm.isIgnoringBatteryOptimizations(packageName))
                .toString()
        }

        @JavascriptInterface
        fun requestNotifications() = runOnUiThread {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                try {
                    startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                } catch (_: Exception) { }
            }
        }

        @JavascriptInterface
        fun openSoundSettings() = runOnUiThread {
            Reminders.createChannel(this@MainActivity)
            try {
                startActivity(
                    Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                        .putExtra(Settings.EXTRA_CHANNEL_ID, Reminders.channel(this@MainActivity))
                )
            } catch (_: Exception) { }
        }

        @SuppressLint("BatteryLife")
        @JavascriptInterface
        fun openBatterySettings() = runOnUiThread {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                try { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Exception) { }
            }
        }

        @JavascriptInterface
        fun openExactAlarmSettings() = runOnUiThread {
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
                } catch (_: Exception) { }
            }
        }

        /** Envia vários arquivos de uma vez (WhatsApp, Gmail, Drive…). */
        @JavascriptInterface
        fun shareMany(idsJson: String): String {
            val ids = try { JSONArray(idsJson) } catch (e: Exception) { JSONArray() }
            val dir = File(cacheDir, "share/" + UUID.randomUUID()).apply { mkdirs() }
            val uris = ArrayList<Uri>()
            val mimes = HashSet<String>()
            for (i in 0 until ids.length()) {
                val tx = transfers.remove(ids.optString(i)) ?: continue
                try {
                    val f = uniqueFile(dir, safeName(tx.name))
                    tx.file.copyTo(f, true)
                    uris.add(uriFor(f))
                    mimes.add(tx.mime.ifBlank { mimeOf(f.name) })
                } catch (_: Exception) {
                } finally {
                    tx.file.delete()
                }
            }
            if (uris.isEmpty()) return "erro:Nada para enviar"
            val type = if (mimes.size == 1) mimes.first() else {
                val tops = mimes.map { it.substringBefore('/') }.toSet()
                if (tops.size == 1) tops.first() + "/*" else "*/*"
            }
            val intent = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
            else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            intent.type = type
            val clip = ClipData.newRawUri("", uris[0])
            for (k in 1 until uris.size) clip.addItem(ClipData.Item(uris[k]))
            intent.clipData = clip
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            shareIntent(intent, false)
            return "ok:" + uris.size
        }

        /* ---------- trabalhar nas pastas do celular ---------- */

        @JavascriptInterface
        fun mkdir(parent: String, name: String): String {
            val p = File(parent)
            if (!hasStorage() || !allowed(p) || !p.isDirectory) return "erro:Pasta inválida"
            val d = uniqueFile(p, safeName(name))
            return if (d.mkdirs()) "ok:" + d.absolutePath else "erro:O Android não deixou criar a pasta aqui"
        }

        /** Grava no celular um arquivo enviado pelo app (begin/chunk). */
        @JavascriptInterface
        fun writeTx(id: String, dir: String): String {
            val tx = transfers.remove(id) ?: return "erro:Arquivo não encontrado"
            return try {
                val d = File(dir)
                if (!hasStorage() || !allowed(d) || !d.isDirectory) "erro:Pasta inválida"
                else {
                    val out = uniqueFile(d, safeName(tx.name))
                    tx.file.copyTo(out)
                    scan(out)
                    "ok:" + out.absolutePath
                }
            } catch (e: Exception) {
                "erro:" + (e.message ?: "Falha ao gravar")
            } finally {
                tx.file.delete()
            }
        }

        @JavascriptInterface
        fun copyPath(src: String, dir: String, move: Boolean): String {
            return try {
                val s = File(src)
                val d = File(dir)
                if (!hasStorage() || !allowed(s) || !allowed(d) || !s.exists() || !d.isDirectory) return "erro:Caminho inválido"
                if (move && isRoot(s)) return "erro:Não dá para mover esta pasta"
                val sc = s.canonicalPath
                val dc = d.canonicalPath
                if (dc == sc || dc.startsWith("$sc/")) return "erro:Não dá para colocar uma pasta dentro dela mesma"
                if (move && s.parentFile?.canonicalPath == dc) return "ok:" + s.absolutePath
                val out = uniqueFile(d, s.name)
                if (move && s.renameTo(out)) {
                    scan(out)
                    return "ok:" + out.absolutePath
                }
                if (s.isDirectory) s.copyRecursively(out) else s.copyTo(out)
                if (move) s.deleteRecursively()
                scan(out)
                "ok:" + out.absolutePath
            } catch (e: Exception) {
                "erro:" + (e.message ?: "Falha")
            }
        }

        @JavascriptInterface
        fun renamePath(path: String, newName: String): String {
            val f = File(path)
            if (!hasStorage() || !allowed(f) || !f.exists() || isRoot(f)) return "erro:Não dá para renomear"
            val t = File(f.parentFile, safeName(newName))
            if (t.exists()) return "erro:Já existe um item com esse nome"
            return if (f.renameTo(t)) { scan(t); "ok:" + t.absolutePath } else "erro:O Android não deixou renomear"
        }

        @JavascriptInterface
        fun deletePath(path: String): String {
            val f = File(path)
            if (!hasStorage() || !allowed(f) || !f.exists() || isRoot(f)) return "erro:Não dá para excluir"
            return if (f.deleteRecursively()) {
                try { MediaScannerConnection.scanFile(this@MainActivity, arrayOf(f.absolutePath), null, null) } catch (_: Exception) { }
                "ok:"
            } else "erro:O Android não deixou excluir tudo"
        }

        @JavascriptInterface
        fun takeInbox(): String {
            val b = inbox
            inbox = null
            return b?.toString() ?: ""
        }

        @JavascriptInterface
        fun clearInbox() {
            try { File(cacheDir, "inbox").deleteRecursively() } catch (_: Exception) { }
        }

        @JavascriptInterface
        fun isShareLaunch(): Boolean = shareLaunch

        @JavascriptInterface
        fun finishShare() = runOnUiThread { finish() }

        @JavascriptInterface
        fun getAlarmMode(): Boolean = Reminders.alarmMode(this@MainActivity)

        @JavascriptInterface
        fun setAlarmMode(on: Boolean) = Reminders.setAlarmMode(this@MainActivity, on)

        @JavascriptInterface
        fun testNotification() {
            Reminders.notify(
                this@MainActivity,
                JSONObject().put("id", "teste-organizador").put("title", "Teste de lembrete")
                    .put("text", "Se você ouviu o som, os lembretes estão funcionando.")
            )
        }

        @JavascriptInterface
        fun shareTextAny(text: String, subject: String) {
            val i = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                if (subject.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, subject)
            }
            shareIntent(i, false)
        }

        /* ---------- sincronização: Documentos/Organizador ---------- */

        @JavascriptInterface
        fun syncRoot(): String {
            if (!hasStorage()) return ""
            val d = syncDir()
            return if (d.isDirectory || d.mkdirs()) d.absolutePath else ""
        }

        @JavascriptInterface
        fun syncList(): String {
            val root = syncDir()
            if (!hasStorage() || !root.isDirectory) return JSONObject().put("error", "Pasta de sincronização indisponível").toString()
            val arr = JSONArray()
            var ok = true
            fun walk(dir: File, prefix: String) {
                val files = dir.listFiles()
                if (files == null) { ok = false; return }
                for (f in files) {
                    val n = f.name
                    if (n.startsWith(".") && n != ".cofre.json" && n != ".organizador-sync") continue
                    if (n.endsWith(".tmp") || n.startsWith("~$")) continue
                    val rel = prefix + n
                    arr.put(
                        JSONObject().put("path", rel).put("dir", f.isDirectory)
                            .put("size", if (f.isDirectory) 0L else f.length())
                            .put("mtime", if (f.isDirectory) 0L else f.lastModified())
                    )
                    if (f.isDirectory) walk(f, "$rel/")
                }
            }
            walk(root, "")
            // lista incompleta nunca pode ser usada: pareceria que os arquivos foram apagados
            if (!ok) return JSONObject().put("error", "Não foi possível ler toda a pasta").toString()
            return JSONObject().put("entries", arr).toString()
        }

        @JavascriptInterface
        fun syncWrite(id: String, rel: String): String {
            val tx = transfers.remove(id) ?: return "erro:Arquivo não encontrado"
            return try {
                val out = syncFile(rel)
                if (!hasStorage() || out == null) "erro:Caminho inválido"
                else {
                    out.parentFile?.mkdirs()
                    val tmp = File(out.parentFile, ".org-" + UUID.randomUUID() + ".tmp")
                    tx.file.copyTo(tmp, true)
                    if (!tmp.renameTo(out)) {
                        tmp.copyTo(out, true)
                        tmp.delete()
                    }
                    "ok:" + out.length() + "," + out.lastModified()
                }
            } catch (e: Exception) {
                "erro:" + (e.message ?: "Falha ao gravar")
            } finally {
                tx.file.delete()
            }
        }

        @JavascriptInterface
        fun syncMkdir(rel: String): String {
            val d = syncFile(rel)
            return if (hasStorage() && d != null && (d.isDirectory || d.mkdirs())) "ok" else "erro:Não foi possível criar a pasta"
        }

        /** Apaga um arquivo, ou uma pasta vazia. Nunca apaga uma pasta com conteúdo. */
        @JavascriptInterface
        fun syncRemove(rel: String) {
            val f = syncFile(rel) ?: return
            if (!hasStorage()) return
            // temporários do Windows e do Word não são documentos: não podem segurar uma pasta apagada
            val dentro = if (f.isDirectory) f.listFiles() else null
            if (dentro != null && dentro.all { it.isFile && lixo(it.name) }) dentro.forEach { it.delete() }
            f.delete()
        }

        private fun lixo(n: String) =
            n.startsWith("~$") || n.equals("desktop.ini", true) || n.equals("thumbs.db", true)

        @JavascriptInterface
        fun openPath(path: String) {
            val f = File(path)
            if (allowed(f) && f.isFile) viewFile(f, mimeOf(f.name))
        }

        @JavascriptInterface
        fun sharePath(path: String, whatsapp: Boolean) {
            val f = File(path)
            if (allowed(f) && f.isFile) shareFile(f, mimeOf(f.name), whatsapp)
        }
    }
}
