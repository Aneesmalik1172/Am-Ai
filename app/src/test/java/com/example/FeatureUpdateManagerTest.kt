package com.example.domain

import com.example.data.DEFAULT_GITHUB_REPO_SLUG
import com.example.data.FeatureUpdateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
