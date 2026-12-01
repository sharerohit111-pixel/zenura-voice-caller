package com.zenura.voicecaller

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.ContactsContract
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * User-started foreground speech service. Android/OEM may stop it or restrict
 * microphone use while locked/backgrounded. This is not a certified wake-word
 * engine: it listens for utterances and only acts when an utterance contains
 * the explicit word ZENURA.
 */
class VoiceListeningService : Service(), RecognitionListener, TextToSpeech.OnInitListener {
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var readyToSpeak = false
    private var restarting = false
    private var pendingCallNumber: String? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(41, buildNotification())
        tts = TextToSpeech(this, this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (SpeechRecognizer.isRecognitionAvailable(this)) {
            recognizer = if (Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            } else SpeechRecognizer.createSpeechRecognizer(this)
            recognizer?.setRecognitionListener(this)
            startRecognition()
        } else {
            speak("इस फोन में speech recognition उपलब्ध नहीं है")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startRecognition() {
        val r = recognizer ?: return
        if (restarting) return
        restarting = true
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        try { r.startListening(intent) } catch (_: Exception) { restarting = false }
    }

    override fun onResults(results: Bundle?) {
        restarting = false
        val phrase = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        handlePhrase(phrase)
        android.os.Handler(mainLooper).postDelayed({ if (recognizer != null) startRecognition() }, 700)
    }

    private fun handlePhrase(raw: String) {
        val text = raw.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N} ]"), " ").trim()
        if (!text.contains("zenura") && !text.contains("जेनुरा")) return
        val wakeIndex = listOf(text.indexOf("zenura"), text.indexOf("जेनुरा"))
            .filter { it >= 0 }.minOrNull() ?: return
        val wakeWord = if (text.indexOf("zenura") == wakeIndex) "zenura" else "जेनुरा"
        val command = text.substring(wakeIndex + wakeWord.length).trim()
        if (command.isBlank()) { speak("जी, बताइए किसे कॉल करना है"); return }
        if (listOf("hang up", "call cut", "कॉल काट", "फोन काट", "कॉल बंद").any { command.contains(it) }) {
            speak("कॉल काटने का आदेश इस संस्करण में उपलब्ध नहीं है")
            return
        }
        val target = extractContactName(command)
        if (target.isBlank()) { speak("किसे कॉल करना है, नाम दोबारा बोलें"); return }
        val matches = findContactNumbers(target)
        if (matches.isEmpty()) {
            val userName = getUserName()
            speak("माफ़ कीजिए $userName, $target नाम का संपर्क नहीं मिला")
            return
        }
        if (matches.size > 1) {
            speak("जी ${getUserName()}, इस नाम के कई संपर्क मिले। कृपया पूरा नाम बोलें")
            return
        }
        val userName = getUserName()
        pendingCallNumber = matches.single()
        speak("ठीक है $userName, $target को कॉल लगा रही हूँ", "zenura-call-confirmation")
    }

    private fun extractContactName(command: String): String {
        var value = command.trim()
        value = value.replace(Regex("(?i)^(please\\s+)?(call|phone)\\s+"), "")
        value = value.replace(Regex("(?i)\\s+(ko\\s+)?(call|phone)(\\s+(please))?\\s*(kar|karo|kar\\s+do|lagao|laga\\s+do)?$"), "")
        value = value.replace(Regex("(?i)\\s+(please|karo|kar do|lagao|laga do)$"), "")
        value = value.replace(Regex("(को\\s*)?(कॉल|फोन)(\\s*(कर|करो|कर दो|लगाओ|लगा दो))?$"), "")
        value = value.replace(Regex("\\s+"), " ").trim()
        return value
    }

    private fun getUserName(): String {
        return getSharedPreferences("zenura_settings", MODE_PRIVATE)
            .getString("user_name", "Rohit")?.trim()?.takeIf { it.isNotBlank() } ?: "Rohit"
    }

    private fun placeCall(number: String) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            speak("कॉल की अनुमति नहीं मिली")
            return
        }
        try {
            val call = Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(number)}"))
                .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            startActivity(call)
        } catch (_: Exception) {
            speak("कॉल शुरू नहीं हो सकी")
        }
    }

    private fun findContactNumbers(query: String): List<String> {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return emptyList()
        val projection = arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER)
        val exact = mutableListOf<String>()
        val partial = mutableListOf<String>()
        var cursor: Cursor? = null
        try {
            cursor = contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, projection, null, null, null)
            while (cursor?.moveToNext() == true) {
                val name = cursor.getString(0) ?: continue
                val number = cursor.getString(1) ?: continue
                when {
                    name.equals(query, ignoreCase = true) -> exact.add(number)
                    name.contains(query, ignoreCase = true) -> partial.add(number)
                }
            }
        } catch (_: Exception) { } finally { cursor?.close() }
        val selected = if (exact.isNotEmpty()) exact else partial
        return selected.distinct()
    }

    override fun onError(error: Int) {
        restarting = false
        if (recognizer != null && error != SpeechRecognizer.ERROR_CLIENT) {
            android.os.Handler(mainLooper).postDelayed({ startRecognition() }, 1200)
        }
    }
    override fun onReadyForSpeech(params: Bundle?) { restarting = false }
    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onPartialResults(partialResults: Bundle?) {}
    override fun onEvent(eventType: Int, params: Bundle?) {}

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            readyToSpeak = true
            configurePreferredFemaleVoice()
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    if (utteranceId == "zenura-call-confirmation") {
                        val number = pendingCallNumber
                        pendingCallNumber = null
                        if (number != null) placeCall(number)
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == "zenura-call-confirmation") {
                        pendingCallNumber?.let { placeCall(it) }
                        pendingCallNumber = null
                    }
                }
            })
        }
    }
    /**
     * Prefer a voice explicitly identified as female by the installed TTS engine.
     * Android's Voice metadata does not standardize gender, so providers may not
     * expose this. In that case we use a Hindi voice and let the engine default.
     */
    private fun configurePreferredFemaleVoice() {
        val engine = tts ?: return
        val available = engine.voices.orEmpty()
        val femaleHints = listOf("female", "woman", "feminine", "girl")
        val hindiVoices = available.filter { it.locale.language.equals("hi", true) }
        val femaleHindi = hindiVoices.firstOrNull { voice ->
            femaleHints.any { hint -> voice.name.contains(hint, ignoreCase = true) }
        }
        val femaleEnglish = available.firstOrNull { voice ->
            voice.locale.language.equals("en", true) &&
                femaleHints.any { hint -> voice.name.contains(hint, ignoreCase = true) }
        }
        val selected: Voice? = femaleHindi ?: femaleEnglish ?: hindiVoices.firstOrNull()
        if (selected != null) {
            engine.voice = selected
            engine.setLanguage(selected.locale)
        } else {
            engine.language = Locale("hi", "IN")
        }
    }

    private fun speak(message: String, utteranceId: String = "zenura-${System.currentTimeMillis()}") {
        if (readyToSpeak) tts?.speak(message, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    override fun onDestroy() {
        recognizer?.destroy(); recognizer = null
        tts?.stop(); tts?.shutdown(); tts = null
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel("zenura_voice", "ZENURA Voice Listening", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }
    private fun buildNotification(): Notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        Notification.Builder(this, "zenura_voice").setContentTitle("ZENURA is listening")
            .setContentText("कहें: ZENURA, Ramesh ko call karo").setSmallIcon(android.R.drawable.ic_btn_speak_now).setOngoing(true).build()
    } else {
        @Suppress("DEPRECATION")
        Notification.Builder(this).setContentTitle("ZENURA is listening").setContentText("Voice listening चालू है")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).setOngoing(true).build()
    }
}
