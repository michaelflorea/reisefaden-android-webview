package de.reisefaden.webview

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val APP_URL = "https://reisefaden.vercel.app/"

        // true  = Echtes 100-%-Fullscreen (Uhr, Akku & Nav-Leiste ausgeblendet; per Rand-Wisch kurz sichtbar)
        // false = Edge-to-Edge wie bei normalen Apps (Leisten bleiben transparent sichtbar, keine Balken)
        private const val HIDE_SYSTEM_BARS = true

        private const val EXTRA_PICK_IMAGES_LOCATION =
            "android.provider.extra.PICK_IMAGES_REQUEST_LOCATION_METADATA_ACCESS"
    }

    private data class ActiveDownload(
        val fileName: String,
        val outputStream: OutputStream,
        val mediaStoreUri: Uri? = null,
        val legacyFile: File? = null
    )

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingChooserParams: WebChromeClient.FileChooserParams? = null
    private var pendingGeoOrigin: String? = null
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null
    private var wasImeVisible = false

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val activeDownloads = ConcurrentHashMap<String, ActiveDownload>()
    private val pendingBlobNonces = ConcurrentHashMap.newKeySet<String>()

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val missing = results.filterValues { !it }.keys
        if (missing.isNotEmpty()) {
            Toast.makeText(
                this,
                "Hinweis: Fuer GPS-EXIF-Daten bitte Fotos & Medien-Standort komplett erlauben.",
                Toast.LENGTH_LONG
            ).show()
        }
        val params = pendingChooserParams
        if (params != null) {
            pendingChooserParams = null
            launchFilePicker(params)
        }
    }

    private val geoPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        pendingGeoCallback?.invoke(pendingGeoOrigin, granted, false)
        pendingGeoOrigin = null
        pendingGeoCallback = null
    }

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback
        filePathCallback = null
        if (callback == null) return@registerForActivityResult

        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }

        val pickedUris = extractPickedUris(result.data!!)
        if (pickedUris.isEmpty()) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }

        // Original-Bytes im Hintergrund inkl. GPS-EXIF in den App-Cache kopieren
        ioExecutor.execute {
            val cachedUris = copyUrisPreservingExif(pickedUris)
            runOnUiThread {
                callback.onReceiveValue(if (cachedUris.isEmpty()) null else cachedUris)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this)
        webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(webView)
        setContentView(root)

        applySystemBarMode()

        // Kein Padding fuer Status-/Nav-Leiste (echtes Fullscreen / Edge-to-Edge),
        // aber weiterhin Platz fuer die Bildschirmtastatur (IME), damit Eingabefelder sichtbar bleiben.
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = ime.bottom > 0
            view.setPadding(0, 0, 0, ime.bottom)

            if (HIDE_SYSTEM_BARS && wasImeVisible && !imeVisible) {
                view.post { applySystemBarMode() }
            }
            wasImeVisible = imeVisible

            if (imeVisible) {
                WindowInsetsCompat.Builder(insets)
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.NONE)
                    .build()
            } else {
                insets
            }
        }

        configureWebView()
        setupBackNavigation()
        requestMediaPermissionsIfNeeded(launchPickerAfter = false)

        if (savedInstanceState == null) {
            webView.loadUrl(APP_URL)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applySystemBarMode()
        }
    }

    private fun applySystemBarMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (HIDE_SYSTEM_BARS) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        // Security: Kein Remote-Debugging ueber USB/Chrome DevTools erlauben
        WebView.setWebContentsDebuggingEnabled(false)

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            // Security: Kein file://-Zugriff noetig (Uploads laufen ueber FileProvider content://)
            allowFileAccess = false
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            // Security: Kein unverschluesseltes HTTP innerhalb von HTTPS zulassen
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            loadWithOverviewMode = true
            useWideViewPort = true
        }

        webView.addJavascriptInterface(DownloadBridge(), "AndroidDownloadBridge")

        val appHost = Uri.parse(APP_URL).host

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectDownloadHelperScript(view)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false

                // blob: und data: niemals abfangen, damit der DownloadListener greift
                if (scheme == "blob" || scheme == "data") {
                    return false
                }

                // Nur HTTPS auf der eigenen Domain innerhalb der WebView laden
                if (scheme == "https" && uri.host.equals(appHost, ignoreCase = true)) {
                    return false
                }

                // Externe Links, unverschluesseltes HTTP, mailto:, tel:, geo: an das System geben
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Exception) {
                    true
                }
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            handleWebDownload(url, userAgent, contentDisposition, mimetype)
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                // Laufenden alten Callback sauber abbrechen, sonst friert <input type=file> ein
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                if (filePathCallback == null || fileChooserParams == null) {
                    return false
                }

                if (hasMissingMediaPermissions()) {
                    pendingChooserParams = fileChooserParams
                    requestMediaPermissionsIfNeeded(launchPickerAfter = true)
                } else {
                    launchFilePicker(fileChooserParams)
                }
                return true
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                // Security: Live-Standort ausschliesslich fuer die eigene HTTPS-Origin erlauben
                val parsed = origin?.let { Uri.parse(it) }
                val isAllowedOrigin = parsed?.scheme.equals("https", ignoreCase = true) &&
                    parsed?.host.equals(appHost, ignoreCase = true)

                if (!isAllowedOrigin) {
                    callback?.invoke(origin, false, false)
                    return
                }

                if (ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.ACCESS_FINE_LOCATION
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    callback?.invoke(origin, true, false)
                } else {
                    pendingGeoOrigin = origin
                    pendingGeoCallback = callback
                    geoPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                }
            }
        }
    }

    /**
     * Merkt sich den Dateinamen aus <a download="..."> und verzoegert URL.revokeObjectURL,
     * damit Videos/PDFs aus blob:-URLs sauber per fetch() ausgelesen werden koennen.
     */
    private fun injectDownloadHelperScript(view: WebView?) {
        val script = """
            (function() {
              if (window.__rfDownloadHooked) return;
              window.__rfDownloadHooked = true;
              window.__rfDownloadNames = Object.create(null);

              function rememberAnchor(el) {
                if (!el) return;
                var a = el.closest ? el.closest('a[href]') : (el.tagName === 'A' ? el : null);
                if (a && a.href && a.download) {
                  window.__rfDownloadNames[a.href] = a.download;
                }
              }

              document.addEventListener('click', function(e) {
                rememberAnchor(e.target);
              }, true);

              var origClick = HTMLAnchorElement.prototype.click;
              HTMLAnchorElement.prototype.click = function() {
                if (this.href && this.download) {
                  window.__rfDownloadNames[this.href] = this.download;
                }
                return origClick.apply(this, arguments);
              };

              var origRevoke = URL.revokeObjectURL;
              URL.revokeObjectURL = function(u) {
                setTimeout(function() {
                  try { origRevoke.call(URL, u); } catch (_) {}
                }, 60000);
              };
            })();
        """.trimIndent()
        view?.evaluateJavascript(script, null)
    }

    private fun handleWebDownload(
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?
    ) {
        if (url.isNullOrBlank()) return

        when {
            url.startsWith("blob:", ignoreCase = true) -> {
                val guessedName = URLUtil.guessFileName(url, contentDisposition, mimetype)
                startBlobDownload(url, guessedName, mimetype)
            }
            url.startsWith("data:", ignoreCase = true) -> {
                val guessedName = URLUtil.guessFileName(url, contentDisposition, mimetype)
                saveDataUrl(url, guessedName, mimetype)
            }
            url.startsWith("https://", ignoreCase = true) -> {
                enqueueHttpDownload(url, userAgent, contentDisposition, mimetype)
            }
            else -> {
                Toast.makeText(this, "Download-Typ nicht unterstuetzt.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun enqueueHttpDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?
    ) {
        val guessed = URLUtil.guessFileName(url, contentDisposition, mimetype)
        val fileName = buildFinalFileName(guessed, mimetype)
        try {
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                if (!mimetype.isNullOrBlank()) {
                    setMimeType(mimetype)
                }
                val cookies = CookieManager.getInstance().getCookie(url)
                if (!cookies.isNullOrBlank()) {
                    addRequestHeader("Cookie", cookies)
                }
                if (!userAgent.isNullOrBlank()) {
                    addRequestHeader("User-Agent", userAgent)
                }
                setTitle(fileName)
                setDescription("Wird heruntergeladen...")
                setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            }
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(request)
            Toast.makeText(this, "Download gestartet: $fileName", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "Download fehlgeschlagen: ${e.message ?: "Unbekannter Fehler"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun startBlobDownload(blobUrl: String, fallbackName: String, mimetype: String?) {
        Toast.makeText(this, "Speichere Datei in Downloads...", Toast.LENGTH_SHORT).show()

        // Security: Einmal-Token pro nativ ausgeloestem Download, damit fremdes JS/iFrames
        // die Download-Bridge nicht unbefugt aufrufen koennen.
        val nonce = UUID.randomUUID().toString()
        pendingBlobNonces.add(nonce)

        val js = """
            (async function() {
              var nonce = ${JSONObject.quote(nonce)};
              var dlId = null;
              try {
                var url = ${JSONObject.quote(blobUrl)};
                var suggestedMime = ${JSONObject.quote(mimetype ?: "")};
                var fallbackName = ${JSONObject.quote(fallbackName)};
                var rememberedName = (window.__rfDownloadNames && window.__rfDownloadNames[url]) || "";
                var resp = await fetch(url);
                if (!resp.ok) throw new Error('Blob-Abruf fehlgeschlagen (' + resp.status + ')');
                var blob = await resp.blob();
                var mime = blob.type || suggestedMime || 'application/octet-stream';
                var fileName = rememberedName || fallbackName;
                dlId = AndroidDownloadBridge.startDownload(nonce, fileName, mime);
                if (!dlId) throw new Error('Konnte Zieldatei in Downloads nicht anlegen');

                var chunkSize = 512 * 1024;
                var offset = 0;
                while (offset < blob.size) {
                  var slice = blob.slice(offset, offset + chunkSize);
                  var buf = await slice.arrayBuffer();
                  var bytes = new Uint8Array(buf);
                  var binary = '';
                  var step = 8192;
                  for (var i = 0; i < bytes.length; i += step) {
                    binary += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
                  }
                  var ok = AndroidDownloadBridge.appendChunk(dlId, btoa(binary));
                  if (!ok) throw new Error('Fehler beim Schreiben der Daten');
                  offset += chunkSize;
                }
                AndroidDownloadBridge.finishDownload(dlId);
              } catch (e) {
                AndroidDownloadBridge.failDownload(nonce, dlId || '', String(e && e.message ? e.message : e));
              }
            })();
        """.trimIndent()

        webView.evaluateJavascript(js, null)
    }

    private fun saveDataUrl(dataUrl: String, fallbackName: String, mimetype: String?) {
        ioExecutor.execute {
            var startedId: String? = null
            try {
                val commaIdx = dataUrl.indexOf(',')
                if (commaIdx < 0) throw IllegalArgumentException("Ungueltige Data-URL")
                val header = dataUrl.substring(5, commaIdx)
                val payload = dataUrl.substring(commaIdx + 1)
                val isBase64 = header.endsWith(";base64", ignoreCase = true)
                val extractedMime = header.substringBefore(';').ifBlank {
                    mimetype ?: "application/octet-stream"
                }
                val bytes = if (isBase64) {
                    Base64.decode(payload, Base64.DEFAULT)
                } else {
                    Uri.decode(payload).toByteArray(Charsets.UTF_8)
                }
                val id = beginNativeDownload(fallbackName, extractedMime)
                    ?: throw IllegalStateException("Zieldatei konnte nicht erstellt werden")
                startedId = id
                val active = activeDownloads[id] ?: throw IllegalStateException("Download nicht aktiv")
                active.outputStream.write(bytes)
                completeNativeDownload(id)
            } catch (e: Exception) {
                abortNativeDownload(startedId, e.message ?: "Data-Download fehlgeschlagen")
            }
        }
    }

    private fun beginNativeDownload(fileName: String?, mimeType: String?): String? {
        return try {
            val target = createDownloadTarget(fileName, mimeType) ?: return null
            val id = UUID.randomUUID().toString()
            activeDownloads[id] = target
            id
        } catch (_: Exception) {
            null
        }
    }

    private fun completeNativeDownload(downloadId: String) {
        val active = activeDownloads.remove(downloadId) ?: return
        try {
            active.outputStream.flush()
            active.outputStream.close()
            if (active.mediaStoreUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                contentResolver.update(active.mediaStoreUri, doneValues, null, null)
            } else if (active.legacyFile != null) {
                MediaScannerConnection.scanFile(
                    this,
                    arrayOf(active.legacyFile.absolutePath),
                    null,
                    null
                )
            }
            runOnUiThread {
                Toast.makeText(
                    this,
                    "Gespeichert in Downloads: ${active.fileName}",
                    Toast.LENGTH_LONG
                ).show()
            }
        } catch (e: Exception) {
            runOnUiThread {
                Toast.makeText(
                    this,
                    "Fehler beim Abschliessen: ${e.message ?: "Unbekannt"}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun abortNativeDownload(downloadId: String?, errorMessage: String?) {
        val active = if (!downloadId.isNullOrBlank()) activeDownloads.remove(downloadId) else null
        if (active != null) {
            try {
                active.outputStream.close()
            } catch (_: Exception) {
            }
            if (active.mediaStoreUri != null) {
                try {
                    contentResolver.delete(active.mediaStoreUri, null, null)
                } catch (_: Exception) {
                }
            }
            active.legacyFile?.delete()
        }
        runOnUiThread {
            Toast.makeText(
                this,
                "Download fehlgeschlagen: ${errorMessage ?: "Unbekannter Fehler"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun createDownloadTarget(rawName: String?, rawMime: String?): ActiveDownload? {
        val safeMime = rawMime?.substringBefore(';')?.trim()?.ifBlank { null }
            ?: "application/octet-stream"
        val fileName = buildFinalFileName(rawName, safeMime)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, safeMime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return null
            val out = contentResolver.openOutputStream(uri) ?: run {
                contentResolver.delete(uri, null, null)
                return null
            }
            ActiveDownload(fileName = fileName, outputStream = out, mediaStoreUri = uri)
        } else {
            val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, fileName)
            ActiveDownload(fileName = fileName, outputStream = FileOutputStream(file), legacyFile = file)
        }
    }

    private fun buildFinalFileName(rawName: String?, mime: String?): String {
        val cleaned = (rawName ?: "")
            .substringAfterLast('/')
            .replace(Regex("[^a-zA-Z0-9._ -]"), "_")
            .trim()

        val baseName = if (
            cleaned.isBlank() ||
            cleaned.equals("downloadfile", ignoreCase = true) ||
            cleaned.equals("downloadfile.bin", ignoreCase = true)
        ) {
            "reisefaden_${System.currentTimeMillis()}"
        } else {
            cleaned
        }

        val normalizedMime = mime?.substringBefore(';')?.trim()?.lowercase()
        val ext = when (normalizedMime) {
            "video/mp4" -> "mp4"
            "video/webm" -> "webm"
            "video/quicktime" -> "mov"
            "application/pdf" -> "pdf"
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "application/zip" -> "zip"
            else -> normalizedMime?.let {
                MimeTypeMap.getSingleton().getExtensionFromMimeType(it)
            }
        }

        if (ext.isNullOrBlank()) return baseName
        if (baseName.endsWith(".$ext", ignoreCase = true)) return baseName
        if (baseName.endsWith(".bin", ignoreCase = true)) {
            return baseName.dropLast(4) + ".$ext"
        }
        val hasExtension = baseName.contains('.') && baseName.substringAfterLast('.').length in 1..5
        return if (hasExtension) baseName else "$baseName.$ext"
    }

    private inner class DownloadBridge {

        @JavascriptInterface
        fun startDownload(nonce: String?, fileName: String?, mimeType: String?): String {
            if (nonce.isNullOrBlank() || !pendingBlobNonces.remove(nonce)) {
                return ""
            }
            return beginNativeDownload(fileName, mimeType) ?: ""
        }

        @JavascriptInterface
        fun appendChunk(downloadId: String, base64Chunk: String): Boolean {
            val active = activeDownloads[downloadId] ?: return false
            return try {
                val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
                active.outputStream.write(bytes)
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun finishDownload(downloadId: String) {
            completeNativeDownload(downloadId)
        }

        @JavascriptInterface
        fun failDownload(nonce: String?, downloadId: String?, errorMessage: String?) {
            val hasActive = !downloadId.isNullOrBlank() && activeDownloads.containsKey(downloadId)
            val hadValidNonce = !nonce.isNullOrBlank() && pendingBlobNonces.remove(nonce)
            if (!hasActive && !hadValidNonce) {
                return
            }
            abortNativeDownload(downloadId, errorMessage)
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun requiredMediaPermissions(): Array<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.READ_MEDIA_IMAGES)
        } else {
            list.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            list.add(Manifest.permission.ACCESS_MEDIA_LOCATION)
        }
        return list.toTypedArray()
    }

    private fun hasMissingMediaPermissions(): Boolean {
        return requiredMediaPermissions().any { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestMediaPermissionsIfNeeded(launchPickerAfter: Boolean) {
        val missing = requiredMediaPermissions().filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            mediaPermissionLauncher.launch(missing.toTypedArray())
        } else if (launchPickerAfter) {
            val params = pendingChooserParams
            pendingChooserParams = null
            if (params != null) launchFilePicker(params)
        }
    }

    private fun launchFilePicker(params: WebChromeClient.FileChooserParams) {
        val acceptTypes = params.acceptTypes
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?: emptyList()

        val wantsImagesOnly = acceptTypes.isNotEmpty() && acceptTypes.all {
            it.startsWith("image/") || it.equals(".jpg", true) ||
                it.equals(".jpeg", true) || it.equals(".png", true) ||
                it.equals(".webp", true) || it.equals(".heic", true)
        }

        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (wantsImagesOnly) "image/*" else "*/*"
            if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
            putExtra(EXTRA_PICK_IMAGES_LOCATION, true)
        }

        try {
            filePickerLauncher.launch(intent)
        } catch (_: Exception) {
            filePathCallback?.onReceiveValue(null)
            filePathCallback = null
        }
    }

    private fun extractPickedUris(data: Intent): List<Uri> {
        val uris = mutableListOf<Uri>()
        val clipData = data.clipData
        if (clipData != null && clipData.itemCount > 0) {
            for (i in 0 until clipData.itemCount) {
                clipData.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        } else {
            data.data?.let { uris.add(it) }
        }
        return uris
    }

    private fun copyUrisPreservingExif(uris: List<Uri>): Array<Uri> {
        val uploadDir = File(cacheDir, "uploads").apply {
            if (exists()) {
                listFiles()?.forEach { it.delete() }
            } else {
                mkdirs()
            }
        }

        val resultUris = mutableListOf<Uri>()

        uris.forEachIndexed { index, pickedUri ->
            val mediaStoreUri = resolveToMediaStoreImageUri(pickedUri)
            val sourceUri = if (mediaStoreUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    MediaStore.setRequireOriginal(mediaStoreUri)
                } catch (_: Exception) {
                    mediaStoreUri
                }
            } else {
                pickedUri
            }

            val originalName = queryDisplayName(mediaStoreUri ?: pickedUri)
                ?: "upload_${System.currentTimeMillis()}_$index.jpg"
            val safeName = originalName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val targetFile = File(uploadDir, "${index}_$safeName")

            val copied = copyStream(sourceUri, targetFile) ||
                (sourceUri != pickedUri && copyStream(pickedUri, targetFile))

            if (copied) {
                val fileUri = FileProvider.getUriForFile(
                    this,
                    "${packageName}.fileprovider",
                    targetFile
                )
                resultUris.add(fileUri)
            }
        }

        return resultUris.toTypedArray()
    }

    private fun copyStream(source: Uri, dest: File): Boolean {
        return try {
            contentResolver.openInputStream(source)?.use { input ->
                FileOutputStream(dest).use { output ->
                    input.copyTo(output)
                }
            } != null && dest.length() > 0L
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Wandelt Photo-Picker- oder DocumentsProvider-URIs in echte MediaStore-URIs um,
     * damit MediaStore.setRequireOriginal(...) die unveraenderte Datei inkl. GPS-EXIF liefert.
     */
    private fun resolveToMediaStoreImageUri(uri: Uri): Uri? {
        val mime = contentResolver.getType(uri)
        if (mime != null && !mime.startsWith("image/")) {
            return null
        }

        // 1. Bereits eine direkte MediaStore-URI (kein /picker/-Pfad)
        if (uri.authority == MediaStore.AUTHORITY && uri.path?.contains("/picker") != true) {
            return uri
        }

        // 2. Android Photo Picker URI -> enthaelt meist die echte MediaStore-_ID am Ende
        if (uri.authority == MediaStore.AUTHORITY && uri.path?.contains("/picker") == true) {
            val id = uri.lastPathSegment?.toLongOrNull()
            if (id != null) {
                findMediaStoreImageById(id)?.let { return it }
            }
        }

        // 3. Offizielle API ab Android 10 fuer DocumentsProvider-URIs
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            DocumentsContract.isDocumentUri(this, uri)
        ) {
            try {
                MediaStore.getMediaUri(this, uri)?.let { return it }
            } catch (_: Exception) {
                // Weiter zum Fallback
            }

            // Fallback: "image:1000145351" parsen
            try {
                val docId = DocumentsContract.getDocumentId(uri)
                val parts = docId.split(":")
                if (parts.size == 2 && parts[0] == "image") {
                    parts[1].toLongOrNull()?.let { id ->
                        findMediaStoreImageById(id)?.let { return it }
                    }
                }
            } catch (_: Exception) {
                // Weiter zum Fallback
            }
        }

        // 4. Fallback ueber Dateiname + Dateigroesse (inkl. numerischer Picker-IDs wie "1000145351.jpg")
        val (displayName, size) = queryNameAndSize(uri)
        if (!displayName.isNullOrBlank()) {
            val numericStem = displayName.substringBeforeLast('.').toLongOrNull()
            if (numericStem != null) {
                findMediaStoreImageById(numericStem)?.let { return it }
            }
            findMediaStoreImageByNameAndSize(displayName, size)?.let { return it }
        }

        return null
    }

    private fun findMediaStoreImageById(id: Long): Uri? {
        val candidate = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
        return try {
            contentResolver.query(
                candidate,
                arrayOf(MediaStore.Images.Media._ID),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) candidate else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun findMediaStoreImageByNameAndSize(displayName: String, size: Long): Uri? {
        val selection = if (size > 0L) {
            "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND ${MediaStore.Images.Media.SIZE} = ?"
        } else {
            "${MediaStore.Images.Media.DISPLAY_NAME} = ?"
        }
        val selectionArgs = if (size > 0L) {
            arrayOf(displayName, size.toString())
        } else {
            arrayOf(displayName)
        }

        return try {
            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Images.Media._ID),
                selection,
                selectionArgs,
                "${MediaStore.Images.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun queryDisplayName(uri: Uri): String? = queryNameAndSize(uri).first

    private fun queryNameAndSize(uri: Uri): Pair<String?, Long> {
        return try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else -1L
                    Pair(name, size)
                } else {
                    Pair(null, -1L)
                }
            } ?: Pair(null, -1L)
        } catch (_: Exception) {
            Pair(null, -1L)
        }
    }

    override fun onDestroy() {
        pendingBlobNonces.clear()
        activeDownloads.values.forEach {
            try {
                it.outputStream.close()
            } catch (_: Exception) {
            }
        }
        activeDownloads.clear()
        ioExecutor.shutdown()
        super.onDestroy()
    }
}
