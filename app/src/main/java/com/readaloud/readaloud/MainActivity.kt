package com.readaloud.readaloud

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.NestedScrollView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var tvContent: TextView
    private lateinit var tvTitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvProgress: TextView
    private lateinit var tvLang: TextView
    private lateinit var progress: LinearProgressIndicator
    private lateinit var btnPlayPause: MaterialButton
    private lateinit var etInput: TextInputEditText
    private lateinit var scroll: NestedScrollView
    private lateinit var toolbar: MaterialToolbar
    private var shownSource = -1

    private var shownChunks: List<ArticleLoader.Chunk>? = null
    private var chunkRanges: List<IntRange> = emptyList()
    private var highlighted = -1
    private var pendingBubble = false
    private val highlightBg by lazy { BackgroundColorSpan(MaterialColors.getColor(tvContent, com.google.android.material.R.attr.colorTertiaryContainer)) }
    private val highlightFg by lazy { ForegroundColorSpan(MaterialColors.getColor(tvContent, com.google.android.material.R.attr.colorOnTertiaryContainer)) }

    private val listener: () -> Unit = { render() }

    private val openFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) Reader.readUri(this, uri)
    }

    private val pickPhotos = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(20)) { uris ->
        if (uris.isNotEmpty()) Reader.readImages(this, uris)
    }

    private var cameraUri: Uri? = null
    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = cameraUri
        if (ok && uri != null) Reader.readImages(this, listOf(uri)) else if (!ok) snack("No photo taken")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        @Suppress("DEPRECATION")
        cameraUri = savedInstanceState?.getParcelable("cameraUri") // the camera app may have recreated this screen
        Reader.init(this)

        tvContent = findViewById(R.id.tvContent)
        tvTitle = findViewById(R.id.tvTitle)
        tvStatus = findViewById(R.id.tvStatus)
        tvProgress = findViewById(R.id.tvProgress)
        tvLang = findViewById(R.id.tvLang)
        progress = findViewById(R.id.progress)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        etInput = findViewById(R.id.etInput)
        scroll = findViewById(R.id.scrollContent)
        tvContent.movementMethod = LinkMovementMethod.getInstance()

        toolbar = findViewById<MaterialToolbar>(R.id.toolbar).apply {
            inflateMenu(R.menu.main)
            setOnMenuItemClickListener {
                when (it.itemId) {
                    R.id.action_settings -> showSettings()
                    R.id.action_goto_page -> showGoToPage()
                }
                true
            }
        }
        tvProgress.setOnClickListener { if (Reader.pageCount > 0) showGoToPage() }

        findViewById<TextInputLayout>(R.id.inputLayout).setEndIconOnClickListener { readTypedInput() }
        etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) { readTypedInput(); true } else false
        }
        findViewById<MaterialButton>(R.id.btnPaste).setOnClickListener { pasteAndRead() }
        findViewById<MaterialButton>(R.id.btnOpenFile).setOnClickListener {
            openFile.launch(arrayOf("application/pdf", "image/*", "text/plain", "text/html"))
        }
        findViewById<MaterialButton>(R.id.btnPhoto).setOnClickListener { choosePhotoSource() }

        btnPlayPause.setOnClickListener {
            if (Reader.chunks.isEmpty()) snack("Paste a link or text, or open a PDF or photo first")
            else Reader.togglePause()
        }
        findViewById<MaterialButton>(R.id.btnStop).setOnClickListener { Reader.stop() }
        findViewById<MaterialButton>(R.id.btnBack).setOnClickListener { Reader.skip(-1) }
        findViewById<MaterialButton>(R.id.btnForward).setOnClickListener { Reader.skip(1) }

        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        Reader.addListener(listener)
    }

    override fun onStop() {
        Reader.removeListener(listener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (pendingBubble && Settings.canDrawOverlays(this)) {
            pendingBubble = false
            ReaderService.send(this, ReaderService.ACTION_SHOW_BUBBLE)
            snack("Floating bubble is on. Copy anything, then tap the bubble.")
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putParcelable("cameraUri", cameraUri)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                when {
                    uri != null -> Reader.readUri(this, uri)
                    !text.isNullOrBlank() -> Reader.readInput(this, text, intent.getStringExtra(Intent.EXTRA_SUBJECT) ?: "Shared text")
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val uris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
                // Several photos: read them in order as pages. Otherwise read the first file.
                if (uris.size > 1 && uris.all { Reader.isImage(this, it) }) Reader.readImages(this, uris)
                else uris.firstOrNull()?.let { Reader.readUri(this, it) }
            }
            Intent.ACTION_VIEW -> intent.data?.let { Reader.readUri(this, it) }
        }
        intent.action = null // don't re-read on rotation
    }

    // ---------- Input ----------

    private fun readTypedInput() {
        val text = etInput.text?.toString().orEmpty()
        if (text.isBlank()) { snack("Type or paste a link or some text first"); return }
        hideKeyboard()
        etInput.text = null
        Reader.readInput(this, text, "Typed text")
    }

    private fun pasteAndRead() {
        val cm = getSystemService(ClipboardManager::class.java)
        val clip = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (clip.isNullOrBlank()) snack("Clipboard is empty. Copy some text or a link first.")
        else Reader.readInput(this, clip, "Copied text")
    }

    private fun hideKeyboard() {
        etInput.clearFocus()
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(etInput.windowToken, 0)
    }

    // ---------- Rendering ----------

    private fun render() {
        tvStatus.text = Reader.status
        val speaking = Reader.state == Reader.State.SPEAKING
        btnPlayPause.setIconResource(if (speaking) R.drawable.ic_pause else R.drawable.ic_play)
        btnPlayPause.contentDescription = if (speaking) "Pause" else "Play"

        toolbar.menu.findItem(R.id.action_goto_page)?.isVisible = Reader.pageCount > 0
        val chunks = Reader.chunks
        if (chunks !== shownChunks) showChunks(chunks)
        val total = chunks.size
        progress.isIndeterminate = Reader.state == Reader.State.LOADING
        if (total > 0) {
            val pages = Reader.pageCount
            val done = if (pages > 0) Reader.currentPage * 100f / pages else (Reader.index + 1) * 100f / total
            progress.setProgressCompat(done.roundToInt(), true)
            tvProgress.text = if (pages > 0) "Page ${Reader.currentPage} of $pages  ·  Go to page"
                else "Sentence ${Reader.index + 1} of $total"
            tvLang.text = Reader.LANGUAGES[chunks[Reader.index.coerceIn(0, total - 1)].lang]
        } else {
            if (!progress.isIndeterminate) progress.setProgressCompat(0, false)
            tvProgress.text = when {
                Reader.state == Reader.State.LOADING && Reader.pageCount > 0 -> "Preparing page 1 of ${Reader.pageCount}…"
                Reader.state == Reader.State.LOADING -> "Loading…"
                else -> "Nothing loaded"
            }
            tvLang.text = ""
        }
        highlight(if (total > 0 && Reader.state != Reader.State.IDLE) Reader.index else -1)
    }

    private fun showChunks(chunks: List<ArticleLoader.Chunk>) {
        shownChunks = chunks
        highlighted = -1
        if (chunks.isEmpty()) {
            tvTitle.text = "Listen to anything"
            tvContent.text = "Paste a web link or any text above, open a PDF, or share a page to ReadAloud.\n\n" +
                "English, हिन्दी and বাংলা are detected sentence by sentence and read in a matching Indian voice.\n\n" +
                "Turn on the floating bubble in Settings to read from any app."
            chunkRanges = emptyList()
            return
        }
        tvTitle.text = Reader.title
        val sb = SpannableStringBuilder()
        val ranges = ArrayList<IntRange>(chunks.size)
        val labelColor = MaterialColors.getColor(tvContent, com.google.android.material.R.attr.colorOnSurfaceVariant)
        chunks.forEachIndexed { i, c ->
            if (c.page > 0 && c.page != chunks.getOrNull(i - 1)?.page) {
                // Page heading, e.g. "Page 12"
                if (i > 0) sb.append("\n\n")
                val h = sb.length
                sb.append("Page ${c.page}\n")
                sb.setSpan(RelativeSizeSpan(0.75f), h, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(ForegroundColorSpan(labelColor), h, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else if (i > 0) sb.append(if (c.paraStart) "\n\n" else " ")
            val start = sb.length
            sb.append(c.text)
            ranges += start until sb.length
            // Tap a sentence to read from there.
            sb.setSpan(object : ClickableSpan() {
                override fun onClick(widget: View) = Reader.seekTo(i)
                override fun updateDrawState(ds: TextPaint) { /* keep normal text look */ }
            }, start, sb.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        chunkRanges = ranges
        tvContent.setText(sb, TextView.BufferType.SPANNABLE)
        // New document: back to the top. More PDF pages arriving: keep the reading position.
        if (shownSource != Reader.sourceId) { shownSource = Reader.sourceId; scroll.scrollTo(0, 0) }
    }

    private fun highlight(i: Int) {
        if (i == highlighted) return
        highlighted = i
        val text = tvContent.text as? Spannable ?: return
        text.removeSpan(highlightBg)
        text.removeSpan(highlightFg)
        val r = chunkRanges.getOrNull(i) ?: return
        text.setSpan(highlightBg, r.first, r.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        text.setSpan(highlightFg, r.first, r.last + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        tvContent.post {
            val layout = tvContent.layout ?: return@post
            val y = tvContent.top + layout.getLineTop(layout.getLineForOffset(r.first))
            scroll.smoothScrollTo(0, (y - scroll.height / 3).coerceAtLeast(0))
        }
    }

    // ---------- Photos ----------

    private fun choosePhotoSource() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Read text in a photo")
            .setItems(arrayOf("Take a photo", "Choose from gallery")) { _, which ->
                if (which == 0) openCamera()
                else pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
            .show()
    }

    private fun openCamera() {
        val dir = java.io.File(cacheDir, "photos").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() } // keep only the latest photo
        val file = java.io.File(dir, "photo_${System.currentTimeMillis()}.jpg")
        val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.files", file)
        cameraUri = uri
        try { takePhoto.launch(uri) } catch (e: android.content.ActivityNotFoundException) { snack("No camera app found") }
    }

    // ---------- Go to page ----------

    private fun showGoToPage() {
        val pages = Reader.pageCount
        if (pages == 0) return
        val til = TextInputLayout(this).apply {
            hint = "Page (1–$pages)"
            setPadding(dp(24), dp(8), dp(24), 0)
        }
        val et = TextInputEditText(til.context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_GO
            setText(Reader.currentPage.takeIf { it > 0 }?.toString().orEmpty())
            selectAll()
        }
        til.addView(et)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Go to page")
            .setView(til)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Go", null)
            .create()
        val go: () -> Unit = {
            val p = et.text?.toString()?.toIntOrNull()
            val msg = if (p == null) "Type a page number from 1 to $pages" else Reader.goToPage(p)
            if (msg == null || p != null && p in 1..pages) { dialog.dismiss(); msg?.let { snack(it) } }
            else { til.error = msg }
        }
        et.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_GO) { go(); true } else false }
        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener { go() }
            et.requestFocus()
        }
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ---------- Settings sheet ----------

    private fun showSettings() {
        val view = LayoutInflater.from(this).inflate(R.layout.sheet_settings, null)
        val sheet = BottomSheetDialog(this)
        sheet.setContentView(view)

        mapOf("en" to (R.id.tilEn to R.id.ddEn), "hi" to (R.id.tilHi to R.id.ddHi), "bn" to (R.id.tilBn to R.id.ddBn))
            .forEach { (lang, ids) -> bindVoicePicker(lang, view.findViewById(ids.first), view.findViewById(ids.second)) }

        view.findViewById<MaterialButton>(R.id.btnDownloadVoices).setOnClickListener { Reader.openVoiceInstaller(this) }

        bindSlider(view.findViewById(R.id.sliderSpeed), Reader.rate) { Reader.rate = it }
        bindSlider(view.findViewById(R.id.sliderPitch), Reader.pitch) { Reader.pitch = it }

        bindStudioVoices(view)

        val prefs = getSharedPreferences("readaloud", MODE_PRIVATE)
        view.findViewById<MaterialSwitch>(R.id.switchForceOcr).apply {
            isChecked = prefs.getBoolean("pdf_force_ocr", false)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("pdf_force_ocr", on).apply() }
        }

        view.findViewById<MaterialSwitch>(R.id.switchBubble).apply {
            isChecked = ReaderService.bubbleShown
            setOnCheckedChangeListener { _, on -> if (on) enableBubble() else ReaderService.send(context, ReaderService.ACTION_HIDE_BUBBLE) }
        }
        sheet.show()
    }

    private fun bindVoicePicker(lang: String, til: TextInputLayout, dd: MaterialAutoCompleteTextView) {
        val voices = Reader.voicesFor(lang)
        if (voices.isEmpty()) {
            til.isEnabled = false
            dd.setText("Not installed", false)
            til.helperText = "Tap “Download more voices” and add ${Reader.LANGUAGES[lang]}"
            return
        }
        val labels = voices.mapIndexed { i, v ->
            val kind = if (v.isNetworkConnectionRequired) "natural, online" else "offline"
            "Voice ${i + 1} · ${v.locale.displayCountry} · $kind"
        }
        dd.setSimpleItems(labels.toTypedArray())
        val current = voices.indexOfFirst { it.name == Reader.savedVoiceName(lang) }.coerceAtLeast(0)
        dd.setText(labels[current], false)
        dd.setOnItemClickListener { _, _, pos, _ -> Reader.selectVoice(lang, voices[pos].name) }
    }

    private fun bindStudioVoices(view: View) {
        val switch = view.findViewById<MaterialSwitch>(R.id.switchCloud)
        val tilKey = view.findViewById<TextInputLayout>(R.id.tilCloudKey)
        val etKey = view.findViewById<TextInputEditText>(R.id.etCloudKey)
        val ddPersona = view.findViewById<MaterialAutoCompleteTextView>(R.id.ddPersona)
        val btnCheck = view.findViewById<MaterialButton>(R.id.btnCheckKey)

        fun showPersonas(list: List<String>) {
            ddPersona.setSimpleItems(list.map { CloudVoice.label(it) }.toTypedArray())
            val cur = CloudVoice.persona(this)
            ddPersona.setText(CloudVoice.label(if (cur in list) cur else list.first()), false)
            ddPersona.setOnItemClickListener { _, _, pos, _ ->
                CloudVoice.setPersona(this, list[pos]); Reader.voiceSettingsChanged()
            }
        }
        showPersonas(CloudVoice.DEFAULT_PERSONAS)
        etKey.setText(CloudVoice.apiKey(this))
        switch.isChecked = CloudVoice.enabled(this)

        fun saveKey() {
            val key = etKey.text?.toString().orEmpty()
            if (key != CloudVoice.apiKey(this)) { CloudVoice.setApiKey(this, key); Reader.voiceSettingsChanged() }
        }
        fun check() {
            saveKey()
            val key = CloudVoice.apiKey(this)
            if (key.isBlank()) { tilKey.error = "Paste your Google Cloud API key"; return }
            tilKey.error = null
            tilKey.helperText = "Checking…"
            btnCheck.isEnabled = false
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) { runCatching { CloudVoice.personas(key) } }
                btnCheck.isEnabled = true
                result.onSuccess { list ->
                    if (list.isEmpty()) { tilKey.error = "No studio voices found for these languages"; tilKey.helperText = null }
                    else { tilKey.helperText = "Key works: ${list.size} studio voices"; showPersonas(list) }
                }.onFailure { tilKey.helperText = null; tilKey.error = it.message ?: "Couldn't reach Google" }
            }
        }
        btnCheck.setOnClickListener { check() }
        etKey.doAfterTextChanged { saveKey(); tilKey.error = null }
        switch.setOnCheckedChangeListener { _, on ->
            saveKey()
            if (on && CloudVoice.apiKey(this).isBlank()) {
                switch.isChecked = false
                tilKey.error = "Paste your Google Cloud API key first"
                return@setOnCheckedChangeListener
            }
            CloudVoice.setEnabled(this, on)
            Reader.voiceSettingsChanged()
            if (on) check()
        }
    }

    private fun bindSlider(slider: Slider, value: Float, onChange: (Float) -> Unit) {
        // Snap to the slider's step; an off-step value makes Slider throw.
        val steps = ((value - slider.valueFrom) / slider.stepSize).roundToInt()
        slider.value = (slider.valueFrom + steps * slider.stepSize).coerceIn(slider.valueFrom, slider.valueTo)
        slider.addOnChangeListener { _, v, fromUser -> if (fromUser) onChange(v) }
    }

    private fun enableBubble() {
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        if (Settings.canDrawOverlays(this)) {
            ReaderService.send(this, ReaderService.ACTION_SHOW_BUBBLE)
        } else {
            pendingBubble = true
            snack("Allow “Display over other apps” for ReadAloud, then come back")
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
    }

    private fun snack(msg: String) = Snackbar.make(findViewById(R.id.root), msg, Snackbar.LENGTH_LONG).show()
}
