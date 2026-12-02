package com.example.data

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.example.service.CapturedNotification
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.content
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
private const val REST_STREAM_URL =
  "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"
private const val REST_MODELS_URL =
  "https://generativelanguage.googleapis.com/v1beta/models"

class GeminiAssistantService {
  private val chatModel by lazy {
    Firebase.ai.generativeModel(modelName = "gemini-3.8-flash")
  }

  suspend fun verifyUserApiKey(apiKey: String): Result<Unit> =
    withContext(Dispatchers.IO) {
      runCatching {
        val cleanKey = apiKey.trim()
        require(cleanKey.length >= 20) {
          "Please paste a valid Google AI Studio API key."
        }
        val conn =
          (URL(REST_MODELS_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("x-goog-api-key", cleanKey)
          }
        try {
          val code = conn.responseCode
          if (code !in 200..299) {
            val errBody =
              conn.errorStream?.let { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
              }.orEmpty()
            val msg =
              runCatching {
                JSONObject(errBody).optJSONObject("error")?.optString("message")
              }.getOrNull().orEmpty()
            throw IllegalStateException(
              msg.ifBlank { "Google AI Studio rejected this key (HTTP $code)." },
            )
          }
        } finally {
          conn.disconnect()
        }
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
            "Always reply naturally in clear, polite, conversational Urdu (prefer Urdu script unless user explicitly asks for Roman Urdu)."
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
        You are $assistantName, an intelligent personal AI voice & device assistant for $userName.
        Persona style (${mood.label}): ${mood.systemInstruction}
        $langGuidance
        Live phone telemetry: Battery $batteryPercent%.
        Keep voice-friendly replies clear, warm, concise, and genuinely helpful.
        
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

      if (userApiKey.isNotBlank()) {
        streamWithUserRestKey(apiKey = userApiKey.trim(), prompt = prompt, bitmap = null, collector = this)
      } else {
        val buffer = StringBuilder()
        withTimeout(60_000L) {
          chatModel.generateContentStream(prompt).collect { chunk ->
            val delta = chunk.text.orEmpty()
            if (delta.isNotEmpty()) {
              buffer.append(delta)
              emit(buffer.toString())
            }
          }
        }
        if (buffer.isBlank()) {
          throw IllegalStateException("Gemini returned an empty response.")
        }
      }
    }.flowOn(Dispatchers.IO)

  fun streamVisualScan(
    bitmap: Bitmap,
    question: String,
    userName: String,
    assistantName: String,
    userApiKey: String = "",
  ): Flow<String> =
    flow {
      val safeQuestion =
        question.trim().ifEmpty {
          "Analyze what is visible in this image clearly, extract any key text or objects, and suggest helpful next steps."
        }
      val fullPrompt = "You are $assistantName helping $userName. $safeQuestion"
      if (userApiKey.isNotBlank()) {
        streamWithUserRestKey(apiKey = userApiKey.trim(), prompt = fullPrompt, bitmap = bitmap, collector = this)
      } else {
        val buffer = StringBuilder()
        withTimeout(60_000L) {
          chatModel
            .generateContentStream(
              content {
                image(bitmap)
                text(fullPrompt)
              },
            )
            .collect { chunk ->
              val delta = chunk.text.orEmpty()
              if (delta.isNotEmpty()) {
                buffer.append(delta)
                emit(buffer.toString())
              }
            }
        }
        if (buffer.isBlank()) {
          throw IllegalStateException("Visual analysis returned an empty response.")
        }
      }
    }.flowOn(Dispatchers.IO)

  fun streamWorkspacePrompt(
    prompt: String,
    userApiKey: String = "",
  ): Flow<String> =
    flow {
      try {
        if (userApiKey.isNotBlank()) {
          streamWithUserRestKey(apiKey = userApiKey.trim(), prompt = prompt, bitmap = null, collector = this)
        } else {
          val buffer = StringBuilder()
          withTimeout(60_000L) {
            chatModel.generateContentStream(prompt).collect { chunk ->
              val delta = chunk.text.orEmpty()
              if (delta.isNotEmpty()) {
                buffer.append(delta)
                emit(buffer.toString())
              }
            }
          }
          if (buffer.isBlank()) {
            throw IllegalStateException("Workspace generation returned an empty response.")
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Workspace AI generation failed", e)
        throw e
      }
    }.flowOn(Dispatchers.IO)

  private suspend fun streamWithUserRestKey(
    apiKey: String,
    prompt: String,
    bitmap: Bitmap?,
    collector: FlowCollector<String>,
  ) {
    val parts = JSONArray().apply {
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

    withTimeout(60_000L) {
      val conn =
        (URL(REST_STREAM_URL).openConnection() as HttpURLConnection).apply {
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
          val errBody =
            conn.errorStream?.let { stream ->
              BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            }.orEmpty()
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
          throw IllegalStateException("Gemini returned an empty response.")
        }
      } finally {
        conn.disconnect()
      }
    }
  }
}
