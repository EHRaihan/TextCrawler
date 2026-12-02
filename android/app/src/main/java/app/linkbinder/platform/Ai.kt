package app.linkbinder.platform

import app.linkbinder.engine.Extractor
import app.linkbinder.model.Block
import app.linkbinder.model.ItemResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Optional AI post-processing through any OpenAI-compatible /chat/completions endpoint (Ollama, LM Studio,
 * OpenRouter, Groq, OpenAI, Gemini's compatible API…). Off by default; plain HTTP, no SDK, no bundled model.
 * Runs after the clean text is cached, so a failure never costs a re-crawl: the original text is kept.
 */
object Ai {
    private const val MAX_CHARS = 12_000

    private fun prompt(s: AiSettings): String = when (s.task) {
        AiTask.TLDR -> "Summarise the text in exactly 3 short bullet points. Reply with only the bullets, each starting with \"- \"."
        AiTask.DISTILL -> "Distill the text into its core arguments, steps and takeaways. Use short paragraphs and \"- \" bullets. " +
            "No preamble."
        AiTask.CLEAN -> "Remove sponsor reads, newsletter or product promos, calls to subscribe, and filler paragraphs from the text. " +
            "Return all the remaining text unchanged, paragraph by paragraph, with no comments."
        AiTask.CUSTOM -> s.customPrompt.ifBlank { "Summarise the text." }
    }

    /** One chat completion. Throws with a readable message on failure. */
    fun complete(s: AiSettings, system: String, user: String): String {
        val url = s.baseUrl.trimEnd('/') + "/chat/completions"
        val body = JSONObject().apply {
            put("model", s.model)
            put("messages", JSONArray().apply {
                put(JSONObject().apply { put("role", "system"); put("content", system) })
                put(JSONObject().apply { put("role", "user"); put("content", user) })
            })
            put("temperature", 0.2)
        }.toString().toByteArray()
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 30_000; readTimeout = 180_000
            setRequestProperty("Content-Type", "application/json")
            if (s.apiKey.isNotBlank()) setRequestProperty("Authorization", "Bearer ${s.apiKey.trim()}")
        }
        try {
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            val text = (if (code >= 400) c.errorStream else c.inputStream)?.bufferedReader()?.use { it.readText() } ?: ""
            if (code == 429) throw IllegalStateException("the AI service is rate-limiting (HTTP 429)")
            if (code >= 400) throw IllegalStateException("HTTP $code: ${text.take(200)}")
            return JSONObject(text).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
        } finally { c.disconnect() }
    }

    private fun toBlocks(answer: String): List<Block> = answer.split(Regex("\\n\\s*\\n|\\n(?=\\s*[-*•] )")).flatMap { chunk ->
        chunk.lines().map { it.trim() }.filter { it.isNotEmpty() }.map { line ->
            val bullet = Regex("^[-*•]\\s+").find(line)
            val heading = Regex("^#{1,6}\\s+").find(line)
            val text = Extractor.esc(line.removeRange((bullet ?: heading)?.range ?: IntRange.EMPTY))
                .replace(Regex("\\*\\*(.+?)\\*\\*"), "<b>$1</b>")
            when {
                heading != null -> Block(Block.Kind.H, text, 3)
                bullet != null -> Block(Block.Kind.LI, text, marker = "•")
                else -> Block(Block.Kind.P, text)
            }
        }
    }

    /** Applies the chosen task to every part, in place. Returns how many parts failed (their text is unchanged). */
    suspend fun process(items: List<ItemResult>, s: AiSettings, log: (String) -> Unit, progress: (Int, Int) -> Unit): Int =
        withContext(Dispatchers.IO) {
            val parts = items.flatMap { it.parts }.filter { it.blocks.isNotEmpty() }
            var failed = 0
            for ((i, p) in parts.withIndex()) {
                currentCoroutineContext().ensureActive()
                progress(i, parts.size)
                val text = p.blocks.filter { it.kind != Block.Kind.IMG }.joinToString("\n\n") { Extractor.plain(it.html) }
                if (text.length < 200) continue
                try {
                    val chunks = text.chunked(MAX_CHARS)
                    val answers = chunks.map { complete(s, prompt(s), it) }
                    val blocks = answers.flatMap(::toBlocks)
                    if (blocks.isEmpty()) continue
                    when (s.task) {
                        AiTask.TLDR -> p.blocks.add(0, Block(Block.Kind.BOX,
                            blocks.joinToString("<br>") { "• " + it.html }, marker = "TL;DR"))
                        else -> { p.blocks.clear(); p.blocks.addAll(blocks) }
                    }
                } catch (e: Exception) {
                    failed++
                    log("  ! AI step failed for “${p.title}”: ${e.message} — kept the original text.")
                    if (failed >= 3 && i < 3) { log("  ! AI step stopped (it keeps failing)."); return@withContext failed + parts.size - i - 1 }
                }
            }
            failed
        }
}
