package com.dosanjos.familyhomehub

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.exifinterface.media.ExifInterface
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private lateinit var slideshowDir: File
    private lateinit var assetLoader: WebViewAssetLoader

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val ioExecutor = Executors.newCachedThreadPool()

    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var pendingSpeechCallbackId: String? = null
    private var pendingPhotoCallbackId: String? = null

    // 1. Runtime microphone permission (for Voice Sticky Notes)
    private val requestMicPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        pendingWebPermissionRequest?.let { req ->
            if (granted) req.grant(req.resources) else req.deny()
            pendingWebPermissionRequest = null
        }
    }

    // 2. Native Android Photo Picker for <input type="file"> (surfaces Google Photos on Android 12+)
    private val pickMediaForFileInput = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(30)
    ) { uris ->
        fileChooserCallback?.onReceiveValue(uris.toTypedArray())
        fileChooserCallback = null
    }

    // 3. Native Android Photo Picker + offline resized cache for AndroidBridge.pickPhotos()
    private val pickMediaForCache = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(30)
    ) { uris ->
        val cbId = pendingPhotoCallbackId
        pendingPhotoCallbackId = null
        if (uris.isEmpty()) {
            if (cbId != null) dispatchJs("window.__onNativePhotosPicked(${JSONObject.quote(cbId)}, [])")
            return@registerForActivityResult
        }
        ioExecutor.execute {
            val savedUrls = JSONArray()
            for (uri in uris) {
                cacheResizedPhoto(uri)?.let { filename ->
                    savedUrls.put("https://appassets.androidplatform.net/photos/$filename")
                }
            }
            val payload = savedUrls.toString()
            runOnUiThread {
                if (cbId != null) {
                    dispatchJs("window.__onNativePhotosPicked(${JSONObject.quote(cbId)}, $payload)")
                } else {
                    dispatchJs("window.dispatchEvent(new CustomEvent('native-photos-picked', { detail: $payload }))")
                }
            }
        }
    }

    // 4. Native Android Speech-to-Text for the "We Need" grocery list
    private val speechRecognizerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cbId = pendingSpeechCallbackId
        pendingSpeechCallbackId = null
        val spoken = if (result.resultCode == RESULT_OK) {
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
        } else {
            ""
        }
        if (cbId != null) {
            dispatchJs("window.__onNativeSttResult(${JSONObject.quote(cbId)}, ${JSONObject.quote(spoken)})")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Keep the Tab S6 awake; AMOLED Night Mode protects the panel overnight
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveKioskMode()

        // Local internal directory for resized offline slideshow photos
        slideshowDir = File(filesDir, "slideshow").apply { mkdirs() }

        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/photos/", WebViewAssetLoader.InternalStoragePathHandler(this, slideshowDir))
            .build()

        initOfflineTts()

        webView = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            overScrollMode = WebView.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = false
                allowContentAccess = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                cacheMode = WebSettings.LOAD_DEFAULT
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
            }

            addJavascriptInterface(AndroidBridge(), "AndroidBridge")

            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    return assetLoader.shouldInterceptRequest(request.url)
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    super.onPageFinished(view, url)
                    injectNativeShim()
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    val wantsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                    if (!wantsAudio) {
                        request.deny()
                        return
                    }
                    val hasMic = ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED

                    if (hasMic) {
                        runOnUiThread { request.grant(request.resources) }
                    } else {
                        pendingWebPermissionRequest = request
                        requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }

                override fun onShowFileChooser(
                    webView: WebView,
                    filePathCallback: ValueCallback<Array<Uri>>,
                    fileChooserParams: FileChooserParams
                ): Boolean {
                    fileChooserCallback?.onReceiveValue(null)
                    fileChooserCallback = filePathCallback
                    return try {
                        pickMediaForFileInput.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                        true
                    } catch (_: Exception) {
                        fileChooserCallback = null
                        false
                    }
                }
            }
        }

        setContentView(webView)
        WebView.setWebContentsDebuggingEnabled(true)

        // Prevent accidental hardware/gesture Back exits out of the wall kiosk
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                }
            }
        })

        // Pre-request microphone once so Voice Sticky Notes work smoothly on first tap
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestMicPermission.launch(Manifest.permission.RECORD_AUDIO)
        }

        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveKioskMode()
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun applyImmersiveKioskMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun initOfflineTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.US
                tts?.setSpeechRate(0.95f)
                tts?.setPitch(1.02f)
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        utteranceId?.let { id ->
                            runOnUiThread {
                                dispatchJs("window.__onNativeTtsStart(${JSONObject.quote(id)})")
                            }
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        utteranceId?.let { id ->
                            runOnUiThread {
                                dispatchJs("window.__onNativeTtsDone(${JSONObject.quote(id)})")
                            }
                        }
                    }

                    @Deprecated("Required override for older APIs")
                    override fun onError(utteranceId: String?) {
                        utteranceId?.let { id ->
                            runOnUiThread {
                                dispatchJs("window.__onNativeTtsDone(${JSONObject.quote(id)})")
                            }
                        }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        utteranceId?.let { id ->
                            runOnUiThread {
                                dispatchJs("window.__onNativeTtsDone(${JSONObject.quote(id)})")
                            }
                        }
                    }
                })
                ttsReady = true
            }
        }
    }

    private fun cacheResizedPhoto(uri: Uri): String? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            // Target Tab S6 2560x1600 resolution cleanly without wasting RAM
            var sampleSize = 1
            val maxDim = 2560
            while (bounds.outWidth / sampleSize > maxDim * 2 || bounds.outHeight / sampleSize > maxDim * 2) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return null

            val rotation = contentResolver.openInputStream(uri)?.use { stream ->
                when (ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f

            val rotated = if (rotation != 0f) {
                val m = Matrix().apply { postRotate(rotation) }
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            } else {
                decoded
            }

            val scale = minOf(1f, maxDim.toFloat() / maxOf(rotated.width, rotated.height))
            val finalBmp = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    rotated,
                    (rotated.width * scale).toInt(),
                    (rotated.height * scale).toInt(),
                    true
                ).also { if (it !== rotated) rotated.recycle() }
            } else {
                rotated
            }

            val filename = "photo_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.jpg"
            val outFile = File(slideshowDir, filename)
            FileOutputStream(outFile).use { fos ->
                finalBmp.compress(Bitmap.CompressFormat.JPEG, 88, fos)
            }
            finalBmp.recycle()
            filename
        } catch (_: Exception) {
            null
        }
    }

    private fun dispatchJs(script: String) {
        if (::webView.isInitialized) {
            webView.evaluateJavascript(script, null)
        }
    }

    /**
     * Automatically wires the v2.4 web prototype to Android's native TTS,
     * CORS-free HTTP fetcher (.ics & school menus), and native Speech-to-Text
     * without requiring manual edits to index.html.
     */
    private fun injectNativeShim() {
        val shim = """
            (function() {
              if (window.__FHH_NATIVE_SHIM__) return;
              window.__FHH_NATIVE_SHIM__ = true;

              // 1. Offline Android TTS bridge (also hooks window.speechSynthesis)
              const ttsMap = new Map();
              let ttsSeq = 0;
              window.__onNativeTtsStart = function(id) {
                const u = ttsMap.get(id);
                if (u && typeof u.onstart === 'function') u.onstart();
              };
              window.__onNativeTtsDone = function(id) {
                const u = ttsMap.get(id);
                ttsMap.delete(id);
                if (u && typeof u.onend === 'function') u.onend();
              };
              if (window.speechSynthesis && window.AndroidBridge) {
                window.speechSynthesis.speak = function(utterance) {
                  const text = (typeof utterance === 'string') ? utterance : (utterance && utterance.text) || '';
                  if (!text.trim()) return;
                  const id = 'utt_' + (++ttsSeq);
                  if (utterance && typeof utterance === 'object') ttsMap.set(id, utterance);
                  window.AndroidBridge.speakWithId(text, id);
                };
                window.speechSynthesis.cancel = function() {
                  ttsMap.clear();
                  window.AndroidBridge.stopSpeak();
                };
              }

              // 2. CORS-free fetch fallback for Apple/Google .ics feeds & SchoolCafe
              const fetchResolvers = new Map();
              let fetchSeq = 0;
              window.__onNativeFetchResult = function(id, ok, status, body, err) {
                const entry = fetchResolvers.get(id);
                fetchResolvers.delete(id);
                if (!entry) return;
                if (!ok && err) {
                  entry.reject(new Error(err));
                } else {
                  entry.resolve(new Response(body || '', { status: status || 200 }));
                }
              };
              const origFetch = window.fetch.bind(window);
              window.fetch = function(input, init) {
                const url = (typeof input === 'string') ? input : (input && input.url) || '';
                const isWebcal = /^webcal:\/\//i.test(url);
                const isNativeLocal = url.startsWith('https://appassets.androidplatform.net/');
                if (isNativeLocal) return origFetch(input, init);
                const nativeFallback = function() {
                  return new Promise(function(resolve, reject) {
                    const id = 'req_' + (++fetchSeq);
                    fetchResolvers.set(id, { resolve, reject });
                    window.AndroidBridge.fetchUrl(url, id);
                  });
                };
                if (isWebcal) return nativeFallback();
                return origFetch(input, init).catch(function() {
                  return nativeFallback();
                });
              };

              // 3. Native Speech-to-Text polyfill for WebView ("We Need" mic button)
              const sttCallbacks = new Map();
              let sttSeq = 0;
              window.__onNativeSttResult = function(id, text) {
                const fn = sttCallbacks.get(id);
                sttCallbacks.delete(id);
                if (fn) fn(text);
              };
              if (!window.SpeechRecognition && !window.webkitSpeechRecognition && window.AndroidBridge) {
                window.SpeechRecognition = function() {
                  this.lang = 'en-US';
                  this.onresult = null;
                  this.onerror = null;
                  this.onend = null;
                  this.start = function() {
                    const self = this;
                    const id = 'stt_' + (++sttSeq);
                    sttCallbacks.set(id, function(transcript) {
                      if (transcript && typeof self.onresult === 'function') {
                        self.onresult({ results: [[{ transcript: transcript }]] });
                      } else if (!transcript && typeof self.onerror === 'function') {
                        self.onerror({ error: 'no-speech' });
                      }
                      if (typeof self.onend === 'function') self.onend();
                    });
                    window.AndroidBridge.startSpeechToText(id);
                  };
                  this.stop = function() {};
                };
                window.webkitSpeechRecognition = window.SpeechRecognition;
              }
            })();
        """.trimIndent()
        dispatchJs(shim)
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun speak(text: String) {
            speakWithId(text, "direct_${System.currentTimeMillis()}")
        }

        @JavascriptInterface
        fun speakWithId(text: String, utteranceId: String) {
            runOnUiThread {
                if (!ttsReady || tts == null) {
                    dispatchJs("window.__onNativeTtsDone(${JSONObject.quote(utteranceId)})")
                    return@runOnUiThread
                }
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            }
        }

        @JavascriptInterface
        fun stopSpeak() {
            runOnUiThread { tts?.stop() }
        }

        @JavascriptInterface
        fun fetchUrl(rawUrl: String, requestId: String) {
            ioExecutor.execute {
                val normalizedUrl = rawUrl.trim().replaceFirst(Regex("^webcal://", RegexOption.IGNORE_CASE), "https://")
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(normalizedUrl).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 12_000
                        readTimeout = 15_000
                        instanceFollowRedirects = true
                        setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12; SM-T860) FamilyHomeHub/2.4")
                        setRequestProperty("Accept", "text/calendar, application/json, text/plain, */*")
                    }
                    val status = conn.responseCode
                    val stream = if (status in 200..399) conn.inputStream else conn.errorStream
                    val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    val ok = status in 200..299
                    runOnUiThread {
                        dispatchJs(
                            "window.__onNativeFetchResult(${JSONObject.quote(requestId)}, $ok, $status, ${JSONObject.quote(body)}, '')"
                        )
                    }
                } catch (e: Exception) {
                    val msg = e.message ?: "Network error"
                    runOnUiThread {
                        dispatchJs(
                            "window.__onNativeFetchResult(${JSONObject.quote(requestId)}, false, 0, '', ${JSONObject.quote(msg)})"
                        )
                    }
                } finally {
                    conn?.disconnect()
                }
            }
        }

        @JavascriptInterface
        fun startSpeechToText(callbackId: String) {
            runOnUiThread {
                pendingSpeechCallbackId = callbackId
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.US.toLanguageTag())
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Say what we need...")
                }
                try {
                    speechRecognizerLauncher.launch(intent)
                } catch (_: Exception) {
                    pendingSpeechCallbackId = null
                    dispatchJs("window.__onNativeSttResult(${JSONObject.quote(callbackId)}, '')")
                }
            }
        }

        @JavascriptInterface
        fun pickPhotos(callbackId: String) {
            runOnUiThread {
                pendingPhotoCallbackId = callbackId
                try {
                    pickMediaForCache.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                } catch (_: Exception) {
                    pendingPhotoCallbackId = null
                    dispatchJs("window.__onNativePhotosPicked(${JSONObject.quote(callbackId)}, [])")
                }
            }
        }

        @JavascriptInterface
        fun listPhotos(): String {
            val arr = JSONArray()
            slideshowDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".jpg", ignoreCase = true) }
                ?.sortedByDescending { it.lastModified() }
                ?.forEach { file ->
                    arr.put("https://appassets.androidplatform.net/photos/${file.name}")
                }
            return arr.toString()
        }

        @JavascriptInterface
        fun deletePhoto(filenameOrUrl: String): Boolean {
            val safeName = filenameOrUrl.substringAfterLast('/')
            if (safeName.contains("..") || safeName.isBlank()) return false
            return File(slideshowDir, safeName).delete()
        }

        /**
         * Pass 0.01f for ultra-dim AMOLED Night Mode, or -1f to restore system brightness.
         */
        @JavascriptInterface
        fun setBrightness(level: Float) {
            runOnUiThread {
                val lp = window.attributes
                lp.screenBrightness = if (level < 0f) {
                    WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                } else {
                    level.coerceIn(0.01f, 1.0f)
                }
                window.attributes = lp
            }
        }
    }
}
