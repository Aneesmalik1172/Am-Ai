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

data class GitHubReleaseInfo(
  val tagName: String,
  val title: String,
  val notes: String,
  val htmlUrl: String,
  val apkDownloadUrl: String,
  val apkAssetName: String,
  val apkSizeBytes: Long = 0L,
  val publishedAt: String = "",
)

data class UpdateCheckResult(
  val packOutcome: FeatureUpdateOutcome,
  val latestRelease: GitHubReleaseInfo?,
)

/**
 * Policy-compliant in-app feature & GitHub update manager.
 * - Syncs non-executable JSON feature packs (`am_updates.json` from GitHub main or built-in pack)
 *   directly inside the app with no APK reinstall required.
 * - Checks GitHub Releases API (`releases/latest`) for new APK builds and opens the release page
 *   in the system browser via zero-permission `Intent.ACTION_VIEW`.
 */
object FeatureUpdateManager {
  private val SLUG_REGEX = Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")

  fun normalizeGithubRepoSlug(rawInput: String): String? {
    var cleaned = rawInput.trim()
    if (cleaned.isEmpty()) return null
    cleaned =
      cleaned
        .removePrefix("https://github.com/")
        .removePrefix("http://github.com/")
        .removePrefix("github.com/")
        .trim('/')
    val queryIdx = cleaned.indexOfAny(charArrayOf('?', '#'))
    if (queryIdx >= 0) cleaned = cleaned.substring(0, queryIdx).trim('/')
    val segments = cleaned.split('/').filter { it.isNotBlank() }
    if (segments.size < 2) return null
    val owner = segments[0]
    val repo = segments[1].removeSuffix(".git")
    val slug = "$owner/$repo"
    return if (SLUG_REGEX.matches(slug)) slug else null
  }

  suspend fun checkForUpdates(
    manifestUrl: String,
    githubRepoSlug: String,
  ): Result<UpdateCheckResult> =
    withContext(Dispatchers.IO) {
      runCatching {
        val builtIn = builtInLatestPack()
        val normalizedSlug = normalizeGithubRepoSlug(githubRepoSlug)

        var chosenPack = builtIn
        val cleanManifestUrl = manifestUrl.trim()
        if (cleanManifestUrl.isNotBlank()) {
          require(cleanManifestUrl.startsWith("https://")) {
            "Feature pack URL must use HTTPS."
          }
          val remote = fetchManifestFromUrl(cleanManifestUrl)
          if (remote.version >= chosenPack.version) chosenPack = remote
        } else if (normalizedSlug != null) {
          val mainManifest =
            tryFetchOptionalManifest("https://raw.githubusercontent.com/$normalizedSlug/main/am_updates.json")
              ?: tryFetchOptionalManifest("https://raw.githubusercontent.com/$normalizedSlug/master/am_updates.json")
          if (mainManifest != null && mainManifest.version >= chosenPack.version) {
            chosenPack = mainManifest
          }
        }

        val releaseInfo =
          if (normalizedSlug != null) {
            fetchLatestGithubRelease(normalizedSlug)
          } else {
            null
          }

        UpdateCheckResult(
          packOutcome = chosenPack,
          latestRelease = releaseInfo,
        )
      }
    }

  suspend fun downloadFeaturePack(manifestUrl: String): Result<FeatureUpdateOutcome> =
    withContext(Dispatchers.IO) {
      runCatching {
        val cleanUrl = manifestUrl.trim()
        if (cleanUrl.isBlank()) {
          builtInLatestPack()
        } else {
          require(cleanUrl.startsWith("https://")) {
            "Feature pack URL must use HTTPS."
          }
          fetchManifestFromUrl(cleanUrl)
        }
      }
    }

  private fun fetchManifestFromUrl(url: String): FeatureUpdateOutcome {
    val conn =
      (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = 12_000
        readTimeout = 12_000
        setRequestProperty("Accept", "application/json")
        setRequestProperty("Cache-Control", "no-cache")
      }
    try {
      val code = conn.responseCode
      val stream = if (code in 200..299) conn.inputStream else conn.errorStream
      val body =
        stream?.let {
          BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { reader -> reader.readText() }
        }.orEmpty()
      if (code !in 200..299) {
        throw IllegalStateException("Update server returned HTTP $code")
      }
      return parseManifestJson(body)
    } finally {
      conn.disconnect()
    }
  }

  private fun tryFetchOptionalManifest(url: String): FeatureUpdateOutcome? {
    return runCatching {
      val conn =
        (URL(url).openConnection() as HttpURLConnection).apply {
          requestMethod = "GET"
          connectTimeout = 10_000
          readTimeout = 10_000
          setRequestProperty("Accept", "application/json")
          setRequestProperty("Cache-Control", "no-cache")
        }
      try {
        val code = conn.responseCode
        if (code == HttpURLConnection.HTTP_NOT_FOUND) return@runCatching null
        if (code !in 200..299) return@runCatching null
        val body =
          BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        parseManifestJson(body)
      } finally {
        conn.disconnect()
      }
    }.getOrNull()
  }

  private fun fetchLatestGithubRelease(slug: String): GitHubReleaseInfo? {
    val apiUrl = "https://api.github.com/repos/$slug/releases/latest"
    val conn =
      (URL(apiUrl).openConnection() as HttpURLConnection).apply {
        requestMethod = "GET"
        connectTimeout = 12_000
        readTimeout = 12_000
        setRequestProperty("Accept", "application/vnd.github+json")
        setRequestProperty("User-Agent", "AMAI-Android-Updater")
      }
    try {
      val code = conn.responseCode
      if (code == HttpURLConnection.HTTP_NOT_FOUND) {
        return null
      }
      val stream = if (code in 200..299) conn.inputStream else conn.errorStream
      val body =
        stream?.let {
          BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { reader -> reader.readText() }
        }.orEmpty()
      if (code !in 200..299) {
        throw IllegalStateException("GitHub Releases returned HTTP $code")
      }
      return parseGithubLatestRelease(body)
    } finally {
      conn.disconnect()
    }
  }

  fun parseGithubLatestRelease(jsonText: String): GitHubReleaseInfo? {
    val root = JSONObject(jsonText)
    val tag = root.optString("tag_name").trim()
    if (tag.isEmpty()) return null
    val title = root.optString("name").trim().ifEmpty { tag }
    val notes = root.optString("body").trim()
    val htmlUrl = root.optString("html_url").trim()
    val publishedAt = root.optString("published_at").trim()
    val assets = root.optJSONArray("assets") ?: JSONArray()
    var apkUrl = ""
    var apkName = ""
    var apkSize = 0L
    for (i in 0 until assets.length()) {
      val asset = assets.optJSONObject(i) ?: continue
      val name = asset.optString("name").trim()
      val dl = asset.optString("browser_download_url").trim()
      if (name.endsWith(".apk", ignoreCase = true) && dl.startsWith("https://")) {
        apkName = name
        apkUrl = dl
        apkSize = asset.optLong("size", 0L).coerceAtLeast(0L)
        break
      }
    }
    return GitHubReleaseInfo(
      tagName = tag,
      title = title,
      notes = notes,
      htmlUrl = htmlUrl,
      apkDownloadUrl = apkUrl,
      apkAssetName = apkName,
      apkSizeBytes = apkSize,
      publishedAt = publishedAt,
    )
  }

  fun parseManifestJson(jsonText: String): FeatureUpdateOutcome {
    val root = JSONObject(jsonText)
    val version = root.optInt("version", 3)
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
      version = 3,
      releaseNotes =
        "Pack v3 Synced: Gemini 3.5 Flash-Lite AI engine, pure Pakistani Urdu Hey-Google voice & compound device commands.",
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
