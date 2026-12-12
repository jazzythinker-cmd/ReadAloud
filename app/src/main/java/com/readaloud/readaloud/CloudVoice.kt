package com.readaloud.readaloud

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Google Cloud "Chirp 3: HD" voices: studio-quality, expressive speech for Bengali, Hindi and Indian English.
 * Uses the user's own Google Cloud API key (Text-to-Speech API enabled). Falls back to the phone's voices on any error.
 */
object CloudVoice {
    private const val PREFS = "readaloud"
    private const val BASE = "https://texttospeech.googleapis.com/v1"

    /** Voice personas offered when the voice list can't be fetched; each exists as <locale>-Chirp3-HD-<name>. */
    val DEFAULT_PERSONAS = listOf("Aoede", "Kore", "Leda", "Zephyr", "Charon", "Puck", "Fenrir", "Orus")
    private val FEMALE = setOf("Achernar", "Aoede", "Autonoe", "Callirrhoe", "Despina", "Erinome", "Gacrux", "Kore",
        "Laomedeia", "Leda", "Pulcherrima", "Sulafat", "Vindemiatrix", "Zephyr")

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(ctx: Context) = prefs(ctx).getBoolean("cloud_on", false) && apiKey(ctx).isNotBlank()
    fun setEnabled(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("cloud_on", on).apply()
    fun apiKey(ctx: Context) = prefs(ctx).getString("cloud_key", "").orEmpty()
    fun setApiKey(ctx: Context, key: String) = prefs(ctx).edit().putString("cloud_key", key.trim()).apply()
    fun persona(ctx: Context) = prefs(ctx).getString("cloud_persona", "Aoede") ?: "Aoede"
    fun setPersona(ctx: Context, p: String) = prefs(ctx).edit().putString("cloud_persona", p).apply()

    fun label(persona: String) = "$persona (${if (persona in FEMALE) "female" else "male"})"

    private fun locale(lang: String) = "$lang-IN"
    private val voiceCache = mutableMapOf<String, List<String>>()

    /** Chirp 3 HD voice names for a language, e.g. "bn-IN-Chirp3-HD-Aoede". Network call. */
    @Synchronized
    fun voices(key: String, lang: String): List<String> = voiceCache.getOrPut("$key/$lang") {
        val json = JSONObject(request("$BASE/voices?languageCode=${locale(lang)}&key=${enc(key)}", null))
        val arr = json.optJSONArray("voices") ?: return@getOrPut emptyList()
        (0 until arr.length()).map { arr.getJSONObject(it).getString("name") }.filter { "Chirp3-HD" in it }.sorted()
    }

    /** Personas available in all three languages (checks the key works too). Network call. */
    fun personas(key: String): List<String> {
        val sets = Reader.LANGUAGES.keys.map { l -> voices(key, l).map { it.substringAfterLast('-') }.toSet() }
        return sets.reduce { a, b -> a intersect b }.sorted()
    }

    /** MP3 audio of [text]. Throws with a readable message on failure. Network call. */
    fun synthesize(ctx: Context, text: String, lang: String, rate: Float): ByteArray {
        val key = apiKey(ctx)
        val available = try { voices(key, lang) } catch (e: Exception) { emptyList() }
        val wanted = "${locale(lang)}-Chirp3-HD-${persona(ctx)}"
        val name = if (available.isEmpty() || wanted in available) wanted else available.first()
        val body = JSONObject()
            .put("input", JSONObject().put("text", text))
            .put("voice", JSONObject().put("languageCode", locale(lang)).put("name", name))
            .put("audioConfig", JSONObject().put("audioEncoding", "MP3").put("speakingRate", rate.coerceIn(0.25f, 2f).toDouble()))
        val json = JSONObject(request("$BASE/text:synthesize?key=${enc(key)}", body.toString()))
        return Base64.decode(json.getString("audioContent"), Base64.DEFAULT)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun request(url: String, body: String?): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 30_000
            if (body != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty()
            if (code !in 200..299) {
                val msg = try { JSONObject(text).getJSONObject("error").getString("message") } catch (e: Exception) { "HTTP $code" }
                throw IOException(
                    when (code) {
                        400 -> if ("API key" in msg) "Google API key is not valid" else msg
                        403 -> "Google refused the key. Enable the Text-to-Speech API and billing for it. ($msg)"
                        429 -> "Google voice quota used up for now"
                        else -> msg
                    }
                )
            }
            return text
        } finally {
            c.disconnect()
        }
    }
}
