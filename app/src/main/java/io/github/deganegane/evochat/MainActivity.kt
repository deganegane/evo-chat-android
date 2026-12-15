package io.github.deganegane.evochat

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.MediaStore
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.WindowManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.CookieManager
import androidx.core.content.FileProvider
import java.net.HttpURLConnection
import java.net.URL
import android.webkit.ValueCallback
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.util.Locale

class MainActivity : Activity() {

    companion object {
        @Volatile var inForeground = false
        const val ACTION_ASK = "io.github.deganegane.evochat.ASK"
        const val ACTION_VOICE = "io.github.deganegane.evochat.VOICE"
        private const val REQ_VOICE = 11
        private const val REQ_FILE = 12
        private const val LOCK_AFTER_MS = 60_000L
    }

    private lateinit var web: WebView
    private lateinit var lockView: View
    private var pageReady = false
    private var pendingText: String? = null
    private var pendingSend = false
    private var pendingVoice = false
    private var locked = false
    private var authInProgress = false
    private var stoppedAt = 0L
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsQueue: String? = null
    private val ttsPending = ArrayList<(TextToSpeech) -> Unit>()
    private var recognizer: SpeechRecognizer? = null
    private var sayCount = 0
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private val base get() = Prefs.server(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Ako se aplikacija srusila, pri sljedecem pokretanju pokazi gresku umjesto ponovnog rusenja.
        val crashFile = File(filesDir, "crash.txt")
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { crashFile.writeText(android.util.Log.getStackTraceString(e)) } catch (_: Exception) {}
            prev?.uncaughtException(t, e)
        }
        if (crashFile.exists()) {
            val trace = try { crashFile.readText() } catch (_: Exception) { "" }
            crashFile.delete()
            if (trace.isNotBlank()) { showCrash(trace); return }
        }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0E0F0E")) }
        web = WebView(this)
        root.addView(web, FrameLayout.LayoutParams(-1, -1))
        lockView = buildLockView()
        root.addView(lockView, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)

        // Rubovi: sadrzaj ne ide ispod statusne trake, navigacije i tipkovnice
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsets.CONSUMED
        }

        CookieManager.getInstance().apply { setAcceptCookie(true); setAcceptThirdPartyCookies(web, true) }
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            userAgentString = "$userAgentString EvoAndroid/1"
        }
        web.setBackgroundColor(Color.parseColor("#0E0F0E"))
        web.addJavascriptInterface(Bridge(), "EvoAndroid")
        web.setDownloadListener { url, _, _, mime, _ ->
            if (url.startsWith("http")) Bridge().saveUrl(url, Uri.parse(url).lastPathSegment ?: "evo", mime ?: "application/octet-stream")
        }
        web.webChromeClient = object : WebChromeClient() {
            // <input type="file"> u web aplikaciji (dodavanje slika)
            override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = cb
                val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                }
                return try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(Intent.createChooser(pick, "Odaberi sliku"), REQ_FILE); true
                } catch (_: ActivityNotFoundException) { fileCallback = null; false }
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                val u = req.url
                val host = Uri.parse(base).host
                if (u.host == host || u.scheme == "about" || u.scheme == "data") return false
                // linkovi na izvore i ostale stranice otvaraju se u pregledniku
                try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: Exception) {}
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                pageReady = url.startsWith(base)
                deliverPending()
            }

            override fun onReceivedError(view: WebView, req: WebResourceRequest, err: WebResourceError) {
                if (req.isForMainFrame) showOffline(err.description?.toString() ?: "")
            }
        }

        if (savedInstanceState != null) web.restoreState(savedInstanceState) else web.loadUrl(base)
        locked = Prefs.lockEnabled(this) && canAuth()
        lockView.visibility = if (locked) View.VISIBLE else View.GONE

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        InboxJob.schedule(this)
        handleIntent(intent)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startListening()
            else js("evoNative.heardError()")
        }
    }

    private fun js(code: String) = runOnUiThread { web.evaluateJavascript("window.evoNative && $code", null) }

    // ---------------- razgovor uzivo: prepoznavanje govora bez dijaloga ----------------
    private fun startListening() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { js("evoNative.heardError()"); return }
        val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also { rec ->
            recognizer = rec
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onResults(b: Bundle) {
                    val t = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                    if (t.isBlank()) js("evoNative.heardError()") else js("evoNative.heard(${JSONObject.quote(t)})")
                }
                override fun onPartialResults(b: Bundle) {
                    val t = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
                    js("evoNative.heardPartial(${JSONObject.quote(t)})")
                }
                override fun onError(error: Int) { js("evoNative.heardError()") }
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
        r.cancel()
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hr-HR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        })
    }

    private var crashShown = false

    private fun showCrash(trace: String) {
        crashShown = true
        val d = resources.displayMetrics.density
        val pad = (20 * d).toInt()
        setContentView(android.widget.ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0E0F0E"))
            setPadding(pad, pad * 3, pad, pad)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(context).apply {
                    text = "EVO se prošli put srušio"; setTextColor(Color.parseColor("#ECEFE9")); textSize = 20f
                    typeface = Typeface.DEFAULT_BOLD
                })
                addView(TextView(context).apply {
                    text = "Pošalji sliku ovog zaslona pa dodirni Nastavi."; setTextColor(Color.parseColor("#8C938A"))
                    setPadding(0, pad / 2, 0, pad / 2)
                })
                addView(Button(context).apply { text = "Nastavi"; setOnClickListener { recreate() } })
                addView(TextView(context).apply {
                    text = trace.take(3000); setTextColor(Color.parseColor("#FF7B72")); textSize = 11f
                    typeface = Typeface.MONOSPACE; setTextIsSelectable(true); setPadding(0, pad / 2, 0, 0)
                })
            })
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (!crashShown) web.saveState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (crashShown) return
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        if (crashShown) return
        inForeground = true
        GenService.clearDoneNotifications(this)
        if (Prefs.lockEnabled(this) && canAuth() && stoppedAt > 0 &&
            SystemClock.elapsedRealtime() - stoppedAt > LOCK_AFTER_MS) {
            locked = true
            lockView.visibility = View.VISIBLE
        }
        if (locked) authenticate()
    }

    override fun onStop() {
        super.onStop()
        inForeground = false
        stoppedAt = SystemClock.elapsedRealtime()
    }

    override fun onDestroy() {
        tts?.shutdown()
        recognizer?.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (crashShown) { finish(); return }
        if (web.canGoBack()) web.goBack() else moveTaskToBack(true)
    }

    // ---------------- namjere: dijeljenje, asistent, widget ----------------
    private fun handleIntent(i: Intent?) {
        when (i?.action) {
            Intent.ACTION_SEND -> {
                val txt = listOfNotNull(i.getStringExtra(Intent.EXTRA_SUBJECT), i.getStringExtra(Intent.EXTRA_TEXT))
                    .distinct().joinToString("\n")
                if (txt.isNotBlank()) { pendingText = "$txt\n\n"; pendingSend = false }
            }
            Intent.ACTION_ASSIST, Intent.ACTION_VOICE_COMMAND, ACTION_VOICE -> pendingVoice = true
            ACTION_ASK -> { pendingText = ""; pendingSend = false }
        }
        i?.action = null
        deliverPending()
    }

    private fun deliverPending() {
        if (locked) return
        if (pendingVoice) { pendingVoice = false; startVoice(); return }
        val t = pendingText ?: return
        if (!pageReady) return
        pendingText = null
        web.evaluateJavascript("window.evoNative && evoNative.prefill(${JSONObject.quote(t)}, $pendingSend)", null)
    }

    private fun startVoice() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hr-HR")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Pitaj EVO")
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_VOICE)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Prepoznavanje govora nije dostupno", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE) {
            val uris = if (resultCode != RESULT_OK || data == null) null else {
                val clip = data.clipData
                if (clip != null) Array(clip.itemCount) { clip.getItemAt(it).uri }
                else data.data?.let { arrayOf(it) }
            }
            fileCallback?.onReceiveValue(uris)
            fileCallback = null
            return
        }
        if (requestCode == REQ_VOICE && resultCode == RESULT_OK) {
            val text = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!text.isNullOrBlank()) { pendingText = text; pendingSend = true; deliverPending() }
        }
    }

    // ---------------- zakljucavanje otiskom ----------------
    private fun canAuth(): Boolean {
        val bm = getSystemService(BiometricManager::class.java) ?: return false
        return bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS
    }

    private fun authenticate() {
        if (authInProgress) return
        if (!canAuth()) { unlock(); return }
        authInProgress = true
        BiometricPrompt.Builder(this)
            .setTitle("EVO Chat")
            .setSubtitle("Otključaj za nastavak")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            .build()
            .authenticate(CancellationSignal(), mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    authInProgress = false; unlock()
                }
                override fun onAuthenticationError(code: Int, msg: CharSequence) { authInProgress = false }
            })
    }

    private fun unlock() {
        locked = false
        lockView.visibility = View.GONE
        deliverPending()
    }

    private fun buildLockView(): View {
        val d = resources.displayMetrics.density
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0E0F0E"))
            isClickable = true
            addView(ImageView(context).apply { setImageResource(R.drawable.ic_logo) },
                LinearLayout.LayoutParams((64 * d).toInt(), (64 * d).toInt()))
            addView(TextView(context).apply {
                text = "EVO Chat je zaključan"; setTextColor(Color.parseColor("#ECEFE9")); textSize = 18f
                typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; setPadding(0, (18 * d).toInt(), 0, (18 * d).toInt())
            })
            addView(Button(context).apply {
                text = "Otključaj"; setOnClickListener { authenticate() }
            })
        }
    }

    // ---------------- bez veze ----------------
    private fun showOffline(reason: String) {
        pageReady = false
        val html = """
            <html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <style>body{margin:0;background:#0e0f0e;color:#ecefe9;font:16px system-ui,sans-serif;display:grid;place-items:center;height:100vh;padding:24px;box-sizing:border-box;text-align:center}
            p{color:#8c938a;font-size:14px}input{width:100%;padding:12px;border-radius:12px;border:1px solid #2a2e2a;background:#171917;color:#ecefe9;font:inherit;box-sizing:border-box;margin-top:18px}
            button{width:100%;margin-top:10px;padding:13px;border:0;border-radius:12px;background:#5eead4;color:#0e0f0e;font:600 16px system-ui}
            .s{background:#171917;color:#ecefe9;border:1px solid #2a2e2a;font-weight:400}</style></head>
            <body><div style="max-width:340px;width:100%"><h2>Nema veze s EVO-om</h2>
            <p>Provjeri je li EVO upaljen i ima li mobitel internet.<br><small>${reason.replace("<", "")}</small></p>
            <button onclick="location.href='${base}'">Pokušaj ponovno</button>
            <input id="u" value="${base}"><button class="s" onclick="EvoAndroid.setServer(document.getElementById('u').value)">Spremi adresu</button>
            </div></body></html>""".trimIndent()
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    // ---------------- citanje naglas ----------------
    private fun withTts(block: (TextToSpeech) -> Unit) {
        val t = tts
        if (t != null && ttsReady) { block(t); return }
        ttsPending.add(block)
        if (t != null) return
        tts = TextToSpeech(this) { st ->
            ttsReady = st == TextToSpeech.SUCCESS
            if (ttsReady) {
                val hr = Locale.forLanguageTag("hr-HR")
                if (tts!!.isLanguageAvailable(hr) >= TextToSpeech.LANG_AVAILABLE) tts!!.language = hr
                tts!!.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    private fun ended(id: String) {
                        if (id.startsWith("live")) js("evoNative.said()") else if (id == "end") jsSpeakEnded()
                    }
                    override fun onStart(id: String) {}
                    override fun onDone(id: String) = ended(id)
                    @Deprecated("Deprecated in Java") override fun onError(id: String) = ended(id)
                    override fun onStop(id: String, interrupted: Boolean) { if (!id.startsWith("live")) jsSpeakEnded() }
                })
                val p = ArrayList(ttsPending); ttsPending.clear()
                p.forEach { it(tts!!) }
            } else { ttsPending.clear(); jsSpeakEnded(); js("evoNative.said()") }
        }
    }

    private fun speakText(text: String) = withTts { t ->
        val max = TextToSpeech.getMaxSpeechInputLength() - 100
        val parts = text.chunked(max)
        parts.forEachIndexed { i, p ->
            t.speak(p, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null,
                if (i == parts.lastIndex) "end" else "p$i")
        }
    }

    private fun sayQueued(text: String) = withTts { t ->
        t.speak(text.take(TextToSpeech.getMaxSpeechInputLength() - 100), TextToSpeech.QUEUE_ADD, null, "live${sayCount++}")
    }

    private fun jsSpeakEnded() = runOnUiThread { web.evaluateJavascript("window.evoNative && evoNative.speakEnded()", null) }

    // ---------------- most prema web aplikaciji ----------------
    /** Preuzmi datoteku s EVO servera s istim kolacicima kao WebView (prijava). */
    private fun fetchBytes(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        CookieManager.getInstance().getCookie(url)?.let { c.setRequestProperty("Cookie", it) }
        c.connectTimeout = 15000; c.readTimeout = 120000
        try {
            if (c.responseCode !in 200..299) throw Exception("HTTP ${c.responseCode}")
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }

    inner class Bridge {
        @JavascriptInterface fun copy(text: String) = runOnUiThread {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("EVO", text))
        }

        @JavascriptInterface fun share(text: String) = runOnUiThread {
            val i = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }
            startActivity(Intent.createChooser(i, "Podijeli"))
        }

        @JavascriptInterface fun saveFile(name: String, mime: String, content: String) {
            try {
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "Download/EVO")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw Exception("ne mogu spremiti")
                contentResolver.openOutputStream(uri)!!.use { it.write(content.toByteArray()) }
                runOnUiThread { Toast.makeText(this@MainActivity, "Spremljeno u Preuzimanja/EVO: $name", Toast.LENGTH_LONG).show() }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this@MainActivity, "Greška: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }

        /** Slika ili video s EVO-a -> Galerija (Pictures/EVO ili Movies/EVO). */
        @JavascriptInterface fun saveUrl(url: String, name: String, mime: String) {
            Thread {
                try {
                    val data = fetchBytes(url)
                    val video = mime.startsWith("video")
                    val cv = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, mime)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, if (video) "Movies/EVO" else "Pictures/EVO")
                    }
                    val col = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    val uri = contentResolver.insert(col, cv) ?: throw Exception("ne mogu spremiti")
                    contentResolver.openOutputStream(uri)!!.use { it.write(data) }
                    runOnUiThread { Toast.makeText(this@MainActivity, "Spremljeno u Galeriju (EVO)", Toast.LENGTH_SHORT).show() }
                } catch (e: Exception) {
                    runOnUiThread { Toast.makeText(this@MainActivity, "Preuzimanje nije uspjelo: ${e.message}", Toast.LENGTH_LONG).show() }
                }
            }.start()
        }

        /** Slika ili video s EVO-a -> Android izbornik za dijeljenje (Instagram, WhatsApp...). */
        @JavascriptInterface fun shareUrl(url: String, name: String, mime: String, text: String) {
            Thread {
                try {
                    val dir = File(cacheDir, "share").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                    val f = File(dir, name)
                    f.writeBytes(fetchBytes(url))
                    val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.files", f)
                    val i = Intent(Intent.ACTION_SEND).apply {
                        type = mime
                        putExtra(Intent.EXTRA_STREAM, uri)
                        if (text.isNotBlank()) putExtra(Intent.EXTRA_TEXT, text)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    runOnUiThread { startActivity(Intent.createChooser(i, "Podijeli")) }
                } catch (e: Exception) {
                    runOnUiThread { Toast.makeText(this@MainActivity, "Dijeljenje nije uspjelo: ${e.message}", Toast.LENGTH_LONG).show() }
                }
            }.start()
        }

        @JavascriptInterface fun openHtml(html: String) {
            File(cacheDir, "preview.html").writeText(html)
            runOnUiThread { startActivity(Intent(this@MainActivity, PreviewActivity::class.java)) }
        }

        @JavascriptInterface fun speak(text: String) = runOnUiThread { speakText(text) }
        @JavascriptInterface fun stopSpeaking() = runOnUiThread { tts?.stop() }
        @JavascriptInterface fun voice() = runOnUiThread { startVoice() }
        @JavascriptInterface fun listen() = runOnUiThread { startListening() }
        @JavascriptInterface fun stopListening() = runOnUiThread { recognizer?.cancel() }
        @JavascriptInterface fun say(text: String) = runOnUiThread { sayQueued(text) }
        @JavascriptInterface fun keepAwake(on: Boolean) = runOnUiThread {
            if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        @JavascriptInterface fun jobStarted(id: String, title: String) =
            GenService.start(this@MainActivity, base, id, title)

        @JavascriptInterface fun jobFinished(id: String) = GenService.finish(this@MainActivity, id)

        @JavascriptInterface fun isLockEnabled(): Boolean = Prefs.lockEnabled(this@MainActivity)
        @JavascriptInterface fun setLockEnabled(on: Boolean) = Prefs.setLockEnabled(this@MainActivity, on)

        @JavascriptInterface fun setServer(url: String) = runOnUiThread {
            if (url.startsWith("http")) { Prefs.setServer(this@MainActivity, url); web.loadUrl(Prefs.server(this@MainActivity)) }
        }
    }
}
