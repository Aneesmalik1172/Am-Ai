package com.example.service

import com.example.data.VoiceProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class CloudVoiceServiceTest {
  @Test
  fun `infers voice provider from common api key prefixes`() {
    assertEquals(VoiceProvider.OPENAI_TTS, CloudVoiceService.inferProviderFromKey("sk-proj-1234567890abcdef"))
    assertEquals(VoiceProvider.ELEVENLABS, CloudVoiceService.inferProviderFromKey("sk_1234567890abcdef"))
    assertEquals(VoiceProvider.GOOGLE_CLOUD_TTS, CloudVoiceService.inferProviderFromKey("AIzaSyDummyTestKey12345"))
    assertNull(CloudVoiceService.inferProviderFromKey("unknown-key-format"))
    assertNull(CloudVoiceService.inferProviderFromKey("   "))
  }

  @Test
  fun `sanitizes placeholder secret strings to empty`() {
    assertEquals("", CloudVoiceService.sanitizeConfiguredKey(null))
    assertEquals("", CloudVoiceService.sanitizeConfiguredKey("  "))
    assertEquals("", CloudVoiceService.sanitizeConfiguredKey("your_elevenlabs_api_key_here"))
    assertEquals("", CloudVoiceService.sanitizeConfiguredKey("ELEVENLABS_API_KEY_DEFAULT_VALUE"))
    assertEquals("sk_custom_test_123", CloudVoiceService.sanitizeConfiguredKey("  sk_custom_test_123  "))
  }

  @Test
  fun `default voice engine status uses local tts without fallback`() {
    val status = VoiceEngineStatus()
    assertEquals(ActiveVoiceEngineMode.LOCAL_TTS, status.mode)
    assertEquals(VoiceProvider.LOCAL_DEFAULT, status.configuredProvider)
    assertFalse(status.fallbackActive)
    assertNull(status.fallbackReason)
  }
}
