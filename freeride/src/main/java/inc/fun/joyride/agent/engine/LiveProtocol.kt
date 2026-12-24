package inc.`fun`.joyride.agent.engine

import org.json.JSONArray
import org.json.JSONObject

data class LiveFunctionCall(
    val id: String,
    val name: String,
    val args: JSONObject,
)

data class LiveFunctionResponse(
    val id: String,
    val name: String,
    val response: JSONObject,
)

/** Pure builders/parsers for the Gemini Live BidiGenerateContent protocol. */
object LiveProtocol {
    const val ENDPOINT =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    const val AUDIO_INPUT_MIME = "audio/pcm;rate=16000"
    const val AUDIO_OUTPUT_RATE = 24_000
    const val VIDEO_MIME = "image/jpeg"

    fun setupMessage(
        model: String,
        systemPrompt: String,
        resumeHandle: String? = null,
        slim: Boolean = false,
    ): JSONObject {
        val normalizedModel = "models/" + model.trim().removePrefix("models/")
        val setup = JSONObject()
            .put("model", normalizedModel)
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("mediaResolution", "MEDIA_RESOLUTION_MEDIUM"))
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", ToolCatalog.functionDeclarations(slim))))
            .put("sessionResumption", JSONObject().apply {
                if (!resumeHandle.isNullOrBlank()) put("handle", resumeHandle)
            })
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put("contextWindowCompression", JSONObject().put("slidingWindow", JSONObject()))
        return JSONObject().put("setup", setup)
    }

    fun realtimeAudioBase64(pcmBase64: String): JSONObject = JSONObject().put("realtimeInput", JSONObject()
        .put("audio", JSONObject().put("mimeType", AUDIO_INPUT_MIME).put("data", pcmBase64)))

    fun realtimeVideoBase64(jpegBase64: String): JSONObject = JSONObject().put("realtimeInput", JSONObject()
        .put("video", JSONObject().put("mimeType", VIDEO_MIME).put("data", jpegBase64)))

    fun clientText(text: String): JSONObject = JSONObject().put("clientContent", JSONObject()
        .put("turns", JSONArray().put(JSONObject().put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", text)))))
        .put("turnComplete", true))

    /** Parses `toolCall.functionCalls`; returns only well-typed calls with non-blank names. */
    fun toolCalls(message: JSONObject): List<LiveFunctionCall> {
        val call = message.optJSONObject("toolCall") ?: return emptyList()
        val arr = call.optJSONArray("functionCalls") ?: return emptyList()
        val out = ArrayList<LiveFunctionCall>(arr.length())
        for (i in 0 until arr.length()) {
            val fc = arr.optJSONObject(i) ?: continue
            val name = fc.optString("name").trim()
            if (name.isEmpty()) continue
            val args = fc.optJSONObject("args") ?: JSONObject()
            out += LiveFunctionCall(id = fc.optString("id", ""), name = name, args = args)
        }
        return out
    }

    /** Parses `toolCallCancellation.ids`. */
    fun cancelledIds(message: JSONObject): List<String> {
        val c = message.optJSONObject("toolCallCancellation") ?: return emptyList()
        val arr = c.optJSONArray("ids") ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(out::add)
        return out
    }

    fun toolResponse(responses: List<LiveFunctionResponse>): JSONObject {
        val arr = JSONArray()
        for (r in responses) {
            arr.put(JSONObject().put("id", r.id).put("name", r.name).put("response", r.response))
        }
        return JSONObject().put("toolResponse", JSONObject().put("functionResponses", arr))
    }

    /** Extracts base64 PCM audio chunks (24 kHz mono PCM16) from modelTurn parts. */
    fun audioChunks(message: JSONObject): List<String> {
        val content = message.optJSONObject("serverContent") ?: return emptyList()
        val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts") ?: return emptyList()
        val out = ArrayList<String>(2)
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            if (part.optBoolean("thought")) continue
            val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data") ?: continue
            val mime = inline.optString("mimeType").ifBlank { inline.optString("mime_type") }
            if (mime.startsWith("audio/")) inline.optString("data").takeIf { it.isNotBlank() }?.let(out::add)
        }
        return out
    }

    fun outputTranscript(message: JSONObject): String {
        val content = message.optJSONObject("serverContent") ?: return ""
        return content.optJSONObject("outputTranscription")?.optString("text").orEmpty()
    }

    fun inputTranscript(message: JSONObject): String {
        val content = message.optJSONObject("serverContent") ?: return ""
        return content.optJSONObject("inputTranscription")?.optString("text").orEmpty()
    }

    fun isInterrupted(message: JSONObject): Boolean =
        message.optJSONObject("serverContent")?.optBoolean("interrupted") == true

    fun isTurnComplete(message: JSONObject): Boolean =
        message.optJSONObject("serverContent")?.optBoolean("turnComplete") == true

    fun textParts(message: JSONObject): String {
        val content = message.optJSONObject("serverContent") ?: return ""
        val parts = content.optJSONObject("modelTurn")?.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            if (part.optBoolean("thought")) continue
            val t = part.optString("text")
            if (t.isNotEmpty()) sb.append(t)
        }
        return sb.toString()
    }
}
