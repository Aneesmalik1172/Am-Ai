package com.example.data

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class FeaturePackRoutine(
  val name: String,
  val triggerPhrase: String,
  val stepsSummary: String,
  val commandType: RoutineCommandType,
  val targetValue: String,
)

data class FeatureUpdateOutcome(
  val version: Int,
  val releaseNotes: String,
  val newRoutines: List<FeaturePackRoutine>,
)

/**
 * Policy-compliant in-app feature & content sync manager.
 * Fetches non-executable JSON feature packs (new voice routines, prompt templates, and release notes)
 * so new AI capabilities arrive without requiring a full APK reinstall or dynamic binary loading.
 */
object FeatureUpdateManager {
  suspend fun downloadFeaturePack(manifestUrl: String): Result<FeatureUpdateOutcome> =
    withContext(Dispatchers.IO) {
      runCatching {
        val cleanUrl = manifestUrl.trim()
        if (cleanUrl.isBlank()) {
          // Apply curated built-in feature pack sync when no external manifest URL is set
          builtInLatestPack()
        } else {
          require(cleanUrl.startsWith("https://")) {
            "Feature pack URL must use HTTPS."
          }
          val conn = (URL(cleanUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/json")
          }
          try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body =
              BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
            if (code !in 200..299) {
              throw IllegalStateException("Update server returned HTTP $code")
            }
            parseManifestJson(body)
          } finally {
            conn.disconnect()
          }
        }
      }
    }

  private fun parseManifestJson(jsonText: String): FeatureUpdateOutcome {
    val root = JSONObject(jsonText)
    val version = root.optInt("version", 2)
    val notes = root.optString("releaseNotes", "Synced latest AI voice routines & features.")
    val routinesArray = root.optJSONArray("routines") ?: JSONArray()
    val routines = mutableListOf<FeaturePackRoutine>()
    for (i in 0 until routinesArray.length()) {
      val obj = routinesArray.optJSONObject(i) ?: continue
      val name = obj.optString("name").trim()
      val trigger = obj.optString("triggerPhrase").trim()
      if (name.isBlank() || trigger.isBlank()) continue
      val cmdType =
        enumValues<RoutineCommandType>().firstOrNull {
          it.name == obj.optString("commandType").trim()
        } ?: RoutineCommandType.AI_PROMPT
      routines.add(
        FeaturePackRoutine(
          name = name,
          triggerPhrase = trigger,
          stepsSummary = obj.optString("stepsSummary", "Downloaded AI shortcut"),
          commandType = cmdType,
          targetValue = obj.optString("targetValue", trigger),
        ),
      )
    }
    return FeatureUpdateOutcome(
      version = version,
      releaseNotes = notes,
      newRoutines = routines,
    )
  }

  private fun builtInLatestPack(): FeatureUpdateOutcome {
    return FeatureUpdateOutcome(
      version = 2,
      releaseNotes =
        "Pack v2 Synced: Urdu Hands-Free WhatsApp Auto-Message, Google Voice Search, Background Orb Mode & 22 AI Moods enabled.",
      newRoutines =
        listOf(
          FeaturePackRoutine(
            name = "Urdu Daily News & Weather",
            triggerPhrase = "Aaj ki khabrein sunao",
            stepsSummary = "Instant Urdu briefing on weather, top focus & daily schedule",
            commandType = RoutineCommandType.AI_PROMPT,
            targetValue = "Mujhe aaj ka mukhtasar Urdu briefing aur focus plan batayein.",
          ),
          FeaturePackRoutine(
            name = "Evening Dua & Relax",
            triggerPhrase = "Shaam ki dua",
            stepsSummary = "Switch to peaceful Islamic & calm evening guidance",
            commandType = RoutineCommandType.AI_PROMPT,
            targetValue = "Shaam ke liye ek khoobsurat dua aur sukoon bhari baat batayein.",
          ),
        ),
    )
  }
}
