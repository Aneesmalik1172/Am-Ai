package com.example.service

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.data.TtsVoiceStyle
import com.example.data.VoiceLanguage
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "VoiceController"
private const val GOOGLE_TTS_ENGINE = "com.google.android.tts"

private data class PendingSpeech(
  val text: String,
  val language: VoiceLanguage,
  val speed: Float,
  val pitch: Float,
  val voiceStyle: TtsVoiceStyle,
  val muted: Boolean,
  val onDone: (() -> Unit)? = null,
  val onBargeIn: (() -> Unit)? = null,
)

private data class StreamSessionConfig(
  val language: VoiceLanguage,
  val speed: Float,
  val pitch: Float,
  val voiceStyle: TtsVoiceStyle,
  val muted: Boolean,
  val onBargeIn: (() -> Unit)? = null,
)

class VoiceController(context: Context) {
  private val appContext = context.applicationContext
  private val mainHandler = Handler(Looper.getMainLooper())

  private val _isListening = MutableStateFlow(false)
  val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

  private val _isSpeaking = MutableStateFlow(false)
  val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

  private val _partialTranscript = MutableStateFlow("")
  val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

  private val _voiceAmplitude = MutableStateFlow(0f)
  val voiceAmplitude: StateFlow<Float> = _voiceAmplitude.asStateFlow()

  private val _usingGoogleTts = MutableStateFlow(false)
  val usingGoogleTts: StateFlow<Boolean> = _usingGoogleTts.asStateFlow()

  private var speechRecognizer: SpeechRecognizer? = null
  private var tts: TextToSpeech? = null
  @Volatile private var ttsReady = false
  @Volatile private var pendingSpeech: PendingSpeech? = null
  @Volatile private var activeUtteranceId: String? = null
  @Volatile private var onUtteranceDoneCallback: (() -> Unit)? = null
  @Volatile private var onBargeInCallback: (() -> Unit)? = null

  @Volatile private var activeStreamConfig: StreamSessionConfig? = null
  @Volatile private var streamSpokenAnyChunk = false
  @Volatile private var streamFinished = false
  @Volatile private var lastQueuedStreamUtteranceId: String? = null

  private var pendingListenRunnable: Runnable? = null
  private var lastPartialCaptured: String = ""
  private var onFinalResultCallback: ((String) -> Unit)? = null
  private var onSpeechErrorCallback: ((message: String, retryable: Boolean) -> Unit)? = null

  private val bargeInRunning = AtomicBoolean(false)
  @Volatile private var bargeInThread: Thread? = null

  init {
    initTtsEngine(preferredEngine = GOOGLE_TTS_ENGINE, allowDefaultFallback = true)
  }

  private fun initTtsEngine(preferredEngine: String?, allowDefaultFallback: Boolean) {
    try {
      val listener =
        TextToSpeech.OnInitListener { status ->
          mainHandler.post {
            val engine = tts
            if (status == TextToSpeech.SUCCESS && engine != null) {
              ttsReady = true
              _usingGoogleTts.value = preferredEngine == GOOGLE_TTS_ENGINE
              configureTtsEngine(engine)
            } else if (allowDefaultFallback && preferredEngine != null) {
              Log.w(TAG, "Google TTS engine unavailable (status $status), falling back to system TTS")
              try {
                tts?.shutdown()
              } catch (_: Exception) {
              }
              tts = null
              initTtsEngine(preferredEngine = null, allowDefaultFallback = false)
            } else {
              Log.w(TAG, "TextToSpeech init failed with status $status")
            }
          }
        }
      tts =
        if (preferredEngine != null) {
          TextToSpeech(appContext, listener, preferredEngine)
        } else {
          TextToSpeech(appContext, listener)
        }
    } catch (t: Throwable) {
      if (allowDefaultFallback && preferredEngine != null) {
        initTtsEngine(preferredEngine = null, allowDefaultFallback = false)
      } else {
        Log.e(TAG, "Unable to create TextToSpeech engine: ${t.message}")
      }
    }
  }

  private fun configureTtsEngine(engine: TextToSpeech) {
    try {
      engine.setAudioAttributes(
        AudioAttributes.Builder()
          .setUsage(AudioAttributes.USAGE_ASSISTANT)
          .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
          .build(),
      )
    } catch (_: Exception) {
    }
    selectBestVoiceForLanguage(engine, VoiceLanguage.URDU, TtsVoiceStyle.FEMALE_BALANCED)
    try {
      engine.setOnUtteranceProgressListener(
        object : UtteranceProgressListener() {
          override fun onStart(utteranceId: String?) {
            _isSpeaking.value = true
          }

          override fun onDone(utteranceId: String?) {
            handleUtteranceComplete(utteranceId)
          }

          @Deprecated("Deprecated in Java")
          override fun onError(utteranceId: String?) {
            handleUtteranceComplete(utteranceId)
          }

          override fun onError(utteranceId: String?, errorCode: Int) {
            handleUtteranceComplete(utteranceId)
          }
        },
      )
    } catch (e: Exception) {
      Log.w(TAG, "Failed to attach TTS utterance listener: ${e.message}")
    }

    val queued = pendingSpeech
    pendingSpeech = null
    if (queued != null && !queued.muted) {
      speakInternal(queued)
    }
  }

  private fun handleUtteranceComplete(utteranceId: String?) {
    val singleMatch = activeUtteranceId != null && utteranceId == activeUtteranceId
    val streamMatch = streamFinished && lastQueuedStreamUtteranceId != null && utteranceId == lastQueuedStreamUtteranceId
    if (singleMatch || streamMatch) {
      stopBargeInMonitor()
      _isSpeaking.value = false
      activeUtteranceId = null
      lastQueuedStreamUtteranceId = null
      activeStreamConfig = null
      val cb = onUtteranceDoneCallback
      onUtteranceDoneCallback = null
      onBargeInCallback = null
      if (cb != null) {
        mainHandler.post { cb.invoke() }
      }
    }
  }

  fun openGoogleUrduVoiceInstaller() {
    try {
      val installIntent =
        Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
          setPackage(GOOGLE_TTS_ENGINE)
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
      appContext.startActivity(installIntent)
    } catch (_: Exception) {
      try {
        appContext.startActivity(
          Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
      } catch (_: Exception) {
      }
    }
  }

  fun startListening(
    language: VoiceLanguage,
    onResult: (String) -> Unit,
    onError: (message: String, retryable: Boolean) -> Unit,
  ) {
    if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
      onError("Voice recognition service is unavailable on this device.", false)
      return
    }
    stopSpeaking()
    onFinalResultCallback = onResult
    onSpeechErrorCallback = onError
    scheduleListenInternal(bcp47 = language.bcp47, fallbackTried = false, delayMs = 150L)
  }

  private fun scheduleListenInternal(
    bcp47: String,
    fallbackTried: Boolean,
    delayMs: Long,
  ) {
    pendingListenRunnable?.let { mainHandler.removeCallbacks(it) }
    val task =
      Runnable {
        startRecognizerOnMain(bcp47 = bcp47, fallbackTried = fallbackTried)
      }
    pendingListenRunnable = task
    mainHandler.postDelayed(task, delayMs)
  }

  private fun startRecognizerOnMain(
    bcp47: String,
    fallbackTried: Boolean,
  ) {
    try {
      lastPartialCaptured = ""
      try {
        speechRecognizer?.cancel()
        speechRecognizer?.destroy()
      } catch (_: Exception) {
      }
      val recognizer = SpeechRecognizer.createSpeechRecognizer(appContext)
      recognizer.setRecognitionListener(
        object : RecognitionListener {
          override fun onReadyForSpeech(params: Bundle?) {
            _isListening.value = true
            _partialTranscript.value = ""
            lastPartialCaptured = ""
          }

          override fun onBeginningOfSpeech() {}

          override fun onRmsChanged(rmsdB: Float) {
            val normalized = ((rmsdB + 2f) / 12f).coerceIn(0.05f, 1f)
            _voiceAmplitude.value = normalized
          }

          override fun onBufferReceived(buffer: ByteArray?) {}

          override fun onEndOfSpeech() {
            _isListening.value = false
            _voiceAmplitude.value = 0f
          }

          override fun onError(error: Int) {
            _isListening.value = false
            _voiceAmplitude.value = 0f

            val isSilenceOrNoMatch =
              error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (isSilenceOrNoMatch && lastPartialCaptured.isNotBlank()) {
              val rescued = lastPartialCaptured
              lastPartialCaptured = ""
              _partialTranscript.value = rescued
              onFinalResultCallback?.invoke(rescued)
              return
            }

            // Recover seamlessly from Google Speech Services disconnect/busy/language code 11, 8, 12
            val isServerOrLangError =
              error == 11 || // SpeechRecognizer.ERROR_SERVER_DISCONNECTED
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                error == 12 // SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
            if (isServerOrLangError && !fallbackTried) {
              val nextTag =
                when {
                  bcp47.equals("ur-PK", ignoreCase = true) -> "ur-IN"
                  bcp47.startsWith("ur", ignoreCase = true) -> "en-IN"
                  else -> "en-US"
                }
              Log.w(TAG, "Recovering from SpeechRecognizer error $error with tag $nextTag")
              scheduleListenInternal(bcp47 = nextTag, fallbackTried = true, delayMs = 280L)
              return
            }

            val msg =
              when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Listening…"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required."
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                  "Reconnecting voice network…"
                else -> "Reconnecting voice listener…"
              }
            val retryable = error != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
            onSpeechErrorCallback?.invoke(msg, retryable)
          }

          override fun onResults(results: Bundle?) {
            _isListening.value = false
            _voiceAmplitude.value = 0f
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val best = matches?.firstOrNull()?.trim().orEmpty().ifEmpty { lastPartialCaptured }
            lastPartialCaptured = ""
            _partialTranscript.value = best
            if (best.isNotEmpty()) {
              onFinalResultCallback?.invoke(best)
            } else {
              onSpeechErrorCallback?.invoke("Listening…", true)
            }
          }

          override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val partial = matches?.firstOrNull()?.trim().orEmpty()
            if (partial.isNotEmpty()) {
              lastPartialCaptured = partial
              _partialTranscript.value = partial
            }
          }

          override fun onEvent(eventType: Int, params: Bundle?) {}
        },
      )

      val intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
          putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
          putExtra(RecognizerIntent.EXTRA_LANGUAGE, bcp47)
          putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, bcp47)
          putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
          putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
          putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
          putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 750L)
          putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 400L)
        }
      speechRecognizer = recognizer
      _isListening.value = true
      recognizer.startListening(intent)
    } catch (e: Exception) {
      Log.e(TAG, "Failed to start SpeechRecognizer", e)
      _isListening.value = false
      onErrorCallbackSafe(e.localizedMessage ?: "Failed to start microphone listener.")
    }
  }

  private fun onErrorCallbackSafe(msg: String) {
    onSpeechErrorCallback?.invoke(msg, false)
  }

  fun stopListening() {
    pendingListenRunnable?.let { mainHandler.removeCallbacks(it) }
    pendingListenRunnable = null
    mainHandler.post {
      try {
        speechRecognizer?.stopListening()
        speechRecognizer?.cancel()
      } catch (_: Exception) {
      }
    }
    _isListening.value = false
    _voiceAmplitude.value = 0f
  }

  fun speak(
    text: String,
    language: VoiceLanguage,
    speed: Float,
    pitch: Float,
    voiceStyle: TtsVoiceStyle,
    muted: Boolean,
    onDone: (() -> Unit)? = null,
    onBargeIn: (() -> Unit)? = null,
  ) {
    if (muted || text.isBlank()) {
      onDone?.invoke()
      return
    }
    activeStreamConfig = null
    streamFinished = false
    lastQueuedStreamUtteranceId = null
    val request = PendingSpeech(text, language, speed, pitch, voiceStyle, muted, onDone, onBargeIn)
    if (!ttsReady) {
      pendingSpeech = request
      return
    }
    speakInternal(request)
  }

  fun beginStreamingSpeech(
    language: VoiceLanguage,
    speed: Float,
    pitch: Float,
    voiceStyle: TtsVoiceStyle,
    muted: Boolean,
    onBargeIn: (() -> Unit)? = null,
  ) {
    stopBargeInMonitor()
    activeUtteranceId = null
    onUtteranceDoneCallback = null
    onBargeInCallback = onBargeIn
    streamSpokenAnyChunk = false
    streamFinished = false
    lastQueuedStreamUtteranceId = null
    activeStreamConfig = StreamSessionConfig(language, speed, pitch, voiceStyle, muted, onBargeIn)

    if (!muted && ttsReady) {
      tts?.let { engine ->
        selectBestVoiceForLanguage(engine, language, voiceStyle)
        applyTtsCadence(engine, speed, pitch, voiceStyle)
      }
    }
  }

  fun enqueueStreamingSentence(rawSentence: String) {
    val cfg = activeStreamConfig ?: return
    if (cfg.muted || !ttsReady) return
    val clean = cleanTextForTts(rawSentence)
    if (clean.isBlank()) return
    val engine = tts ?: return

    try {
      val queueMode = if (!streamSpokenAnyChunk) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
      val uid = "amai_stream_${System.nanoTime()}"
      lastQueuedStreamUtteranceId = uid
      activeUtteranceId = null
      _isSpeaking.value = true
      val res = engine.speak(clean, queueMode, null, uid)
      if (res == TextToSpeech.SUCCESS) {
        if (!streamSpokenAnyChunk) {
          streamSpokenAnyChunk = true
          startBargeInMonitor(cfg.onBargeIn)
        }
      }
    } catch (e: Exception) {
      Log.w(TAG, "Streaming sentence speak error: ${e.message}")
    }
  }

  fun finishStreamingSpeech(fallbackFullText: String, onDone: (() -> Unit)? = null) {
    val cfg = activeStreamConfig
    if (cfg == null || cfg.muted || !ttsReady) {
      activeStreamConfig = null
      stopBargeInMonitor()
      _isSpeaking.value = false
      onDone?.invoke()
      return
    }

    if (!streamSpokenAnyChunk) {
      // Fallback to speaking full text if streaming chunks had no terminal punctuation
      speak(
        text = fallbackFullText,
        language = cfg.language,
        speed = cfg.speed,
        pitch = cfg.pitch,
        voiceStyle = cfg.voiceStyle,
        muted = cfg.muted,
        onDone = onDone,
        onBargeIn = cfg.onBargeIn,
      )
      return
    }

    onUtteranceDoneCallback = onDone
    streamFinished = true
    if (tts?.isSpeaking == false && lastQueuedStreamUtteranceId != null) {
      handleUtteranceComplete(lastQueuedStreamUtteranceId)
    }
  }

  private fun selectBestVoiceForLanguage(
    engine: TextToSpeech?,
    language: VoiceLanguage,
    voiceStyle: TtsVoiceStyle,
  ) {
    if (engine == null) return
    // Strictly never fall back from Urdu to Hindi ("hi")
    val langCodes =
      when (language) {
        VoiceLanguage.URDU -> listOf("ur", "en")
        VoiceLanguage.HINDI -> listOf("hi", "en")
        VoiceLanguage.ARABIC -> listOf("ar", "en")
        VoiceLanguage.PUNJABI -> listOf("pa", "ur", "en")
        VoiceLanguage.ENGLISH_HINGLISH -> listOf("en")
      }
    val availableVoices =
      try {
        engine.voices?.toList().orEmpty()
      } catch (_: Exception) {
        emptyList()
      }

    for (langCode in langCodes) {
      val matching =
        availableVoices.filter { v ->
          v.locale?.language.equals(langCode, ignoreCase = true)
        }
      if (matching.isNotEmpty()) {
        val wantMale = voiceStyle == TtsVoiceStyle.MALE_DEEP
        val bestVoice =
          matching.maxByOrNull { v ->
            var score = v.quality
            val nameLower = v.name.lowercase()
            if (v.quality >= Voice.QUALITY_VERY_HIGH) score += 320
            else if (v.quality >= Voice.QUALITY_HIGH) score += 240

            // Google Assistant ("Hey Google") uses network/neural studio voices when online
            if (
              nameLower.contains("network") ||
                nameLower.contains("neural") ||
                nameLower.contains("wavenet") ||
                nameLower.contains("studio")
            ) {
              score += 180
            }
            if (!v.isNetworkConnectionRequired && v.quality >= Voice.QUALITY_HIGH) {
              score += 35
            }
            if (v.locale?.country.equals("PK", ignoreCase = true) && langCode == "ur") {
              score += 220
            }
            if (wantMale && (nameLower.contains("male") || nameLower.contains("-m-") || nameLower.contains("iom") || nameLower.contains("urm"))) {
              score += 80
            } else if (!wantMale && (nameLower.contains("female") || nameLower.contains("-f-") || nameLower.contains("urf") || nameLower.contains("cfn"))) {
              score += 80
            }
            if (v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true) {
              score -= 2000
            }
            score
          }
        if (bestVoice != null &&
          bestVoice.quality >= Voice.QUALITY_LOW &&
          bestVoice.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) != true
        ) {
          val res =
            try {
              engine.setVoice(bestVoice)
            } catch (_: Exception) {
              TextToSpeech.ERROR
            }
          if (res == TextToSpeech.SUCCESS) return
        }
      }
    }

    val fallbackLocales =
      when (language) {
        VoiceLanguage.URDU ->
          listOf(Locale.forLanguageTag("ur-PK"), Locale.forLanguageTag("ur-IN"), Locale.US)
        VoiceLanguage.HINDI ->
          listOf(Locale.forLanguageTag("hi-IN"), Locale.US)
        VoiceLanguage.ARABIC ->
          listOf(Locale.forLanguageTag("ar-SA"), Locale.forLanguageTag("ar"), Locale.US)
        VoiceLanguage.PUNJABI ->
          listOf(Locale.forLanguageTag("pa-Guru-IN"), Locale.forLanguageTag("ur-PK"), Locale.US)
        VoiceLanguage.ENGLISH_HINGLISH ->
          listOf(Locale.forLanguageTag("en-IN"), Locale.US)
      }
    for (loc in fallbackLocales) {
      val res =
        try {
          engine.setLanguage(loc)
        } catch (_: Exception) {
          TextToSpeech.LANG_NOT_SUPPORTED
        }
      if (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) {
        return
      }
    }
    try {
      engine.language = Locale.US
    } catch (_: Exception) {
    }
  }

  private fun applyTtsCadence(
    engine: TextToSpeech,
    speed: Float,
    pitch: Float,
    voiceStyle: TtsVoiceStyle,
  ) {
    val adjustedPitch =
      when (voiceStyle) {
        TtsVoiceStyle.MALE_DEEP -> (pitch * 0.91f).coerceIn(0.65f, 1.45f)
        TtsVoiceStyle.FEMALE_BALANCED -> (pitch * 1.02f).coerceIn(0.65f, 1.5f)
      }
    val fluentSpeed = (speed * 1.02f).coerceIn(0.75f, 1.55f)
    engine.setSpeechRate(fluentSpeed)
    engine.setPitch(adjustedPitch)
  }

  private fun cleanTextForTts(raw: String): String {
    return raw
      .replace(Regex("""https?://\S+"""), "")
      .replace(Regex("""[*_`#>•·—|]"""), " ")
      .replace(Regex("""\s*-\s+"""), ", ")
      .replace(Regex("""\n+"""), "۔ ")
      .replace(Regex("""\s+"""), " ")
      .trim()
      .take(1800)
  }

  private fun speakInternal(req: PendingSpeech) {
    try {
      val engine = tts ?: run {
        req.onDone?.invoke()
        return
      }
      selectBestVoiceForLanguage(engine, req.language, req.voiceStyle)
      applyTtsCadence(engine, req.speed, req.pitch, req.voiceStyle)

      val cleanText = cleanTextForTts(req.text)
      if (cleanText.isEmpty()) {
        req.onDone?.invoke()
        return
      }

      val utteranceId = "amai_${System.nanoTime()}"
      activeUtteranceId = utteranceId
      lastQueuedStreamUtteranceId = null
      streamFinished = false
      onUtteranceDoneCallback = req.onDone
      onBargeInCallback = req.onBargeIn
      _isSpeaking.value = true
      val res = engine.speak(cleanText, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
      if (res != TextToSpeech.SUCCESS) {
        _isSpeaking.value = false
        onUtteranceDoneCallback = null
        onBargeInCallback = null
        req.onDone?.invoke()
      } else {
        startBargeInMonitor(req.onBargeIn)
      }
    } catch (e: Exception) {
      stopBargeInMonitor()
      _isSpeaking.value = false
      onUtteranceDoneCallback = null
      onBargeInCallback = null
      Log.w(TAG, "TTS speak error: ${e.message}")
      req.onDone?.invoke()
    }
  }

  private fun startBargeInMonitor(onBargeIn: (() -> Unit)?) {
    if (onBargeIn == null) return
    val hasMic =
      ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    if (!hasMic) return

    stopBargeInMonitor()
    if (!bargeInRunning.compareAndSet(false, true)) return

    val thread =
      Thread {
        var recorder: AudioRecord? = null
        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        try {
          val sampleRate = 16_000
          val minBuf =
            AudioRecord.getMinBufferSize(
              sampleRate,
              AudioFormat.CHANNEL_IN_MONO,
              AudioFormat.ENCODING_PCM_16BIT,
            )
          if (minBuf <= 0) return@Thread
          val frameSamples = 640 // 40ms @ 16kHz
          recorder =
            AudioRecord(
              MediaRecorder.AudioSource.VOICE_COMMUNICATION,
              sampleRate,
              AudioFormat.CHANNEL_IN_MONO,
              AudioFormat.ENCODING_PCM_16BIT,
              maxOf(minBuf, frameSamples * 4),
            )
          if (recorder.state != AudioRecord.STATE_INITIALIZED) return@Thread

          if (AcousticEchoCanceler.isAvailable()) {
            aec = runCatching { AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true } }.getOrNull()
          }
          if (NoiseSuppressor.isAvailable()) {
            ns = runCatching { NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true } }.getOrNull()
          }

          val buffer = ShortArray(frameSamples)
          val startAtMs = System.currentTimeMillis()
          var loudFrames = 0
          recorder.startRecording()

          while (bargeInRunning.get() && _isSpeaking.value) {
            val read = recorder.read(buffer, 0, frameSamples)
            if (read <= 0) continue
            // Wait 480ms for TTS audio ramp-up so speaker start doesn't self-trigger
            if (System.currentTimeMillis() - startAtMs < 480L) continue

            var sumSq = 0.0
            for (i in 0 until read) {
              val s = buffer[i].toDouble()
              sumSq += s * s
            }
            val rms = sqrt(sumSq / read)
            if (rms > 2400.0) {
              loudFrames++
              if (loudFrames >= 3) {
                bargeInRunning.set(false)
                mainHandler.post {
                  if (_isSpeaking.value) {
                    val cb = onBargeInCallback
                    stopSpeaking()
                    cb?.invoke()
                  }
                }
                break
              }
            } else {
              loudFrames = 0
            }
          }
        } catch (t: Throwable) {
          Log.d(TAG, "Barge-in monitor skipped: ${t.message}")
        } finally {
          bargeInRunning.set(false)
          try {
            recorder?.stop()
          } catch (_: Exception) {
          }
          try {
            aec?.release()
            ns?.release()
            recorder?.release()
          } catch (_: Exception) {
          }
        }
      }.apply {
        name = "AmAiBargeInMonitor"
        isDaemon = true
      }
    bargeInThread = thread
    thread.start()
  }

  private fun stopBargeInMonitor() {
    bargeInRunning.set(false)
    bargeInThread = null
  }

  fun stopSpeaking() {
    stopBargeInMonitor()
    pendingSpeech = null
    activeStreamConfig = null
    streamFinished = false
    lastQueuedStreamUtteranceId = null
    activeUtteranceId = null
    onUtteranceDoneCallback = null
    onBargeInCallback = null
    try {
      tts?.stop()
    } catch (_: Exception) {
    }
    _isSpeaking.value = false
  }

  fun release() {
    stopBargeInMonitor()
    pendingListenRunnable?.let { mainHandler.removeCallbacks(it) }
    pendingListenRunnable = null
    pendingSpeech = null
    activeStreamConfig = null
    onUtteranceDoneCallback = null
    onBargeInCallback = null
    try {
      speechRecognizer?.destroy()
      speechRecognizer = null
      tts?.stop()
      tts?.shutdown()
      tts = null
    } catch (_: Exception) {
    }
  }
}
