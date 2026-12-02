package com.example.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceCommandParserTest {
  @Test
  fun `parses app launch in English and Hinglish`() {
    assertEquals(DeviceAction.OpenApp("WhatsApp"), DeviceCommandParser.parse("Open WhatsApp"))
    assertEquals(DeviceAction.OpenApp("YouTube"), DeviceCommandParser.parse("YouTube kholo"))
  }

  @Test
  fun `parses background mode and stop hands-free commands`() {
    assertEquals(DeviceAction.GoToBackground, DeviceCommandParser.parse("Background mein jao"))
    assertEquals(DeviceAction.GoToBackground, DeviceCommandParser.parse("Background pe jao"))
    assertEquals(DeviceAction.GoToBackground, DeviceCommandParser.parse("Please go to background"))
    assertEquals(DeviceAction.GoToBackground, DeviceCommandParser.parse("بیک گراؤنڈ میں جاؤ"))
    assertEquals(DeviceAction.GoToBackground, DeviceCommandParser.parse("بیک گراؤنڈ پہ جاؤ"))
    assertEquals(DeviceAction.StopHandsFree, DeviceCommandParser.parse("Chup ho jao"))
    assertEquals(DeviceAction.StopHandsFree, DeviceCommandParser.parse("stop listening"))
  }

  @Test
  fun `parses compound background plus WhatsApp commands`() {
    val actions = DeviceCommandParser.parseAll("Background pe jao aur WhatsApp kholo")
    assertEquals(listOf(DeviceAction.GoToBackground, DeviceAction.OpenApp("WhatsApp")), actions)

    val urActions = DeviceCommandParser.parseAll("بیک گراؤنڈ پہ جاؤ اور واٹس ایپ کھولو")
    assertEquals(listOf(DeviceAction.GoToBackground, DeviceAction.OpenApp("واٹس ایپ")), urActions)

    val goAndSearch = DeviceCommandParser.parseAll("Go to background and open YouTube")
    assertEquals(listOf(DeviceAction.GoToBackground, DeviceAction.OpenApp("YouTube")), goAndSearch)
  }

  @Test
  fun `parses Urdu and Hinglish WhatsApp and Google search commands`() {
    assertEquals(
      DeviceAction.SendWhatsAppDraft("Ali", "Assalam o Alaikum"),
      DeviceCommandParser.parse("WhatsApp open karke Ali ko message karo Assalam o Alaikum"),
    )
    assertEquals(
      DeviceAction.WebSearch("Pakistan cricket schedule", onYouTube = false),
      DeviceCommandParser.parse("Google open karke Pakistan cricket schedule search karo"),
    )
  }

  @Test
  fun `parses alarm timer battery and flashlight`() {
    val alarm = DeviceCommandParser.parse("Set alarm for 7:30 am")
    assertEquals(DeviceAction.SetAlarm(7, 30, "AM AI Alarm"), alarm)

    val timer = DeviceCommandParser.parse("Set timer for 5 minutes")
    assertEquals(DeviceAction.SetTimer(300, "AM AI Timer"), timer)

    assertEquals(DeviceAction.CheckBattery, DeviceCommandParser.parse("Check battery"))
    assertEquals(DeviceAction.CheckBattery, DeviceCommandParser.parse("Battery kitni hai"))

    assertEquals(DeviceAction.ToggleFlashlight(true), DeviceCommandParser.parse("Turn flashlight on"))
    assertEquals(DeviceAction.ToggleFlashlight(false), DeviceCommandParser.parse("Torch band karo"))
  }

  @Test
  fun `parses memory fact and communication intents`() {
    val fact = DeviceCommandParser.parse("AM, remember my car plate is ABC-123")
    assertTrue(fact is DeviceAction.RememberFact)
    assertEquals("my car plate is ABC-123", (fact as DeviceAction.RememberFact).factText)

    assertEquals(DeviceAction.CallContact("Ali"), DeviceCommandParser.parse("Call Ali"))
    assertEquals(
      DeviceAction.SendWhatsAppDraft("Mom", "Reached home"),
      DeviceCommandParser.parse("Send WhatsApp to Mom saying Reached home"),
    )
    assertEquals(
      DeviceAction.SendSmsDraft("Ahmed", "Running late"),
      DeviceCommandParser.parse("Send SMS to Ahmed saying Running late"),
    )
  }

  @Test
  fun `parses accessibility notification sms and system setting controls`() {
    assertEquals(DeviceAction.ReadScreen, DeviceCommandParser.parse("Read my screen"))
    assertEquals(DeviceAction.TapOnScreen("Send"), DeviceCommandParser.parse("Tap Send"))
    assertEquals(
      DeviceAction.TypeOnScreen("Hello there", autoSend = true),
      DeviceCommandParser.parse("Type Hello there and send"),
    )
    assertEquals(DeviceAction.ScrollScreen(forward = true), DeviceCommandParser.parse("Scroll down"))
    assertEquals(DeviceAction.ReadNotifications, DeviceCommandParser.parse("Read my notifications"))
    assertEquals(DeviceAction.ReadSmsInbox, DeviceCommandParser.parse("Read my SMS"))
    assertEquals(DeviceAction.SetBrightness(80), DeviceCommandParser.parse("Set brightness to 80%"))
    assertEquals(DeviceAction.ToggleDnd(true), DeviceCommandParser.parse("Turn on Do Not Disturb"))
  }

  @Test
  fun `returns null for open conversational chat`() {
    assertNull(DeviceCommandParser.parse("Explain quantum computing in simple words"))
  }
}
