package inc.`fun`.joyride.agent

import android.util.Base64
import inc.`fun`.joyride.agent.delegation.FreeQuotaGovernor
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

class ModelException(message: String, val status: Int = 0, val retryAfterMs: Long? = null) : Exception(message)

/** Small HTTP client for Gemini, OpenRouter and Groq. Uses the OpenAI-compatible chat format. */
object ModelClient {
    private const val CONNECT_MS = 20_000
    private const val READ_MS = 90_000

    fun chatEndpoint(provider: Provider): String = when (provider.id) {
        "gemini" -> "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
        "openrouter" -> "https://openrouter.ai/api/v1/chat/completions"
        "groq" -> "https://api.groq.com/openai/v1/chat/completions"
        else -> error("Unknown provider")
    }

    fun chat(
        provider: Provider,
        key: String,
        model: String,
        messages: JSONArray,
        maxTokens: Int? = null,
        timeoutMs: Int = READ_MS,
    ): String {
        val body = JSONObject().put("model", model).put("messages", messages).put("stream", false)
        if (maxTokens != null) body.put("max_tokens", maxTokens)
        val text = request(
            chatEndpoint(provider), authHeaders(key, provider.id),
            body.toString().toByteArray(Charsets.UTF_8), "application/json",
            readTimeoutMs = timeoutMs,
        )
        val json = runCatching { JSONObject(text) }.getOrNull()
            ?: throw ModelException("Unexpected reply from the model.")
        val content = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.opt("content")
        val out = when (content) {
            is String -> content
            is JSONArray -> buildString {
                for (i in 0 until content.length()) append(content.optJSONObject(i)?.optString("text").orEmpty())
            }
            else -> ""
        }.trim()
        if (out.isEmpty()) {
            val err = json.optJSONObject("error")?.optString("message").orEmpty()
            if (err.isNotBlank()) throw ModelException(clean(err))
            throw ModelException("The model returned an empty reply. Try another model.")
        }
        return out
    }

    /** Speech to text for the spoken command after wake-up. */
    fun transcribe(provider: Provider, key: String, model: String, wav: ByteArray): String = when (provider.id) {
        "groq" -> transcribeGroq(key, wav)
        "gemini" -> transcribeGemini(key, model, wav)
        else -> transcribeOpenRouter(key, model, wav)
    }.trim().trim('"').trim()

    private fun transcribeGemini(key: String, model: String, wav: ByteArray): String {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/" +
            URLEncoder.encode(model, "UTF-8") + ":generateContent?key=" + URLEncoder.encode(key, "UTF-8")
        val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", JSONArray()
            .put(JSONObject().put("inline_data", JSONObject().put("mime_type", "audio/wav")
                .put("data", Base64.encodeToString(wav, Base64.NO_WRAP))))
            .put(JSONObject().put("text",
                "Transcribe the spoken command in this audio. Return only the transcript text, nothing else.")))))
        val text = request(url, emptyMap(), body.toString().toByteArray(Charsets.UTF_8), "application/json")
        val json = runCatching { JSONObject(text) }.getOrNull()
        val parts = json?.optJSONArray("candidates")?.optJSONObject(0)
            ?.optJSONObject("content")?.optJSONArray("parts")
        val out = buildString {
            if (parts != null) for (i in 0 until parts.length()) append(parts.optJSONObject(i)?.optString("text").orEmpty())
        }
        if (out.isBlank()) throw ModelException("Couldn't understand the voice command. Try again.")
        return out
    }

    private fun transcribeGroq(key: String, wav: ByteArray): String {
        val boundary = "----Joyride" + UUID.randomUUID().toString().replace("-", "")
        val out = ByteArrayOutputStream()
        fun field(name: String, value: String) {
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
        }
        field("model", "whisper-large-v3-turbo")
        field("response_format", "json")
        out.write(("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"command.wav\"\r\n" +
            "Content-Type: audio/wav\r\n\r\n").toByteArray())
        out.write(wav)
        out.write("\r\n--$boundary--\r\n".toByteArray())
        val text = request("https://api.groq.com/openai/v1/audio/transcriptions",
            mapOf("Authorization" to "Bearer $key"), out.toByteArray(), "multipart/form-data; boundary=$boundary")
        val transcript = runCatching { JSONObject(text).optString("text") }.getOrNull().orEmpty()
        if (transcript.isBlank()) throw ModelException("Couldn't understand the voice command. Try again.")
        return transcript
    }

    private fun transcribeOpenRouter(key: String, model: String, wav: ByteArray): String {
        // OpenRouter has no shared speech endpoint. Some free models accept audio input.
        return try {
            openRouterAudio(key, model, wav)
        } catch (first: ModelException) {
            val fallback = "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free"
            if (model == fallback) {
                throw ModelException(
                    "Voice input didn't work with this OpenRouter model. Pick another free model or use a Gemini or Groq key.")
            }
            try {
                openRouterAudio(key, fallback, wav)
            } catch (_: Exception) {
                throw ModelException(
                    "Voice input didn't work with this OpenRouter model. Pick another free model or use a Gemini or Groq key.")
            }
        }
    }

    private fun openRouterAudio(key: String, model: String, wav: ByteArray): String {
        val body = JSONObject().put("model", model).put("stream", false)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", JSONArray()
                .put(JSONObject().put("type", "text").put("text",
                    "Transcribe the spoken command in this audio. Return only the transcript text."))
                .put(JSONObject().put("type", "input_audio").put("input_audio", JSONObject()
                    .put("data", Base64.encodeToString(wav, Base64.NO_WRAP)).put("format", "wav"))))))
        val text = request("https://openrouter.ai/api/v1/chat/completions", authHeaders(key, "openrouter"),
            body.toString().toByteArray(Charsets.UTF_8), "application/json")
        val json = runCatching { JSONObject(text) }.getOrNull()
        val content = json?.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.opt("content")
        val out = when (content) {
            is String -> content
            is JSONArray -> buildString {
                for (i in 0 until content.length()) append(content.optJSONObject(i)?.optString("text").orEmpty())
            }
            else -> ""
        }
        if (out.isBlank()) throw ModelException("OpenRouter returned no transcript")
        return out
    }

    private fun authHeaders(key: String, providerId: String): Map<String, String> {
        val headers = mutableMapOf("Authorization" to "Bearer $key")
        if (providerId == "openrouter") {
            headers["HTTP-Referer"] = "https://joyride.local"
            headers["X-Title"] = "Freeride"
        }
        return headers
    }

    private fun request(
        url: String,
        headers: Map<String, String>,
        body: ByteArray,
        contentType: String,
        readTimeoutMs: Int = READ_MS,
    ): String {
        val timeout = readTimeoutMs.coerceAtLeast(1_000)
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = minOf(CONNECT_MS, timeout)
            readTimeout = timeout
            doOutput = true
            setRequestProperty("Content-Type", contentType)
            for ((name, value) in headers) setRequestProperty(name, value)
            setFixedLengthStreamingMode(body.size)
        }
        try {
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val retryAfter = FreeQuotaGovernor.parseRetryAfter(
                    connection.getHeaderField("Retry-After"), System.currentTimeMillis(),
                )
                throw ModelException(httpError(code, text), code, retryAfter)
            }
            return text
        } catch (e: ModelException) {
            throw e
        } catch (_: java.net.SocketTimeoutException) {
            throw ModelException("The model timed out. Check your connection and try again.")
        } catch (_: java.io.IOException) {
            throw ModelException("Couldn't reach the model. Check your connection and try again.")
        } finally {
            connection.disconnect()
        }
    }

    fun httpError(code: Int, body: String): String {
        val json = runCatching { JSONObject(body) }.getOrNull()
        val detail = json?.optJSONObject("error")?.optString("message").orEmpty().ifBlank {
            json?.optJSONArray("error")?.optJSONObject(0)?.optString("message").orEmpty()
        }.ifBlank { json?.optString("error").orEmpty() }.ifBlank { json?.optString("message").orEmpty() }
        val cleanDetail = clean(detail.ifBlank { body })
        return when (code) {
            401, 403 -> "The API key was rejected ($code). Check the key in settings."
            404 -> "The model name wasn't found ($code). Check the model ID in settings."
            429 -> "Rate limit reached ($code). Wait a moment or pick another free model."
            else -> "Model error $code" + if (cleanDetail.isNotEmpty()) ": $cleanDetail" else "."
        }
    }

    fun clean(text: String): String = text.replace(Regex("\\s+"), " ").take(180)
}
