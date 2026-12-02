package com.example.service

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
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
import com.example.data.TtsVoiceStyle
import com.example.data.VoiceLanguage
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "VoiceController"

private data class PendingSpeech(
  val text: String,
  val language: VoiceLanguage,
  val speed: Float,
  val pitch: Float,
  val voiceStyle: TtsVoiceStyle,
  val muted: Boolean,
  val onDone: (() -> Unit)? = null,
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

  private var speechRecognizer: SpeechRecognizer? = null
  private var tts: TextToSpeech? = null
  @Volatile private var ttsReady = false
  @Volatile private var pendingSpeech: PendingSpeech? = null
  @Volatile private var activeUtteranceId: String? = null
  @Volatile private var onUtteranceDoneCallback: (() -> Unit)? = null

  private var pendingListenRunnable: Runnable? = null
  private var lastPartialCaptured: String = ""
  private var onFinalResultCallback: ((String) -> Unit)? = null
  private var onSpeechErrorCallback: ((message: String, retryable: Boolean) -> Unit)? = null

  init {
    try {
      tts =
        TextToSpeech(appContext) { status ->
          mainHandler.post {
            val engine = tts
            if (status == TextToSpeech.SUCCESS && engine != null) {
              ttsReady = true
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
                      _isSpeaking.value = false
                      if (utteranceId == activeUtteranceId) {
                        val cb = onUtteranceDoneCallback
                        onUtteranceDoneCallback = null
                        if (cb != null) {
                          mainHandler.post { cb.invoke() }
                        }
                      }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                      _isSpeaking.value = false
                      if (utteranceId == activeUtteranceId) {
                        val cb = onUtteranceDoneCallback
                        onUtteranceDoneCallback = null
                        if (cb != null) {
                          mainHandler.post { cb.invoke() }
                        }
                      }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                      _isSpeaking.value = false
                      if (utteranceId == activeUtteranceId) {
                        val cb = onUtteranceDoneCallback
                        onUtteranceDoneCallback = null
                        if (cb != null) {
                          mainHandler.post { cb.invoke() }
                        }
                      }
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
            } else {
              Log.w(TAG, "TextToSpeech init failed with status $status")
            }
          }
        }
    } catch (t: Throwable) {
      Log.e(TAG, "Unable to create TextToSpeech engine: ${t.message}")
    }
  }

  fun startListening(
    language: VoiceLanguage,
    onResult: (String) -> Unit,
    onError: (message: String, retryable: Boolean) -> Unit,
  ) {
    if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
      onError("On-device speech recognition is not available on this device.", false)
      return
    }
    stopSpeaking()
    onFinalResultCallback = onResult
    onSpeechErrorCallback = onError
    scheduleListenInternal(bcp47 = language.bcp47, fallbackTried = false, delayMs = 220L)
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

            // If partial speech was already heard before timeout/no-match, deliver it instead of dropping it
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

            // Auto-recover seamlessly from SpeechRecognizer code 11 / 8 / 12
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
              scheduleListenInternal(bcp47 = nextTag, fallbackTried = true, delayMs = 400L)
              return
            }

            val msg =
              when (error) {
                SpeechRecognizer.ERROR_NO_MATCH -> "Listening again…"
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Listening again…"
                SpeechRecognizer.ERROR_AUDIO -> "Audio recording error."
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required."
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                  "Speech recognition network error."
                11 -> "Voice service reconnecting…"
                else -> "Voice recognition interrupted (code $error)."
              }
            val retryable =
              isSilenceOrNoMatch ||
                error == 11 ||
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT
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
              onSpeechErrorCallback?.invoke("Listening again…", true)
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
          putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2400L)
          putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1900L)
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
  ) {
    if (muted || text.isBlank()) {
      onDone?.invoke()
      return
    }
    val request = PendingSpeech(text, language, speed, pitch, voiceStyle, muted, onDone)
    if (!ttsReady) {
      pendingSpeech = request
      return
    }
    speakInternal(request)
  }

  private fun selectBestVoiceForLanguage(
    engine: TextToSpeech?,
    language: VoiceLanguage,
    voiceStyle: TtsVoiceStyle,
  ) {
    if (engine == null) return
    val langCodes =
      when (language) {
        VoiceLanguage.URDU -> listOf("ur", "hi", "en")
        VoiceLanguage.HINDI -> listOf("hi", "en")
        VoiceLanguage.ARABIC -> listOf("ar", "en")
        VoiceLanguage.PUNJABI -> listOf("pa", "ur", "hi", "en")
        VoiceLanguage.ENGLISH_HINGLISH -> listOf("en", "hi")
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
            // Prefer high/very-high quality natural neural voices over robotic legacy voices
            var score = v.quality
            if (v.quality >= Voice.QUALITY_HIGH) score += 250
            if (v.name.contains("network", ignoreCase = true) && v.quality >= Voice.QUALITY_HIGH) score += 90
            if (!v.isNetworkConnectionRequired) score += 25
            if (v.locale?.country.equals("PK", ignoreCase = true) && langCode == "ur") score += 160
            val nameLower = v.name.lowercase()
            if (wantMale && (nameLower.contains("male") || nameLower.contains("-m-") || nameLower.contains("iom") || nameLower.contains("urm"))) {
              score += 80
            } else if (!wantMale && (nameLower.contains("female") || nameLower.contains("-f-") || nameLower.contains("urf"))) {
              score += 80
            }
            if (v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true) {
              score -= 1000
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
          listOf(Locale.forLanguageTag("ur-PK"), Locale.forLanguageTag("ur-IN"), Locale.forLanguageTag("hi-IN"), Locale.US)
        VoiceLanguage.HINDI ->
          listOf(Locale.forLanguageTag("hi-IN"), Locale.forLanguageTag("en-IN"), Locale.US)
        VoiceLanguage.ARABIC ->
          listOf(Locale.forLanguageTag("ar-SA"), Locale.forLanguageTag("ar"), Locale.US)
        VoiceLanguage.PUNJABI ->
          listOf(Locale.forLanguageTag("pa-Guru-IN"), Locale.forLanguageTag("ur-PK"), Locale.forLanguageTag("hi-IN"), Locale.US)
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

  private fun speakInternal(req: PendingSpeech) {
    try {
      val engine = tts ?: run {
        req.onDone?.invoke()
        return
      }
      selectBestVoiceForLanguage(engine, req.language, req.voiceStyle)

      val adjustedPitch =
        when (req.voiceStyle) {
          TtsVoiceStyle.MALE_DEEP -> (req.pitch * 0.90f).coerceIn(0.65f, 1.45f)
          TtsVoiceStyle.FEMALE_BALANCED -> (req.pitch * 1.02f).coerceIn(0.65f, 1.5f)
        }

      // Smooth human cadence without choppy staccato pauses
      val fluentSpeed = (req.speed * 0.98f).coerceIn(0.75f, 1.5f)
      engine.setSpeechRate(fluentSpeed)
      engine.setPitch(adjustedPitch)

      val cleanText =
        req.text
          .replace(Regex("""https?://\S+"""), "")
          .replace(Regex("""[*_`#>•·—|]"""), " ")
          .replace(Regex("""\s*-\s+"""), ", ")
          .replace(Regex("""\n+"""), "۔ ")
          .replace(Regex("""\s+"""), " ")
          .trim()
          .take(1800)

      val utteranceId = "amai_${System.currentTimeMillis()}"
      activeUtteranceId = utteranceId
      onUtteranceDoneCallback = req.onDone
      _isSpeaking.value = true
      val res = engine.speak(cleanText, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
      if (res != TextToSpeech.SUCCESS) {
        _isSpeaking.value = false
        onUtteranceDoneCallback = null
        req.onDone?.invoke()
      }
    } catch (e: Exception) {
      _isSpeaking.value = false
      onUtteranceDoneCallback = null
      Log.w(TAG, "TTS speak error: ${e.message}")
      req.onDone?.invoke()
    }
  }

  fun stopSpeaking() {
    pendingSpeech = null
    onUtteranceDoneCallback = null
    try {
      tts?.stop()
    } catch (_: Exception) {
    }
    _isSpeaking.value = false
  }

  fun release() {
    pendingListenRunnable?.let { mainHandler.removeCallbacks(it) }
    pendingListenRunnable = null
    pendingSpeech = null
    onUtteranceDoneCallback = null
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
