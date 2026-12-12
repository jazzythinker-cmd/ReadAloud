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
import android.media.AudioAttributes
import android.media.MediaPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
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
    /** Changes whenever a new text/link/file is loaded, so the screen knows to scroll back to the top. */
    var sourceId = 0; private set

    // PDF state: pages are added one by one (OCR can take seconds per page), reading starts at the first.
    var pageCount = 0; private set
    private var pagesLoaded = 0
    private var morePages = false
    private var waitingForPage = false
    private var pendingPage = 0
    private var pdfJob: Job? = null
    val currentPage get() = chunks.getOrNull(index)?.page ?: 0
    private var currentLang = ""
    private val warned = mutableSetOf<String>()

    var rate = 0.95f
        set(v) { field = v; tts?.setSpeechRate(v); prefs().edit().putFloat("rate", v).apply(); cloudAudio.clear() }
    var pitch = 1.0f
        set(v) { field = v; tts?.setPitch(v); prefs().edit().putFloat("pitch", v).apply() }

    // Studio (Google Cloud) voice playback: audio per chunk, fetched ahead so there are no gaps
    private var player: MediaPlayer? = null
    private var playGen = 0
    private val cloudAudio = HashMap<Int, Deferred<File>>()
    private var cloudFailed = false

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

    fun readUrl(ctx: Context, link: String) {
        ArchiveOrg.parseItem(link)?.let { return readArchiveBook(ctx, it) }
        readArticle(ctx, ArchiveOrg.waybackRaw(link) ?: link)
    }

    private fun readArticle(ctx: Context, url: String) = load("Fetching article…") {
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
        val cr = ctx.contentResolver
        val name = displayName(ctx, uri)
        if (isImage(ctx, uri, name)) return readImages(ctx, listOf(uri), name.substringBeforeLast('.'))
        if (cr.getType(uri)?.contains("pdf") == true || name.lowercase().endsWith(".pdf")) {
            val appCtx = ctx.applicationContext
            return readPaged(name.removeSuffix(".pdf").removeSuffix(".PDF"), "Opening PDF…") { PdfText.fromUri(appCtx, uri) }
        }
        load("Opening file…") {
            val body = cr.openInputStream(uri)?.use { it.reader().readText() } ?: throw IllegalStateException("Cannot open file")
            if (body.trimStart().startsWith("<")) ArticleLoader.extract(body) else ArticleLoader.Article(name, body)
        }
    }

    private val IMAGE_EXT = Regex("\\.(jpe?g|png|webp|heic|heif|bmp|gif)$", RegexOption.IGNORE_CASE)

    fun isImage(ctx: Context, uri: Uri, name: String = displayName(ctx, uri)) =
        ctx.contentResolver.getType(uri)?.startsWith("image/") == true || IMAGE_EXT.containsMatchIn(name)

    /** Photos from the camera, gallery or a share: each one is a page, read with OCR. */
    fun readImages(ctx: Context, uris: List<Uri>, name: String = if (uris.size == 1) "Photo" else "${uris.size} photos") {
        if (uris.isEmpty()) return
        val appCtx = ctx.applicationContext
        readPaged(name, "Reading text in the photo…") { ImageText(appCtx, uris) }
    }

    private fun displayName(ctx: Context, uri: Uri): String = try {
        ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (e: Exception) { null } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "File"

    /** An archive.org book: its OCR text page by page, or its PDF when there is no usable text. */
    private fun readArchiveBook(ctx: Context, item: ArchiveOrg.Item) {
        val appCtx = ctx.applicationContext
        readPaged(item.id, "Opening archive.org book…", item.startPage) { ArchiveBook.open(appCtx, item.id) { t, msg ->
            if (t != null) title = t
            if (msg != null) setStatus(msg)
        } }
    }

    /** Read a document page by page; [startPage] (1-based) jumps there once it is ready. */
    private fun readPaged(name: String, msg: String, startPage: Int = 0, open: suspend () -> PagedText) {
        resetSource()
        state = State.LOADING
        title = name
        pendingPage = startPage.coerceAtLeast(0)
        setStatus(msg)
        pdfJob = scope.launch {
            try {
                val pdf = withContext(Dispatchers.IO) { open() }
                try {
                    pageCount = pdf.pageCount
                    morePages = true
                    notifyChanged()
                    for (i in 0 until pdf.pageCount) {
                        if (pdf.needsOcr(i) && (state == State.LOADING || waitingForPage))
                            setStatus("Recognising text on page ${i + 1} of ${pdf.pageCount}…")
                        val pageText = withContext(Dispatchers.IO) { pdf.page(i) }
                        addPage(i + 1, pageText)
                    }
                } finally {
                    pdf.close() // quick; must also run when a new file cancels this one
                }
                pagesDone()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                morePages = false
                if (chunks.isEmpty()) state = State.IDLE
                setStatus("Couldn't read it: ${e.message ?: e.javaClass.simpleName}")
                toast("Couldn't read it: ${e.message}")
            }
        }
    }

    private fun addPage(page: Int, pageText: String) {
        pagesLoaded = page
        val added = ArticleLoader.chunkPage(pageText, page)
        if (added.isNotEmpty()) {
            chunks = chunks + added
            when {
                pendingPage in 1..page -> { val p = pendingPage; pendingPage = 0; goToPage(p); return }
                state == State.LOADING && pendingPage == 0 -> {
                    state = State.SPEAKING
                    ReaderService.ensureRunning(app)
                    if (ready) speakCurrent()
                }
                waitingForPage && state == State.SPEAKING -> { waitingForPage = false; speakCurrent() }
            }
        }
        notifyChanged()
    }

    private fun pagesDone() {
        morePages = false
        if (chunks.isEmpty()) {
            state = State.IDLE
            setStatus("No readable text found")
            toast("No readable text found")
        } else if (state == State.LOADING) {
            // The linked page had no text after it: start from the beginning instead
            pendingPage = 0
            seekTo(0)
        } else if (waitingForPage) {
            waitingForPage = false
            finish()
        } else notifyChanged()
    }

    /** Jump to a PDF page (1-based). Returns a message for the user, or null when it jumped. */
    fun goToPage(p: Int): String? {
        if (pageCount == 0) return "Page numbers are only available for PDFs"
        if (p !in 1..pageCount) return "Choose a page from 1 to $pageCount"
        val i = chunks.indexOfFirst { it.page >= p }
        return when {
            i >= 0 && pagesLoaded >= p -> { seekTo(i); null }
            morePages -> {
                pendingPage = p
                setStatus("Page $p is still being prepared. Reading will jump there when it's ready.")
                "Page $p is still being prepared. Reading will jump there when it's ready."
            }
            else -> "No readable text on page $p or after it"
        }
    }

    /** Forget the previous text/PDF before loading a new one. */
    private fun resetSource() {
        stopSpeech()
        pdfJob?.cancel()
        pdfJob = null
        pageCount = 0
        pagesLoaded = 0
        morePages = false
        waitingForPage = false
        pendingPage = 0
        chunks = emptyList()
        index = 0
        sourceId++
        cloudAudio.clear()
        File(app.cacheDir, "cloud").listFiles()?.forEach { it.delete() }
    }

    private fun load(msg: String, block: suspend () -> ArticleLoader.Article) {
        resetSource()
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
        resetSource()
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

    /** Silence before chunk [i], like a person breathing between paragraphs and pages (ms). */
    private fun pauseBefore(i: Int): Long {
        val c = chunks.getOrNull(i) ?: return 0
        val prev = chunks.getOrNull(i - 1) ?: return 0
        return when {
            c.page != prev.page -> 900
            c.paraStart -> 550
            else -> 180
        }
    }

    /** Called when studio voice settings change: try it again, with fresh audio. */
    fun voiceSettingsChanged() {
        cloudFailed = false
        cloudAudio.clear()
        currentLang = ""
    }

    private fun stopPlayer() {
        playGen++
        player?.release()
        player = null
    }

    private fun cloudFile(i: Int): Deferred<File> = cloudAudio.getOrPut(i) {
        val c = chunks[i]
        val name = "s${sourceId}_${i}_${(rate * 100).toInt()}.mp3"
        scope.async(Dispatchers.IO) {
            val dir = File(app.cacheDir, "cloud").apply { mkdirs() }
            File(dir, name).also { it.writeBytes(CloudVoice.synthesize(app, c.text, c.lang, rate)) }
        }
    }

    private fun speakCloud(i: Int) {
        tts?.stop()
        stopPlayer()
        val gen = ++playGen
        val current = cloudFile(i)
        for (j in i + 1..minOf(i + 2, chunks.lastIndex)) cloudFile(j) // fetch ahead
        scope.launch {
            val file = try { current.await() } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (gen != playGen || state != State.SPEAKING) return@launch
                cloudFailed = true
                cloudAudio.clear()
                toast("Studio voice unavailable (${e.message}). Using the phone's voice.")
                speakCurrent()
                return@launch
            }
            delay(pauseBefore(i))
            if (gen != playGen || state != State.SPEAKING) return@launch
            try {
                player = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    setDataSource(file.path)
                    setOnCompletionListener { if (gen == playGen) onChunkDone("chunk_$i") }
                    setOnErrorListener { _, _, _ -> if (gen == playGen) onChunkDone("chunk_$i"); true }
                    prepare()
                    start()
                }
            } catch (e: Exception) {
                onChunkDone("chunk_$i")
            }
        }
    }

    private fun speakCurrent() {
        if (index >= chunks.size) {
            if (morePages) { waitingForPage = true; setStatus("Preparing page ${pagesLoaded + 1} of $pageCount…") }
            else finish()
            return
        }
        waitingForPage = false
        setStatus(if (pageCount > 0) "Reading page ${chunks[index].page} of $pageCount: $title" else "Reading: $title")
        if (!cloudFailed && CloudVoice.enabled(app)) return speakCloud(index)
        stopPlayer()
        val t = tts ?: return
        val id = "chunk_$index"
        useLanguage(chunks[index].lang)
        val pause = pauseBefore(index)
        if (pause > 0) {
            t.playSilentUtterance(pause, TextToSpeech.QUEUE_FLUSH, "pause_$index")
            t.speak(chunks[index].text, TextToSpeech.QUEUE_ADD, Bundle(), id)
        } else t.speak(chunks[index].text, TextToSpeech.QUEUE_FLUSH, Bundle(), id)
    }

    private fun onChunkDone(id: String?) {
        if (state != State.SPEAKING || id != "chunk_$index") return
        index++
        when {
            index < chunks.size -> speakCurrent()
            morePages -> { waitingForPage = true; setStatus("Preparing page ${pagesLoaded + 1} of $pageCount…") }
            else -> finish()
        }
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
        stopPlayer()
        setStatus(if (pageCount > 0) "Paused on page $currentPage" else "Paused")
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
        waitingForPage = false
        val wasSpeaking = state == State.SPEAKING
        state = State.IDLE // set first so onDone from tts.stop() doesn't advance
        if (wasSpeaking) tts?.stop()
        stopPlayer()
    }

    private fun setStatus(s: String) { status = s; notifyChanged() }

    private fun toast(msg: String) = main.post { Toast.makeText(app, msg, Toast.LENGTH_LONG).show() }
}
