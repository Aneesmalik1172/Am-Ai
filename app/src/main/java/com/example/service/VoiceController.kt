package com.example.service

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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

  private var onFinalResultCallback: ((String) -> Unit)? = null
  private var onSpeechErrorCallback: ((String) -> Unit)? = null

  init {
    tts =
      TextToSpeech(appContext) { status ->
        if (status == TextToSpeech.SUCCESS) {
          ttsReady = true
          tts?.language = Locale.forLanguageTag("ur-PK")
          tts?.setOnUtteranceProgressListener(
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
                  onUtteranceDoneCallback = null
                }
              }

              override fun onError(utteranceId: String?, errorCode: Int) {
                _isSpeaking.value = false
                if (utteranceId == activeUtteranceId) {
                  onUtteranceDoneCallback = null
                }
              }
            },
          )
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

  fun startListening(
    language: VoiceLanguage,
    onResult: (String) -> Unit,
    onError: (String) -> Unit,
  ) {
    if (!SpeechRecognizer.isRecognitionAvailable(appContext)) {
      onError("On-device speech recognition is not available on this device.")
      return
    }
    stopSpeaking()
    onFinalResultCallback = onResult
    onSpeechErrorCallback = onError

    try {
      speechRecognizer?.destroy()
      val recognizer = SpeechRecognizer.createSpeechRecognizer(appContext)
      recognizer.setRecognitionListener(
        object : RecognitionListener {
          override fun onReadyForSpeech(params: Bundle?) {
            _isListening.value = true
            _partialTranscript.value = ""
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
            val msg =
              when (error) {
                SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that. Please try speaking again."
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected."
                SpeechRecognizer.ERROR_AUDIO -> "Audio recording error."
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required."
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                  "Speech recognition network error."
                else -> "Voice recognition interrupted (code $error)."
              }
            onSpeechErrorCallback?.invoke(msg)
          }

          override fun onResults(results: Bundle?) {
            _isListening.value = false
            _voiceAmplitude.value = 0f
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val best = matches?.firstOrNull()?.trim().orEmpty()
            _partialTranscript.value = best
            if (best.isNotEmpty()) {
              onFinalResultCallback?.invoke(best)
            } else {
              onSpeechErrorCallback?.invoke("No speech recognized.")
            }
          }

          override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val partial = matches?.firstOrNull()?.trim().orEmpty()
            if (partial.isNotEmpty()) {
              _partialTranscript.value = partial
            }
          }

          override fun onEvent(eventType: Int, params: Bundle?) {}
        },
      )

      val intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
          putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
          putExtra(RecognizerIntent.EXTRA_LANGUAGE, language.bcp47)
          putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
          putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
      speechRecognizer = recognizer
      _isListening.value = true
      recognizer.startListening(intent)
    } catch (e: Exception) {
      Log.e(TAG, "Failed to start SpeechRecognizer", e)
      _isListening.value = false
      onError(e.localizedMessage ?: "Failed to start microphone listener.")
    }
  }

  fun stopListening() {
    try {
      speechRecognizer?.stopListening()
    } catch (_: Exception) {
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

  private fun setBestAvailableLanguage(engine: TextToSpeech, language: VoiceLanguage) {
    val candidates =
      when (language) {
        VoiceLanguage.URDU ->
          listOf(
            Locale.forLanguageTag("ur-PK"),
            Locale.forLanguageTag("ur-IN"),
            Locale.forLanguageTag("hi-IN"),
            Locale.US,
          )
        VoiceLanguage.HINDI ->
          listOf(Locale.forLanguageTag("hi-IN"), Locale.forLanguageTag("en-IN"), Locale.US)
        VoiceLanguage.ARABIC ->
          listOf(Locale.forLanguageTag("ar-SA"), Locale.forLanguageTag("ar"), Locale.US)
        VoiceLanguage.PUNJABI ->
          listOf(
            Locale.forLanguageTag("pa-Guru-IN"),
            Locale.forLanguageTag("pa-IN"),
            Locale.forLanguageTag("hi-IN"),
            Locale.US,
          )
        VoiceLanguage.ENGLISH_HINGLISH ->
          listOf(Locale.forLanguageTag("en-IN"), Locale.US)
      }
    for (loc in candidates) {
      val res = engine.setLanguage(loc)
      if (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) {
        return
      }
    }
    engine.language = Locale.US
  }

  private fun speakInternal(req: PendingSpeech) {
    try {
      val engine = tts ?: run {
        req.onDone?.invoke()
        return
      }
      setBestAvailableLanguage(engine, req.language)

      val adjustedPitch =
        when (req.voiceStyle) {
          TtsVoiceStyle.MALE_DEEP -> (req.pitch * 0.85f).coerceIn(0.6f, 1.5f)
          TtsVoiceStyle.FEMALE_BALANCED -> (req.pitch * 1.05f).coerceIn(0.6f, 1.6f)
        }

      engine.setSpeechRate(req.speed.coerceIn(0.6f, 1.8f))
      engine.setPitch(adjustedPitch)

      val cleanText =
        req.text
          .replace(Regex("""[*_`#>]"""), " ")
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
