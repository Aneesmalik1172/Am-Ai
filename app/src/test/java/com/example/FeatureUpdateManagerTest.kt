package com.example.domain

import com.example.data.DEFAULT_GITHUB_REPO_SLUG
import com.example.data.FeatureUpdateManager
import com.example.data.FeatureUpdateOutcome
import com.example.data.GitHubReleaseInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureUpdateManagerTest {
  @Test
  fun `normalizes valid github repo inputs to owner slash repo`() {
    assertEquals("aneesmalik/am-ai", FeatureUpdateManager.normalizeGithubRepoSlug("aneesmalik/am-ai"))
    assertEquals(
      "aneesmalik/am-ai",
      FeatureUpdateManager.normalizeGithubRepoSlug("https://github.com/aneesmalik/am-ai"),
    )
    assertEquals(
      "aneesmalik/am-ai",
      FeatureUpdateManager.normalizeGithubRepoSlug("https://github.com/aneesmalik/am-ai.git"),
    )
    assertEquals(
      "aneesmalik/am-ai",
      FeatureUpdateManager.normalizeGithubRepoSlug("https://github.com/aneesmalik/am-ai/releases"),
    )
    assertEquals(
      DEFAULT_GITHUB_REPO_SLUG,
      FeatureUpdateManager.normalizeGithubRepoSlug(DEFAULT_GITHUB_REPO_SLUG),
    )
  }

  @Test
  fun `rejects invalid or blank github repo slugs`() {
    assertNull(FeatureUpdateManager.normalizeGithubRepoSlug(""))
    assertNull(FeatureUpdateManager.normalizeGithubRepoSlug("   "))
    assertNull(FeatureUpdateManager.normalizeGithubRepoSlug("only-one-part"))
    assertNull(FeatureUpdateManager.normalizeGithubRepoSlug("bad user/repo"))
  }

  @Test
  fun `extracts ci build versionCode from release tag`() {
    assertEquals(15L, FeatureUpdateManager.extractBuildVersionCode("debug-apk-build-14-1"))
    assertEquals(2L, FeatureUpdateManager.extractBuildVersionCode("debug-apk-build-1"))
    assertNull(FeatureUpdateManager.extractBuildVersionCode("v1.0.0"))
  }

  @Test
  fun `formats display versions and compares semantic tuples`() {
    assertEquals("1.0.14", FeatureUpdateManager.formatReleaseDisplayVersion("debug-apk-build-14-1"))
    assertEquals("1.4.0", FeatureUpdateManager.formatReleaseDisplayVersion("v1.4.0"))
    assertTrue(FeatureUpdateManager.isVersionNewer("1.0.14", "1.0"))
    assertTrue(FeatureUpdateManager.isVersionNewer("1.4.0", "1.3.0"))
    assertFalse(FeatureUpdateManager.isVersionNewer("1.0.3", "1.0.3"))
  }

  @Test
  fun `extracts clean bullet points for update bottom sheet`() {
    val release =
      GitHubReleaseInfo(
        tagName = "debug-apk-build-7-1",
        title = "Build #7",
        notes = "## What's Changed\n- Clear voice engine improvements\n* Faster startup\nhttps://github.com/example",
        htmlUrl = "https://github.com/Aneesmalik1172/Am-Ai/releases/tag/debug-apk-build-7-1",
        apkDownloadUrl = "https://github.com/Aneesmalik1172/Am-Ai/releases/download/debug-apk-build-7-1/app-debug.apk",
        apkAssetName = "app-debug.apk",
      )
    val pack = FeatureUpdateOutcome(version = 4, releaseNotes = "Added offline command shortcuts", newRoutines = emptyList())
    val bullets =
      FeatureUpdateManager.buildChangelogBullets(
        release = release,
        pack = pack,
        hasPackUpdate = true,
        commit = null,
        build = null,
      )
    assertEquals(
      listOf("Clear voice engine improvements", "Faster startup", "Added offline command shortcuts"),
      bullets,
    )
  }
}
