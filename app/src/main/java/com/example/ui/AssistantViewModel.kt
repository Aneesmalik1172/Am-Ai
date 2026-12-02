package com.example.ui

import android.app.Application
import android.graphics.Bitmap
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.AssistantMood
import com.example.data.AssistantPreferences
import com.example.data.AssistantRepository
import com.example.data.BatteryStatus
import com.example.data.ChatMessage
import com.example.data.FeatureUpdateManager
import com.example.data.GeminiAssistantService
import com.example.data.MemoryItem
import com.example.data.MemoryTab
import com.example.data.MessageRole
import com.example.data.PermissionStatusSnapshot
import com.example.data.PreferencesRepository
import com.example.data.RoutineCommandType
import com.example.data.TtsVoiceStyle
import com.example.data.VoiceLanguage
import com.example.data.VoiceRoutine
import com.example.domain.DeviceAction
import com.example.domain.DeviceCommandParser
import com.example.domain.LicenseManager
import com.example.domain.LicenseUiStatus
import com.example.domain.LicenseVerificationResult
import com.example.domain.SystemPanelType
import com.example.service.AssistantForegroundService
import com.example.service.DeviceCommandExecutor
import com.example.service.VoiceController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val TAG = "AssistantViewModel"

class AssistantViewModel(application: Application) : AndroidViewModel(application) {
  private val appContext = application.applicationContext
  private val repository = AssistantRepository(appContext)
  private val prefsRepository = PreferencesRepository(appContext)
  private val geminiService = GeminiAssistantService()
  private val commandExecutor = DeviceCommandExecutor(appContext)
  val voiceController = VoiceController(appContext)

  val preferences: StateFlow<AssistantPreferences> =
    prefsRepository.preferences.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5_000L),
      initialValue = AssistantPreferences(),
    )

  private val _nowMs = MutableStateFlow(System.currentTimeMillis())

  val licenseStatus: StateFlow<LicenseUiStatus> =
    combine(preferences, _nowMs) { prefs, now ->
      LicenseManager.evaluateStatus(prefs, now)
    }.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5_000L),
      initialValue = LicenseManager.evaluateStatus(AssistantPreferences()),
    )

  val messages: StateFlow<List<ChatMessage>> =
    repository.observeMessages().stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5_000L),
      initialValue = emptyList(),
    )

  val memories: StateFlow<List<MemoryItem>> =
    repository.observeMemories().stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5_000L),
      initialValue = emptyList(),
    )

  val routines: StateFlow<List<VoiceRoutine>> =
    repository.observeRoutines().stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5_000L),
      initialValue = emptyList(),
    )

  val isListening: StateFlow<Boolean> = voiceController.isListening
  val isSpeaking: StateFlow<Boolean> = voiceController.isSpeaking
  val partialTranscript: StateFlow<String> = voiceController.partialTranscript
  val voiceAmplitude: StateFlow<Float> = voiceController.voiceAmplitude
  val usingGoogleTts: StateFlow<Boolean> = voiceController.usingGoogleTts
  val capturedNotifications = com.example.service.AmNotificationListenerService.notifications
  val accessibilityConnected = com.example.service.AmAccessibilityService.isConnected

  fun openGoogleUrduVoiceInstaller() {
    voiceController.openGoogleUrduVoiceInstaller()
  }

  private val _batteryStatus = MutableStateFlow(commandExecutor.readBatteryStatus())
  val batteryStatus: StateFlow<BatteryStatus> = _batteryStatus.asStateFlow()

  private val _permissions = MutableStateFlow(commandExecutor.readPermissionSnapshot())
  val permissions: StateFlow<PermissionStatusSnapshot> = _permissions.asStateFlow()

  private val _streamingReply = MutableStateFlow<String?>(null)
  val streamingReply: StateFlow<String?> = _streamingReply.asStateFlow()

  private val _isGenerating = MutableStateFlow(false)
  val isGenerating: StateFlow<Boolean> = _isGenerating.asStateFlow()

  private val _aiError = MutableStateFlow<String?>(null)
  val aiError: StateFlow<String?> = _aiError.asStateFlow()

  private val _statusBanner = MutableStateFlow<String?>(null)
  val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

  private val _scanStreamingText = MutableStateFlow("")
  val scanStreamingText: StateFlow<String> = _scanStreamingText.asStateFlow()

  private val _scanLoading = MutableStateFlow(false)
  val scanLoading: StateFlow<Boolean> = _scanLoading.asStateFlow()

  private val _scanError = MutableStateFlow<String?>(null)
  val scanError: StateFlow<String?> = _scanError.asStateFlow()

  private val _workspaceOutput = MutableStateFlow("")
  val workspaceOutput: StateFlow<String> = _workspaceOutput.asStateFlow()

  private val _workspaceLoading = MutableStateFlow(false)
  val workspaceLoading: StateFlow<Boolean> = _workspaceLoading.asStateFlow()

  private val _workspaceError = MutableStateFlow<String?>(null)
  val workspaceError: StateFlow<String?> = _workspaceError.asStateFlow()

  private val _moveToBackgroundSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
  val moveToBackgroundSignal: SharedFlow<Unit> = _moveToBackgroundSignal.asSharedFlow()

  @Volatile private var handsFreeSessionActive = false
  @Volatile private var sessionGreetingPlayed = false
  @Volatile private var consecutiveIdleRetries = 0

  init {
    viewModelScope.launch {
      try {
        val computedUid = LicenseManager.computeDeviceUid(appContext)
        prefsRepository.ensureDeviceUidAndTrial(computedUid, System.currentTimeMillis())
      } catch (e: Exception) {
        Log.e(TAG, "Failed to initialize preferences/UID on startup", e)
      }
      try {
        repository.seedDefaultRoutinesIfEmpty()
      } catch (e: Exception) {
        Log.e(TAG, "Failed to seed default routines on startup", e)
      }
      refreshDeviceStatus()
    }
    viewModelScope.launch {
      while (isActive) {
        delay(1_000L)
        _nowMs.value = System.currentTimeMillis()
      }
    }
  }

  fun refreshDeviceStatus() {
    try {
      _batteryStatus.value = commandExecutor.readBatteryStatus()
      _permissions.value = commandExecutor.readPermissionSnapshot()
      val prefs = preferences.value
      if (prefs.backgroundServiceEnabled && _permissions.value.microphoneGranted) {
        AssistantForegroundService.syncService(
          context = appContext,
          enabled = true,
          showOverlay = prefs.floatingOverlayEnabled && _permissions.value.overlayGranted,
        )
      }
    } catch (e: Exception) {
      Log.w(TAG, "refreshDeviceStatus warning: ${e.message}")
    }
  }

  fun clearCapturedNotifications() {
    com.example.service.AmNotificationListenerService.clearCaptured()
  }

  fun startVoiceCapture(resetRetries: Boolean = true) {
    refreshDeviceStatus()
    val status = LicenseManager.evaluateStatus(preferences.value, System.currentTimeMillis())
    if (!status.isLicensedActive && !status.isTrialActive) {
      _aiError.value = "24-hour free trial expired. Please activate your license key to continue."
      return
    }
    if (!_permissions.value.microphoneGranted) {
      _aiError.value = "Please grant Microphone permission first to speak with ${preferences.value.assistantName}."
      return
    }
    if (resetRetries) {
      consecutiveIdleRetries = 0
    }
    _aiError.value = null
    handsFreeSessionActive = preferences.value.handsFreeAutoListen
    voiceController.startListening(
      language = preferences.value.voiceLanguage,
      onResult = { transcript ->
        consecutiveIdleRetries = 0
        if (transcript.isNotBlank()) {
          submitCommandOrChat(transcript, fromVoice = true)
        }
      },
      onError = { msg, retryable ->
        if (retryable && handsFreeSessionActive && _permissions.value.microphoneGranted) {
          consecutiveIdleRetries++
          val backoffMs = if (consecutiveIdleRetries <= 3) 300L else 950L
          viewModelScope.launch {
            delay(backoffMs)
            if (handsFreeSessionActive && !_isGenerating.value && !voiceController.isSpeaking.value) {
              startVoiceCapture(resetRetries = false)
            }
          }
        } else {
          handsFreeSessionActive = false
          if (!retryable) {
            _statusBanner.value = msg
          }
        }
      },
    )
  }

  fun resumeHandsFreeIfNeeded() {
    refreshDeviceStatus()
    val prefs = preferences.value
    if (
      prefs.onboardingCompleted &&
        prefs.handsFreeAutoListen &&
        sessionGreetingPlayed &&
        _permissions.value.microphoneGranted &&
        !voiceController.isListening.value &&
        !voiceController.isSpeaking.value &&
        !_isGenerating.value
    ) {
      handsFreeSessionActive = true
      startVoiceCapture(resetRetries = true)
    }
  }

  fun stopVoiceCapture() {
    handsFreeSessionActive = false
    voiceController.stopListening()
  }

  fun stopSpeaking() {
    handsFreeSessionActive = false
    voiceController.stopSpeaking()
  }

  fun triggerAutoStartGreetingIfNeeded() {
    if (sessionGreetingPlayed) return
    sessionGreetingPlayed = true
    viewModelScope.launch {
      // Wait for DataStore preferences to load user's real saved name & assistant name
      val prefs = prefsRepository.preferences.first()
      refreshDeviceStatus()
      val status = LicenseManager.evaluateStatus(prefs, System.currentTimeMillis())
      if (!status.isLicensedActive && !status.isTrialActive) {
        _aiError.value = "Your 24-hour free trial has ended. Tap Activate above to unlock AM AI."
        return@launch
      }
      handsFreeSessionActive = prefs.handsFreeAutoListen && _permissions.value.microphoneGranted
      val greeting =
        when (prefs.voiceLanguage) {
          VoiceLanguage.URDU ->
            "السلام علیکم ${prefs.userName}۔ میں آپ کا اسسٹنٹ ${prefs.assistantName} ہوں۔ بتائیں، میں آپ کے لیے کیا کروں؟"
          VoiceLanguage.HINDI ->
            "नमस्ते ${prefs.userName}। मैं आपका एआई असिस्टेंट ${prefs.assistantName} हूँ। बताइए मैं आपकी क्या मदद कर सकता हूँ?"
          VoiceLanguage.ARABIC ->
            "السلام عليكم ${prefs.userName}. أنا مساعدك الذكي ${prefs.assistantName}. كيف يمكنني مساعدتك الآن؟"
          VoiceLanguage.PUNJABI ->
            "السلام علیکم ${prefs.userName}۔ میں تہاڈا اے آئی اسسٹنٹ ${prefs.assistantName} آں، دسو میں تہاڈی کی مدد کر سکدا آں؟"
          VoiceLanguage.ENGLISH_HINGLISH ->
            "Assalam o Alaikum ${prefs.userName}. I am your AI assistant ${prefs.assistantName}. How can I help you today?"
        }
      _statusBanner.value = "${prefs.assistantName} ready · Speak anytime"
      voiceController.speak(
        text = greeting,
        language = prefs.voiceLanguage,
        speed = prefs.ttsSpeed,
        pitch = prefs.ttsPitch,
        voiceStyle = prefs.ttsVoiceStyle,
        muted = prefs.ttsMuted,
        onDone = {
          if (handsFreeSessionActive && _permissions.value.microphoneGranted) {
            startVoiceCapture()
          }
        },
        onBargeIn = {
          if (handsFreeSessionActive && _permissions.value.microphoneGranted) {
            startVoiceCapture()
          }
        },
      )
    }
  }

  fun speakText(text: String) {
    val prefs = preferences.value
    voiceController.speak(
      text = text,
      language = prefs.voiceLanguage,
      speed = prefs.ttsSpeed,
      pitch = prefs.ttsPitch,
      voiceStyle = prefs.ttsVoiceStyle,
      muted = false,
    )
  }

  fun speakGuideText(text: String) {
    val prefs = preferences.value
    voiceController.speak(
      text = text,
      language = prefs.voiceLanguage,
      speed = prefs.ttsSpeed,
      pitch = prefs.ttsPitch,
      voiceStyle = prefs.ttsVoiceStyle,
      muted = false,
    )
  }

  fun clearBanner() {
    _statusBanner.value = null
  }

  fun clearAiError() {
    _aiError.value = null
  }

  fun submitCommandOrChat(rawText: String, fromVoice: Boolean = false) {
    val input = rawText.trim()
    if (input.isEmpty() || _isGenerating.value) return

    val status = LicenseManager.evaluateStatus(preferences.value, System.currentTimeMillis())
    if (!status.isLicensedActive && !status.isTrialActive) {
      _aiError.value = "24-hour free trial expired. Please activate AM AI with a license key."
      return
    }

    viewModelScope.launch {
      _aiError.value = null
      _isGenerating.value = true
      _streamingReply.value = ""

      val prefs = preferences.value
      val labelList = mutableListOf<String>()
      val noteList = mutableListOf<String>()
      var shouldMoveToBackground = false
      var launchedExternalActivity = false
      var shouldPauseHandsFree = false

      val matchedRoutine =
        routines.value.firstOrNull { r ->
          r.enabled &&
            (input.equals(r.triggerPhrase, ignoreCase = true) ||
              input.lowercase().contains(r.triggerPhrase.lowercase()))
        }

      if (matchedRoutine != null) {
        val result = executeRoutineInternal(matchedRoutine)
        labelList.add(result.first)
        noteList.add(result.second)
      } else {
        val parsedActions = DeviceCommandParser.parseAll(input)
        for (parsedAction in parsedActions) {
          when (parsedAction) {
            is DeviceAction.RememberFact -> {
              repository.addMemory(
                tab = MemoryTab.FACT,
                category = "Personal",
                title = parsedAction.factText.take(48),
                content = parsedAction.factText,
              )
            }
            is DeviceAction.GoToBackground -> {
              shouldMoveToBackground = true
              shouldPauseHandsFree = true
              prefsRepository.setBackgroundServiceEnabled(true)
              if (_permissions.value.overlayGranted) {
                prefsRepository.setFloatingOverlayEnabled(true)
              }
              AssistantForegroundService.syncService(
                context = appContext,
                enabled = true,
                showOverlay = _permissions.value.overlayGranted,
              )
            }
            is DeviceAction.StopHandsFree -> {
              shouldPauseHandsFree = true
              handsFreeSessionActive = false
            }
            is DeviceAction.OpenApp,
            is DeviceAction.SendWhatsAppDraft,
            is DeviceAction.SendSmsDraft,
            is DeviceAction.CallContact,
            is DeviceAction.WebSearch,
            is DeviceAction.OpenSystemPanel,
            is DeviceAction.SetAlarm,
            is DeviceAction.SetTimer,
            is DeviceAction.AddCalendarEvent, -> {
              launchedExternalActivity = true
            }
            else -> Unit
          }
          val exec = commandExecutor.execute(parsedAction)
          if (exec.actionLabel.isNotBlank()) labelList.add(exec.actionLabel)
          if (exec.assistantNote.isNotBlank()) noteList.add(exec.assistantNote)
        }
        if (labelList.isNotEmpty()) {
          _statusBanner.value = labelList.joinToString(" · ")
        }
      }

      if (shouldPauseHandsFree) {
        handsFreeSessionActive = false
      }

      val actionLabel = labelList.joinToString(" · ")
      val actionNote = noteList.joinToString(" ").ifBlank { null }

      repository.addMessage(role = MessageRole.USER, text = input, actionLabel = "")

      val continueListening =
        fromVoice && prefs.handsFreeAutoListen && !shouldPauseHandsFree && !shouldMoveToBackground
      voiceController.beginStreamingSpeech(
        language = prefs.voiceLanguage,
        speed = prefs.ttsSpeed,
        pitch = prefs.ttsPitch,
        voiceStyle = prefs.ttsVoiceStyle,
        muted = prefs.ttsMuted,
        onBargeIn = {
          if (prefs.handsFreeAutoListen && !shouldMoveToBackground && _permissions.value.microphoneGranted) {
            startVoiceCapture()
          }
        },
      )

      val buffer = StringBuilder()
      var spokenOffset = 0
      try {
        geminiService
          .streamAssistantReply(
            userInput = input,
            userName = prefs.userName,
            assistantName = prefs.assistantName,
            mood = prefs.mood,
            voiceLanguage = prefs.voiceLanguage,
            recentHistory = messages.value,
            savedMemories = memories.value,
            capturedNotifications = capturedNotifications.value,
            batteryPercent = batteryStatus.value.percent,
            executedActionNote = actionNote,
            userApiKey = prefs.userApiKey,
          )
          .collect { accumulated ->
            buffer.clear()
            buffer.append(accumulated)
            _streamingReply.value = accumulated

            // Speak each finished sentence immediately instead of buffering whole reply
            var scanFrom = spokenOffset
            while (scanFrom < accumulated.length) {
              val nextBreak = findSentenceBoundary(accumulated, scanFrom)
              if (nextBreak < 0) break
              val sentence = accumulated.substring(spokenOffset, nextBreak + 1).trim()
              if (sentence.isNotEmpty()) {
                voiceController.enqueueStreamingSentence(sentence)
              }
              spokenOffset = nextBreak + 1
              scanFrom = spokenOffset
            }
          }

        val finalReply = buffer.toString().trim()
        if (finalReply.isNotEmpty()) {
          if (spokenOffset < finalReply.length) {
            val tail = finalReply.substring(spokenOffset).trim()
            if (tail.isNotEmpty()) {
              voiceController.enqueueStreamingSentence(tail)
            }
          }
          repository.addMessage(
            role = MessageRole.ASSISTANT,
            text = finalReply,
            actionLabel = actionLabel,
          )
          voiceController.finishStreamingSpeech(fallbackFullText = finalReply) {
            if (shouldMoveToBackground && !launchedExternalActivity) {
              _moveToBackgroundSignal.tryEmit(Unit)
            } else if (continueListening && handsFreeSessionActive && _permissions.value.microphoneGranted) {
              startVoiceCapture()
            }
          }
        } else {
          voiceController.finishStreamingSpeech(fallbackFullText = "")
          _aiError.value = "Assistant returned an empty response."
          if (continueListening && _permissions.value.microphoneGranted) {
            delay(800L)
            if (handsFreeSessionActive && !voiceController.isSpeaking.value) startVoiceCapture()
          }
        }
      } catch (e: TimeoutCancellationException) {
        Log.e(TAG, "AI streaming timed out", e)
        voiceController.finishStreamingSpeech(fallbackFullText = "")
        _aiError.value = "Request timed out after 60 seconds. Please try again."
        if (continueListening && _permissions.value.microphoneGranted) {
          delay(1200L)
          if (handsFreeSessionActive) startVoiceCapture()
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "AI assistant error", e)
        voiceController.finishStreamingSpeech(fallbackFullText = "")
        _aiError.value = e.localizedMessage ?: "Assistant failed to generate a reply."
        if (continueListening && _permissions.value.microphoneGranted) {
          delay(1200L)
          if (handsFreeSessionActive) startVoiceCapture()
        }
      } finally {
        _streamingReply.value = null
        _isGenerating.value = false
        refreshDeviceStatus()
      }
    }
  }

  private fun findSentenceBoundary(text: String, startIndex: Int): Int {
    val span = text.length - startIndex
    for (i in startIndex until text.length) {
      val ch = text[i]
      val isStrongEnd = ch == '۔' || ch == '؟' || ch == '?' || ch == '!' || ch == '\n'
      val isPeriodEnd =
        ch == '.' &&
          !(i > 0 && i + 1 < text.length && text[i - 1].isDigit() && text[i + 1].isDigit())
      val isLongCommaPause = (ch == '،' || ch == ',') && (i - startIndex) >= 50
      if ((isStrongEnd || isPeriodEnd || isLongCommaPause) && (i - startIndex >= 10 || span > 12)) {
        return i
      }
    }
    return -1
  }

  private fun executeRoutineInternal(routine: VoiceRoutine): Pair<String, String> {
    return when (routine.commandType) {
      RoutineCommandType.OPEN_APP.name -> {
        val res = commandExecutor.execute(DeviceAction.OpenApp(routine.targetValue.ifBlank { routine.name }))
        res.actionLabel to res.assistantNote
      }
      RoutineCommandType.SYSTEM_PANEL.name -> {
        val res = commandExecutor.execute(DeviceAction.OpenSystemPanel(SystemPanelType.WIFI))
        res.actionLabel to res.assistantNote
      }
      RoutineCommandType.WEB_SEARCH.name -> {
        val res = commandExecutor.execute(DeviceAction.WebSearch(routine.targetValue.ifBlank { routine.name }))
        res.actionLabel to res.assistantNote
      }
      RoutineCommandType.MORNING_ROUTINE.name -> {
        val bat = commandExecutor.readBatteryStatus()
        "Morning Routine · ${bat.percent}% Battery" to
          "Running ${routine.name}. Device battery is ${bat.percent}%. Summarize a clear morning brief for ${preferences.value.userName}."
      }
      RoutineCommandType.DRIVING_MODE.name -> {
        "Driving Mode Active" to
          "Driving Mode activated. Keep responses ultra-brief and voice-friendly."
      }
      else -> {
        "Routine: ${routine.name}" to
          "Executed routine '${routine.name}': ${routine.stepsSummary}. Prompt context: ${routine.targetValue}"
      }
    }
  }

  fun runRoutine(routine: VoiceRoutine) {
    val prompt = routine.targetValue.ifBlank { routine.triggerPhrase }
    submitCommandOrChat(prompt)
  }

  fun analyzeVisualImage(bitmap: Bitmap, question: String) {
    if (_scanLoading.value) return
    viewModelScope.launch {
      _scanLoading.value = true
      _scanError.value = null
      _scanStreamingText.value = ""
      val prefs = preferences.value
      try {
        geminiService
          .streamVisualScan(
            bitmap = bitmap,
            question = question,
            userName = prefs.userName,
            assistantName = prefs.assistantName,
            userApiKey = prefs.userApiKey,
          )
          .collect { accumulated ->
            _scanStreamingText.value = accumulated
          }
      } catch (e: TimeoutCancellationException) {
        Log.e(TAG, "Visual scan timed out", e)
        _scanError.value = "Visual analysis timed out after 60 seconds."
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Visual scan failed", e)
        _scanError.value = e.localizedMessage ?: "Failed to analyze image."
      } finally {
        _scanLoading.value = false
      }
    }
  }

  fun runWorkspaceGeneration(prompt: String) {
    if (_workspaceLoading.value || prompt.isBlank()) return
    val prefs = preferences.value
    viewModelScope.launch {
      _workspaceLoading.value = true
      _workspaceError.value = null
      _workspaceOutput.value = ""
      try {
        geminiService.streamWorkspacePrompt(prompt, userApiKey = prefs.userApiKey).collect { accumulated ->
          _workspaceOutput.value = accumulated
        }
      } catch (e: TimeoutCancellationException) {
        Log.e(TAG, "Workspace generation timed out", e)
        _workspaceError.value = "Generation timed out after 60 seconds."
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Workspace generation failed", e)
        _workspaceError.value = e.localizedMessage ?: "Workspace generation failed."
      } finally {
        _workspaceLoading.value = false
      }
    }
  }

  fun clearWorkspaceOutput() {
    _workspaceOutput.value = ""
    _workspaceError.value = null
  }

  fun addMemory(tab: MemoryTab, category: String, title: String, content: String) {
    viewModelScope.launch {
      repository.addMemory(tab = tab, category = category, title = title, content = content)
    }
  }

  fun toggleMemoryPinned(item: MemoryItem) {
    viewModelScope.launch { repository.toggleMemoryPinned(item) }
  }

  fun toggleTaskCompleted(item: MemoryItem) {
    viewModelScope.launch { repository.toggleTaskCompleted(item) }
  }

  fun deleteMemory(id: String) {
    viewModelScope.launch { repository.deleteMemory(id) }
  }

  fun clearAllMemories() {
    viewModelScope.launch { repository.clearMemories() }
  }

  fun clearChatHistory() {
    viewModelScope.launch { repository.clearChatHistory() }
  }

  fun addRoutine(
    name: String,
    triggerPhrase: String,
    stepsSummary: String,
    commandType: RoutineCommandType,
    targetValue: String,
  ) {
    viewModelScope.launch {
      repository.addRoutine(name, triggerPhrase, stepsSummary, commandType, targetValue)
    }
  }

  fun toggleRoutineEnabled(routine: VoiceRoutine) {
    viewModelScope.launch { repository.toggleRoutineEnabled(routine) }
  }

  fun deleteRoutine(routineId: String) {
    viewModelScope.launch { repository.deleteRoutine(routineId) }
  }

  fun updateIdentity(userName: String, assistantName: String) {
    viewModelScope.launch { prefsRepository.updateIdentity(userName, assistantName) }
  }

  fun verifyAndSaveUserApiKey(apiKey: String, onResult: (Boolean, String?) -> Unit) {
    val clean = apiKey.trim()
    if (clean.isEmpty()) {
      onResult(false, "Please paste your Google AI Studio or OpenAI API key first.")
      return
    }
    viewModelScope.launch {
      val result = geminiService.verifyUserApiKey(clean)
      if (result.isSuccess) {
        prefsRepository.updateUserApiKey(clean)
        onResult(true, "API key verified and saved.")
      } else {
        onResult(false, result.exceptionOrNull()?.localizedMessage ?: "API key verification failed.")
      }
    }
  }

  fun updateMood(mood: AssistantMood) {
    viewModelScope.launch {
      prefsRepository.updateMood(mood)
      _statusBanner.value = "Mood: ${mood.label} (${mood.subtitle})"
    }
  }

  fun updateVoiceLanguage(language: VoiceLanguage) {
    viewModelScope.launch {
      prefsRepository.updateVoiceLanguage(language)
      _statusBanner.value = "Language: ${language.label}"
    }
  }

  fun updateTtsSettings(muted: Boolean, speed: Float, pitch: Float, style: TtsVoiceStyle) {
    viewModelScope.launch { prefsRepository.updateTtsSettings(muted, speed, pitch, style) }
  }

  fun toggleTtsMuted() {
    viewModelScope.launch {
      val next = !preferences.value.ttsMuted
      prefsRepository.setTtsMuted(next)
      if (next) {
        handsFreeSessionActive = false
        voiceController.stopSpeaking()
      }
    }
  }

  fun setHandsFreeAutoListen(enabled: Boolean) {
    viewModelScope.launch {
      prefsRepository.setHandsFreeAutoListen(enabled)
      if (!enabled) handsFreeSessionActive = false
    }
  }

  fun setBackgroundServiceEnabled(enabled: Boolean) {
    viewModelScope.launch {
      prefsRepository.setBackgroundServiceEnabled(enabled)
      val overlay = enabled && preferences.value.floatingOverlayEnabled && _permissions.value.overlayGranted
      AssistantForegroundService.syncService(appContext, enabled = enabled, showOverlay = overlay)
    }
  }

  fun setFloatingOverlayEnabled(enabled: Boolean) {
    viewModelScope.launch {
      prefsRepository.setFloatingOverlayEnabled(enabled)
      val bgEnabled = preferences.value.backgroundServiceEnabled || enabled
      if (enabled && !preferences.value.backgroundServiceEnabled) {
        prefsRepository.setBackgroundServiceEnabled(true)
      }
      AssistantForegroundService.syncService(
        context = appContext,
        enabled = bgEnabled,
        showOverlay = enabled && _permissions.value.overlayGranted,
      )
    }
  }

  fun setWakePhraseEnabled(enabled: Boolean) {
    viewModelScope.launch { prefsRepository.setWakePhraseEnabled(enabled) }
  }

  fun activateLicenseKey(rawKey: String, onResult: (Boolean, String) -> Unit) {
    val uid = preferences.value.deviceUid.ifBlank { LicenseManager.computeDeviceUid(appContext) }
    when (val res = LicenseManager.verifyAndActivateKey(rawKey, uid)) {
      is LicenseVerificationResult.Valid -> {
        viewModelScope.launch {
          prefsRepository.saveActivatedLicense(res.normalizedKey, res.durationLabel, res.expiresAtMs)
          _aiError.value = null
          onResult(true, "Activated ${res.durationLabel} license for $uid!")
        }
      }
      is LicenseVerificationResult.Invalid -> {
        onResult(false, res.reason)
      }
    }
  }

  fun checkAndDownloadUpdates(manifestUrl: String, onResult: (Boolean, String) -> Unit) {
    viewModelScope.launch {
      val outcome = FeatureUpdateManager.downloadFeaturePack(manifestUrl)
      if (outcome.isSuccess) {
        val pack = outcome.getOrThrow()
        val existingTriggers = routines.value.map { it.triggerPhrase.lowercase() }.toSet()
        var addedCount = 0
        pack.newRoutines.forEach { routine ->
          if (routine.triggerPhrase.lowercase() !in existingTriggers) {
            repository.addRoutine(
              name = routine.name,
              triggerPhrase = routine.triggerPhrase,
              stepsSummary = routine.stepsSummary,
              commandType = routine.commandType,
              targetValue = routine.targetValue,
            )
            addedCount++
          }
        }
        prefsRepository.updateFeaturePack(manifestUrl, pack.version, pack.releaseNotes)
        val suffix = if (addedCount > 0) " ($addedCount new voice routines added)" else ""
        _statusBanner.value = "Feature Pack v${pack.version} updated$suffix"
        onResult(true, "Feature Pack v${pack.version} installed$suffix. ${pack.releaseNotes}")
      } else {
        onResult(false, outcome.exceptionOrNull()?.localizedMessage ?: "Failed to fetch feature updates.")
      }
    }
  }

  fun completeOnboarding(startGreeting: Boolean = true) {
    sessionGreetingPlayed = false
    viewModelScope.launch {
      prefsRepository.setOnboardingCompleted(true)
      if (startGreeting) {
        triggerAutoStartGreetingIfNeeded()
      }
    }
  }

  fun reopenOnboarding() {
    viewModelScope.launch { prefsRepository.setOnboardingCompleted(false) }
  }

  override fun onCleared() {
    voiceController.release()
    super.onCleared()
  }

  class Factory(private val application: Application) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
      return AssistantViewModel(application) as T
    }
  }
}
