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
  fun `default voice engine status uses local tts without fallback`() {
    val status = VoiceEngineStatus()
    assertEquals(ActiveVoiceEngineMode.LOCAL_TTS, status.mode)
    assertEquals(VoiceProvider.LOCAL_DEFAULT, status.configuredProvider)
    assertFalse(status.fallbackActive)
    assertNull(status.fallbackReason)
  }
}
