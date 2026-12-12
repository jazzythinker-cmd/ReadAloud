package com.readaloud.readaloud

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume

/**
 * One shared TTS engine for the app screen, the floating bubble and the notification.
 * Speaks text in sentence chunks so long articles work and pause/resume continue where they left off.
 */
object Reader {

    enum class State { IDLE, LOADING, SPEAKING, PAUSED }

    private const val PREFS = "readaloud"
    private const val GOOGLE_TTS = "com.google.android.tts"

    private lateinit var app: Context
    private var tts: TextToSpeech? = null
    private var ready = false
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    var state = State.IDLE; private set
    var title = ""; private set
    var text = ""; private set
    var status = "Starting voice engine…"; private set
    var chunks: List<ArticleLoader.Chunk> = emptyList(); private set
    var index = 0; private set
    private var currentLang = ""
    private val warned = mutableSetOf<String>()

    var rate = 0.95f
        set(v) { field = v; tts?.setSpeechRate(v); prefs().edit().putFloat("rate", v).apply() }
    var pitch = 1.0f
        set(v) { field = v; tts?.setPitch(v); prefs().edit().putFloat("pitch", v).apply() }

    private val listeners = mutableSetOf<() -> Unit>()
    fun addListener(l: () -> Unit) { listeners += l; l() }
    fun removeListener(l: () -> Unit) { listeners -= l }
    private fun notifyChanged() = main.post { listeners.toList().forEach { it() } }

    private fun prefs() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun init(context: Context) {
        if (tts != null) return
        app = context.applicationContext
        rate = prefs().getFloat("rate", 0.95f)
        pitch = prefs().getFloat("pitch", 1.0f)
        // Google's engine has the most natural en-IN voices; Android falls back to the default engine if absent.
        tts = TextToSpeech(app, { st ->
            ready = st == TextToSpeech.SUCCESS
            if (ready) applyVoice() else setStatus("Voice engine failed to start. Install 'Speech Services by Google'.")
            if (ready && state == State.SPEAKING) speakCurrent()
            notifyChanged()
        }, GOOGLE_TTS)
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { main.post { onChunkDone(id) } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { main.post { onChunkDone(id) } }
            override fun onError(id: String?, errorCode: Int) { main.post { onChunkDone(id) } }
        })
    }

    // ---------- Voices ----------

    val LANGUAGES = linkedMapOf("en" to "English", "hi" to "हिन्दी Hindi", "bn" to "বাংলা Bengali")

    /** Installed voices for one language ("en", "hi", "bn"), Indian accents first, most natural first. */
    fun voicesFor(lang: String): List<Voice> {
        val all = try { tts?.voices.orEmpty() } catch (e: Exception) { emptySet() }
        return all.filter {
            it.locale.language == lang && !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) &&
                (lang != "en" || it.locale.country == "IN")
        }.sortedWith(
            compareByDescending<Voice> { it.locale.country == "IN" }
                .thenByDescending { it.quality }
                .thenByDescending { it.isNetworkConnectionRequired } // Google's network voices sound the most human
                .thenBy { it.name }
        )
    }

    fun savedVoiceName(lang: String): String? = prefs().getString("voice_$lang", null)

    private fun voiceFor(lang: String): Voice? {
        val voices = voicesFor(lang)
        return voices.firstOrNull { it.name == savedVoiceName(lang) } ?: voices.firstOrNull()
    }

    fun selectVoice(lang: String, name: String) {
        prefs().edit().putString("voice_$lang", name).apply()
        currentLang = "" // re-apply on the next chunk
    }

    private fun applyVoice() {
        currentLang = ""
        setStatus(if (voiceFor("en") != null) "Ready" else "Indian English voice not installed. Open Settings → Download voices.")
        tts?.setSpeechRate(rate)
        tts?.setPitch(pitch)
    }

    /** Switch voice when the language changes between chunks. */
    private fun useLanguage(lang: String) {
        if (lang == currentLang) return
        val t = tts ?: return
        currentLang = lang
        val v = voiceFor(lang)
        if (v != null) t.voice = v
        else {
            val r = t.setLanguage(Locale(lang, "IN"))
            if ((r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) && warned.add(lang))
                toast("${LANGUAGES[lang]} voice not installed. Open Settings → Download voices.")
        }
        t.setSpeechRate(rate)
        t.setPitch(pitch)
    }

    fun openVoiceInstaller(ctx: Context) {
        val i = Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).setPackage(GOOGLE_TTS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { ctx.startActivity(i) } catch (e: Exception) {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$GOOGLE_TTS"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    // ---------- Loading ----------

    /** Text from a share, the clipboard, the bubble or text selection. Links are fetched as articles. */
    fun readInput(ctx: Context, raw: String, label: String = "Shared text") {
        val input = raw.trim()
        if (input.isEmpty()) { toast("Nothing to read"); return }
        val url = ArticleLoader.findUrl(input)
        if (url != null && ArticleLoader.isLinkShare(input)) readUrl(ctx, url) else speak(input, label)
    }

    fun readUrl(ctx: Context, url: String) = load("Fetching article…") {
        val fetched = try { ArticleLoader.fetch(url) } catch (e: Exception) { null }
        // JS-heavy or bot-protected sites: render in a real WebView and extract from the result.
        if (fetched == null || fetched.text.length < 300) {
            setStatus("Opening page in browser engine…")
            val html = withContext(Dispatchers.Main) { renderInWebView(ctx, url) }
            val rendered = html?.let { ArticleLoader.extract(it, url) }
            listOfNotNull(fetched, rendered).maxByOrNull { it.text.length }
                ?: throw IllegalStateException("Could not open the link")
        } else fetched
    }

    fun readUri(ctx: Context, uri: Uri) {
        val scheme = uri.scheme?.lowercase()
        if (scheme == "http" || scheme == "https") return readUrl(ctx, uri.toString())
        load("Opening file…") {
            val cr = ctx.contentResolver
            val name = uri.lastPathSegment ?: "File"
            val isPdf = cr.getType(uri)?.contains("pdf") == true || name.lowercase().endsWith(".pdf")
            val body = cr.openInputStream(uri)?.use { input ->
                if (isPdf) {
                    com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(ctx.applicationContext)
                    com.tom_roush.pdfbox.pdmodel.PDDocument.load(input).use { doc ->
                        com.tom_roush.pdfbox.text.PDFTextStripper().getText(doc)
                    }
                } else input.reader().readText()
            } ?: throw IllegalStateException("Cannot open file")
            if (!isPdf && body.trimStart().startsWith("<")) ArticleLoader.extract(body)
            else ArticleLoader.Article(name.substringAfterLast('/'), body)
        }
    }

    private fun load(msg: String, block: suspend () -> ArticleLoader.Article) {
        stopSpeech()
        state = State.LOADING
        setStatus(msg)
        scope.launch {
            try {
                val article = withContext(Dispatchers.IO) { block() }
                if (article.text.isBlank()) throw IllegalStateException("No readable text found")
                speak(article.forSpeech(), article.title)
            } catch (e: Exception) {
                state = State.IDLE
                setStatus("Couldn't load: ${e.message ?: e.javaClass.simpleName}")
                toast("Couldn't load: ${e.message}")
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun renderInWebView(ctx: Context, url: String): String? = withTimeoutOrNull(25_000) {
        suspendCancellableCoroutine { cont ->
            val wv = WebView(ctx.applicationContext)
            wv.settings.javaScriptEnabled = true
            wv.settings.domStorageEnabled = true
            wv.settings.userAgentString = ArticleLoader.USER_AGENT
            var done = false
            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, u: String?) {
                    if (done) return
                    // Give client-side rendering a moment to fill in the article.
                    main.postDelayed({
                        if (done) return@postDelayed
                        done = true
                        view.evaluateJavascript("document.documentElement.outerHTML") { json ->
                            val html = try { org.json.JSONArray("[$json]").getString(0) } catch (e: Exception) { null }
                            view.destroy()
                            if (cont.isActive) cont.resume(html)
                        }
                    }, 2500)
                }
            }
            cont.invokeOnCancellation { main.post { done = true; wv.destroy() } }
            wv.loadUrl(url)
        }
    }

    // ---------- Playback ----------

    fun speak(content: String, label: String) {
        stopSpeech()
        text = ArticleLoader.tidyForSpeech(content)
        title = label
        chunks = ArticleLoader.chunk(text)
        index = 0
        if (chunks.isEmpty()) { state = State.IDLE; setStatus("Nothing to read"); return }
        state = State.SPEAKING
        ReaderService.ensureRunning(app)
        if (ready) speakCurrent() else setStatus("Starting voice engine…")
        notifyChanged()
    }

    private fun speakCurrent() {
        val t = tts ?: return
        if (index >= chunks.size) return finish()
        val id = "chunk_$index"
        useLanguage(chunks[index].lang)
        t.speak(chunks[index].text, TextToSpeech.QUEUE_FLUSH, Bundle(), id)
        setStatus("Reading ${index + 1}/${chunks.size}: $title")
    }

    private fun onChunkDone(id: String?) {
        if (state != State.SPEAKING || id != "chunk_$index") return
        index++
        if (index < chunks.size) speakCurrent() else finish()
    }

    private fun finish() {
        state = State.IDLE
        index = 0
        setStatus("Finished: $title")
    }

    fun pause() {
        if (state != State.SPEAKING) return
        state = State.PAUSED
        tts?.stop()
        setStatus("Paused at ${index + 1}/${chunks.size}")
    }

    fun resume() {
        if (state == State.PAUSED || (state == State.IDLE && chunks.isNotEmpty())) {
            state = State.SPEAKING
            ReaderService.ensureRunning(app)
            speakCurrent()
            notifyChanged()
        }
    }

    fun togglePause() = if (state == State.SPEAKING) pause() else resume()

    fun skip(delta: Int) {
        if (chunks.isEmpty()) return
        index = (index + delta).coerceIn(0, chunks.size - 1)
        if (state == State.SPEAKING) speakCurrent() else notifyChanged()
    }

    /** Jump to a chunk (e.g. tapped in the reader) and start speaking from there. */
    fun seekTo(i: Int) {
        if (i !in chunks.indices) return
        index = i
        state = State.SPEAKING
        ReaderService.ensureRunning(app)
        speakCurrent()
        notifyChanged()
    }

    fun stop() {
        stopSpeech()
        index = 0
        state = State.IDLE
        setStatus("Stopped")
    }

    private fun stopSpeech() {
        val wasSpeaking = state == State.SPEAKING
        state = State.IDLE // set first so onDone from tts.stop() doesn't advance
        if (wasSpeaking) tts?.stop()
    }

    private fun setStatus(s: String) { status = s; notifyChanged() }

    private fun toast(msg: String) = main.post { Toast.makeText(app, msg, Toast.LENGTH_LONG).show() }
}
