package de.reisefaden.webview

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val APP_URL = "https://reisefaden.vercel.app/"
        private const val EXTRA_PICK_IMAGES_LOCATION =
            "android.provider.extra.PICK_IMAGES_REQUEST_LOCATION_METADATA_ACCESS"
    }

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingChooserParams: WebChromeClient.FileChooserParams? = null
    private var pendingGeoOrigin: String? = null
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null

    private val ioExecutor = Executors.newSingleThreadExecutor()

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

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        configureWebView()
        setupBackNavigation()
        requestMediaPermissionsIfNeeded(launchPickerAfter = false)

        if (savedInstanceState == null) {
            webView.loadUrl(APP_URL)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        WebView.setWebContentsDebuggingEnabled(true)

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            loadWithOverviewMode = true
            useWideViewPort = true
        }

        val appHost = Uri.parse(APP_URL).host

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false

                if (scheme == "http" || scheme == "https") {
                    if (uri.host == appHost) {
                        return false
                    }
                    // Externe Links im System-Browser oeffnen
                    return try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                        true
                    } catch (_: Exception) {
                        false
                    }
                }

                // mailto:, tel:, geo: etc. an das System weitergeben
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Exception) {
                    true
                }
            }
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
        ioExecutor.shutdown()
        super.onDestroy()
    }
}
