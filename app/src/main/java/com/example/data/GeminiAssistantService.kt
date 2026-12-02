package com.example.data

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.example.service.CapturedNotification
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "GeminiAssistantService"
private const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
private const val OPENAI_MODELS_URL = "https://api.openai.com/v1/models"
private const val OPENAI_CHAT_URL = "https://api.openai.com/v1/chat/completions"

class GeminiAssistantService {
  @Volatile private var cachedGeminiModel: String = "gemini-3.5-flash-lite"

  private fun isOpenAiKey(apiKey: String): Boolean {
    return apiKey.trim().startsWith("sk-")
  }

  suspend fun verifyUserApiKey(apiKey: String): Result<Unit> =
    withContext(Dispatchers.IO) {
      runCatching {
        val cleanKey = apiKey.trim()
        require(cleanKey.length >= 16) {
          "Please paste a valid API key from Google AI Studio or OpenAI."
        }
        if (isOpenAiKey(cleanKey)) {
          verifyOpenAiKey(cleanKey)
        } else {
          val model = discoverBestGeminiModel(cleanKey)
          cachedGeminiModel = model
          Log.i(TAG, "Verified Gemini API key; selected model: $model")
        }
        Unit
      }
    }

  private fun verifyOpenAiKey(apiKey: String) {
    val conn =
      (URL(OPENAI_MODELS_URL).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = 15_000
        readTimeout = 15_000
        setRequestProperty("Authorization", "Bearer $apiKey")
      }
    try {
      val code = conn.responseCode
      if (code !in 200..299) {
        val err = readStreamSafe(conn.errorStream)
        val msg = runCatching { JSONObject(err).optJSONObject("error")?.optString("message") }.getOrNull().orEmpty()
        throw IllegalStateException(msg.ifBlank { "OpenAI rejected this API key (HTTP $code)." })
      }
    } finally {
      conn.disconnect()
    }
  }

  private fun discoverBestGeminiModel(apiKey: String): String {
    val conn =
      (URL("$GEMINI_BASE_URL/models").openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = 15_000
        readTimeout = 15_000
        setRequestProperty("x-goog-api-key", apiKey)
      }
    try {
      val code = conn.responseCode
      if (code !in 200..299) {
        val err = readStreamSafe(conn.errorStream)
        val msg = runCatching { JSONObject(err).optJSONObject("error")?.optString("message") }.getOrNull().orEmpty()
        throw IllegalStateException(msg.ifBlank { "Google AI Studio rejected this key (HTTP $code)." })
      }
      val body = readStreamSafe(conn.inputStream)
      val models = JSONObject(body).optJSONArray("models") ?: return "gemini-3.5-flash-lite"
      val available = mutableListOf<String>()
      for (i in 0 until models.length()) {
        val obj = models.optJSONObject(i) ?: continue
        val methods = obj.optJSONArray("supportedGenerationMethods") ?: continue
        var supportsGenerate = false
        for (j in 0 until methods.length()) {
          if (methods.optString(j) == "generateContent") {
            supportsGenerate = true
            break
          }
        }
        if (!supportsGenerate) continue
        val rawName = obj.optString("name").removePrefix("models/").trim()
        if (rawName.contains("gemini", ignoreCase = true) &&
          !rawName.contains("embedding", ignoreCase = true) &&
          !rawName.contains("aqa", ignoreCase = true)
        ) {
          available.add(rawName)
        }
      }

      val preferredOrder =
        listOf(
          "gemini-3.5-flash-lite",
          "gemini-3.5-flash",
          "gemini-3.0-flash",
          "gemini-2.5-flash-lite",
          "gemini-2.5-flash",
          "gemini-2.0-flash-lite",
          "gemini-2.0-flash",
        )
      for (pref in preferredOrder) {
        val exact = available.firstOrNull { it.equals(pref, ignoreCase = true) }
        if (exact != null) return exact
      }
      return available.firstOrNull { it.contains("flash", ignoreCase = true) }
        ?: available.firstOrNull()
        ?: "gemini-3.5-flash-lite"
    } finally {
      conn.disconnect()
    }
  }

  fun streamAssistantReply(
    userInput: String,
    userName: String,
    assistantName: String,
    mood: AssistantMood,
    voiceLanguage: VoiceLanguage,
    recentHistory: List<ChatMessage>,
    savedMemories: List<MemoryItem>,
    capturedNotifications: List<CapturedNotification>,
    batteryPercent: Int,
    executedActionNote: String?,
    userApiKey: String = "",
  ): Flow<String> =
    flow {
      val cleanKey = userApiKey.trim()
      if (cleanKey.isBlank()) {
        throw IllegalStateException("Please add your API key in Settings to talk to $assistantName.")
      }

      val memorySummary =
        savedMemories
          .take(12)
          .joinToString("\n") { "- [${it.tab}] ${it.title}: ${it.content}" }
          .ifBlank { "No saved memories yet." }

      val notifSummary =
        if (capturedNotifications.isNotEmpty()) {
          capturedNotifications.take(6).joinToString("\n") { "- [${it.appLabel}] ${it.title}: ${it.text}" }
        } else {
          "No unread captured notifications."
        }

      val historySnippet =
        recentHistory
          .takeLast(8)
          .joinToString("\n") { "${it.role}: ${it.text}" }

      val langGuidance =
        when (voiceLanguage) {
          VoiceLanguage.URDU ->
            "Always reply in natural, fluent, conversational Urdu script (no choppy bullet punctuation so it sounds smooth when spoken aloud)."
          VoiceLanguage.ENGLISH_HINGLISH ->
            "Match the user's language naturally (English, Roman Urdu, Urdu script, or Hindi/Hinglish)."
          VoiceLanguage.HINDI ->
            "Respond in polite, natural Hindi (or Hinglish if the user writes in Latin script)."
          VoiceLanguage.ARABIC ->
            "Respond in clear, polite, natural Arabic."
          VoiceLanguage.PUNJABI ->
            "Respond in warm, natural Punjabi mixed naturally with polite phrasing."
        }

      val actionContext =
        if (!executedActionNote.isNullOrBlank()) {
          "Device action / screen context for this turn:\n$executedActionNote"
        } else {
          "No local hardware or accessibility action was triggered for this turn."
        }

      val prompt =
        """
        You are $assistantName, a helpful human-like personal AI voice & device assistant for $userName.
        Persona style (${mood.label}): ${mood.systemInstruction}
        $langGuidance
        Live phone telemetry: Battery $batteryPercent%.
        Keep voice replies concise, warm, natural, and conversational without markdown symbols.
        
        User's saved memories:
        $memorySummary
        
        Recent live notifications:
        $notifSummary
        
        $actionContext
        
        Recent conversation:
        $historySnippet
        
        Latest user message:
        $userInput
        """.trimIndent()

      streamWithAutoProvider(apiKey = cleanKey, prompt = prompt, bitmap = null, collector = this)
    }.flowOn(Dispatchers.IO)

  fun streamVisualScan(
    bitmap: Bitmap,
    question: String,
    userName: String,
    assistantName: String,
    userApiKey: String = "",
  ): Flow<String> =
    flow {
      val cleanKey = userApiKey.trim()
      if (cleanKey.isBlank()) {
        throw IllegalStateException("Please add your API key in Settings to use Visual Scan.")
      }
      val safeQuestion =
        question.trim().ifEmpty {
          "Analyze what is visible in this image clearly, extract any key text or objects, and suggest helpful next steps."
        }
      val fullPrompt = "You are $assistantName helping $userName. $safeQuestion"
      streamWithAutoProvider(apiKey = cleanKey, prompt = fullPrompt, bitmap = bitmap, collector = this)
    }.flowOn(Dispatchers.IO)

  fun streamWorkspacePrompt(
    prompt: String,
    userApiKey: String = "",
  ): Flow<String> =
    flow {
      val cleanKey = userApiKey.trim()
      if (cleanKey.isBlank()) {
        throw IllegalStateException("Please add your API key in Settings to generate content.")
      }
      try {
        streamWithAutoProvider(apiKey = cleanKey, prompt = prompt, bitmap = null, collector = this)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Workspace AI generation failed", e)
        throw e
      }
    }.flowOn(Dispatchers.IO)

  private suspend fun streamWithAutoProvider(
    apiKey: String,
    prompt: String,
    bitmap: Bitmap?,
    collector: FlowCollector<String>,
  ) {
    if (isOpenAiKey(apiKey)) {
      streamWithOpenAiKey(apiKey = apiKey, prompt = prompt, bitmap = bitmap, collector = collector)
      return
    }
    try {
      streamWithGeminiRestKey(
        apiKey = apiKey,
        modelName = cachedGeminiModel,
        prompt = prompt,
        bitmap = bitmap,
        collector = collector,
      )
    } catch (e: Exception) {
      val msg = e.message.orEmpty()
      val modelDeprecatedOrMissing =
        msg.contains("no longer available", ignoreCase = true) ||
          msg.contains("not found", ignoreCase = true) ||
          msg.contains("not supported", ignoreCase = true) ||
          msg.contains("HTTP 404")
      if (modelDeprecatedOrMissing) {
        val discovered = discoverBestGeminiModel(apiKey)
        cachedGeminiModel = discovered
        streamWithGeminiRestKey(
          apiKey = apiKey,
          modelName = discovered,
          prompt = prompt,
          bitmap = bitmap,
          collector = collector,
        )
      } else {
        throw e
      }
    }
  }

  private suspend fun streamWithGeminiRestKey(
    apiKey: String,
    modelName: String,
    prompt: String,
    bitmap: Bitmap?,
    collector: FlowCollector<String>,
  ) {
    val parts =
      JSONArray().apply {
        put(JSONObject().put("text", prompt))
        if (bitmap != null) {
          val baos = ByteArrayOutputStream()
          bitmap.compress(Bitmap.CompressFormat.JPEG, 82, baos)
          val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
          put(
            JSONObject().put(
              "inlineData",
              JSONObject()
                .put("mimeType", "image/jpeg")
                .put("data", b64),
            ),
          )
        }
      }

    val payload =
      JSONObject().put(
        "contents",
        JSONArray().put(
          JSONObject()
            .put("role", "user")
            .put("parts", parts),
        ),
      )

    val streamUrl = "$GEMINI_BASE_URL/models/$modelName:streamGenerateContent?alt=sse"
    withTimeout(60_000L) {
      val conn =
        (URL(streamUrl).openConnection() as HttpURLConnection).apply {
          requestMethod = "POST"
          doOutput = true
          connectTimeout = 20_000
          readTimeout = 60_000
          setRequestProperty("Content-Type", "application/json")
          setRequestProperty("x-goog-api-key", apiKey)
        }
      try {
        conn.outputStream.use { out ->
          out.write(payload.toString().toByteArray(Charsets.UTF_8))
        }
        val code = conn.responseCode
        if (code !in 200..299) {
          val errBody = readStreamSafe(conn.errorStream)
          val msg =
            runCatching {
              JSONObject(errBody).optJSONObject("error")?.optString("message")
            }.getOrNull().orEmpty()
          throw IllegalStateException(
            msg.ifBlank { "Google AI Studio returned HTTP $code" },
          )
        }

        val accumulated = StringBuilder()
        BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
          var line: String?
          while (reader.readLine().also { line = it } != null) {
            val trimmed = line?.trim().orEmpty()
            if (!trimmed.startsWith("data:")) continue
            val jsonPart = trimmed.removePrefix("data:").trim()
            if (jsonPart.isEmpty() || jsonPart == "[DONE]") continue
            val obj = runCatching { JSONObject(jsonPart) }.getOrNull() ?: continue
            val candidates = obj.optJSONArray("candidates") ?: continue
            val first = candidates.optJSONObject(0) ?: continue
            val contentObj = first.optJSONObject("content") ?: continue
            val respParts = contentObj.optJSONArray("parts") ?: continue
            for (i in 0 until respParts.length()) {
              val textChunk = respParts.optJSONObject(i)?.optString("text").orEmpty()
              if (textChunk.isNotEmpty()) {
                accumulated.append(textChunk)
                collector.emit(accumulated.toString())
              }
            }
          }
        }
        if (accumulated.isBlank()) {
          throw IllegalStateException("AI returned an empty response.")
        }
      } finally {
        conn.disconnect()
      }
    }
  }

  private suspend fun streamWithOpenAiKey(
    apiKey: String,
    prompt: String,
    bitmap: Bitmap?,
    collector: FlowCollector<String>,
  ) {
    val contentField: Any =
      if (bitmap == null) {
        prompt
      } else {
        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 82, baos)
        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        JSONArray().apply {
          put(JSONObject().put("type", "text").put("text", prompt))
          put(
            JSONObject()
              .put("type", "image_url")
              .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64")),
          )
        }
      }

    val payload =
      JSONObject()
        .put("model", "gpt-4o-mini")
        .put("stream", true)
        .put(
          "messages",
          JSONArray().put(
            JSONObject()
              .put("role", "user")
              .put("content", contentField),
          ),
        )

    withTimeout(60_000L) {
      val conn =
        (URL(OPENAI_CHAT_URL).openConnection() as HttpURLConnection).apply {
          requestMethod = "POST"
          doOutput = true
          connectTimeout = 20_000
          readTimeout = 60_000
          setRequestProperty("Content-Type", "application/json")
          setRequestProperty("Authorization", "Bearer $apiKey")
        }
      try {
        conn.outputStream.use { out ->
          out.write(payload.toString().toByteArray(Charsets.UTF_8))
        }
        val code = conn.responseCode
        if (code !in 200..299) {
          val errBody = readStreamSafe(conn.errorStream)
          val msg =
            runCatching {
              JSONObject(errBody).optJSONObject("error")?.optString("message")
            }.getOrNull().orEmpty()
          throw IllegalStateException(msg.ifBlank { "OpenAI returned HTTP $code" })
        }

        val accumulated = StringBuilder()
        BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
          var line: String?
          while (reader.readLine().also { line = it } != null) {
            val trimmed = line?.trim().orEmpty()
            if (!trimmed.startsWith("data:")) continue
            val jsonPart = trimmed.removePrefix("data:").trim()
            if (jsonPart.isEmpty() || jsonPart == "[DONE]") continue
            val obj = runCatching { JSONObject(jsonPart) }.getOrNull() ?: continue
            val choices = obj.optJSONArray("choices") ?: continue
            val delta = choices.optJSONObject(0)?.optJSONObject("delta") ?: continue
            val textChunk = delta.optString("content")
            if (textChunk.isNotEmpty()) {
              accumulated.append(textChunk)
              collector.emit(accumulated.toString())
            }
          }
        }
        if (accumulated.isBlank()) {
          throw IllegalStateException("OpenAI returned an empty response.")
        }
      } finally {
        conn.disconnect()
      }
    }
  }

  private fun readStreamSafe(stream: java.io.InputStream?): String {
    if (stream == null) return ""
    return runCatching {
      BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
    }.getOrDefault("")
  }
}
