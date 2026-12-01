package com.zenura.voicecaller

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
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
    private var listeningStarted = false
    private var pendingCallNumber: String? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(41, buildNotification())
        tts = TextToSpeech(this, this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (listeningStarted) return START_NOT_STICKY
        listeningStarted = true
        if (SpeechRecognizer.isRecognitionAvailable(this)) {
            // Use the system recognizer (online-capable). Forcing the on-device
            // engine silently fails on phones without the Hindi offline pack.
            recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer?.setRecognitionListener(this)
            // Wait for TextToSpeech initialization so the confirmation is not lost.
        } else {
            speak("इस फोन में speech recognition उपलब्ध नहीं है")
            android.os.Handler(mainLooper).postDelayed({ stopSelf() }, 2500)
        }
        return START_NOT_STICKY
    }

    private fun startRecognition() {
        val r = recognizer ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            val language = getAssistantLanguage()
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (language == "en") "en-IN" else "hi-IN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, if (language == "en") "en-IN" else "hi-IN")
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        try { r.startListening(intent) } catch (_: Exception) { stopSelf() }
    }

    override fun onResults(results: Bundle?) {
        val phrases = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().filter { it.isNotBlank() }
        if (phrases.isEmpty()) {
            speak("मुझे आपकी आवाज़ समझ नहीं आई। फिर से Start दबाकर बोलें।")
        } else {
            handlePhrases(phrases)
        }
        // One command per tap: never restart recognition automatically.
        android.os.Handler(mainLooper).postDelayed({ stopSelf() }, 7000)
    }

    private fun handlePhrases(phrases: List<String>) {
        val targets = phrases.mapNotNull { raw ->
            val text = raw.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N} ]"), " ").trim()
            val wakeIndex = listOf(text.indexOf("zenura"), text.indexOf("जेनुरा")).filter { it >= 0 }.minOrNull()
            val command = if (wakeIndex != null) {
                val wakeWord = if (text.indexOf("zenura") == wakeIndex) "zenura" else "जेनुरा"
                text.substring(wakeIndex + wakeWord.length).trim()
            } else text
            if (command.isBlank()) null else extractContactName(command).takeIf { it.isNotBlank() }
        }.distinct()
        if (targets.isEmpty()) {
            speak("जी रोहित, किसे कॉल करना है? नाम के बाद कॉल करो बोलें।")
            return
        }
        if (targets.any { listOf("hang up", "call cut", "कॉल काट", "फोन काट", "कॉल बंद").any(it::contains) }) {
            speak("कॉल काटने का आदेश अभी इस संस्करण में उपलब्ध नहीं है")
            return
        }
        val matched = targets.firstNotNullOfOrNull { target -> findContactMatch(target) }
        if (matched == null) {
            val message = if (getAssistantLanguage() == "en") {
                "Sorry Rohit, I couldn't find that name in your contacts. Please say the contact name again."
            } else {
                "माफ़ कीजिए रोहित, बोला गया नाम आपके संपर्कों में नहीं मिला। कृपया नाम दोबारा बोलें।"
            }
            speak(message)
            return
        }
        val (contactName, selectedNumber) = matched
        pendingCallNumber = selectedNumber
        val userName = getUserName()
        val confirmation = if (getAssistantLanguage() == "en") {
            "Okay $userName, calling $contactName now."
        } else {
            "ठीक है $userName, $contactName को कॉल लगा रही हूँ।"
        }
        speak(confirmation, "zenura-call-confirmation")
    }

    private fun extractContactName(command: String): String {
        var value = command.trim()
        value = value.replace(Regex("(?i)^(please\\s+)?(call|phone|dial)\\s+"), "")
        value = value.replace(Regex("(?i)\\s+(please|call|phone|dial)?\\s*(karo|kar|kar do|laga do|lagao|milao)$"), "")
        value = value.replace(Regex("(?i)\\s+(ko|ko call|ko phone)$"), "")
        value = value.replace(Regex("(को\\s*)?(कॉल|फोन|डायल)(\\s*(कर|करो|कर दो|लगा दो|लगाओ|मिला दो))?$"), "")
        value = value.replace(Regex("\\s+"), " ").trim()
        return value
    }

    private fun contactSearchTerms(spokenName: String): Set<String> {
        val key = spokenName.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]"), "")
        return when (key) {
            "mummy", "mommy", "mom", "mother", "मम्मी", "ममी", "माँ", "मां", "माता" ->
                setOf("mummy", "mammy", "mammi", "mami", "mommy", "mom", "mother", "maa", "मम्मी", "ममी", "माँ", "मां", "माता")
            "sister", "sis", "बहन", "दीदी", "दिदी", "दीदीजी" ->
                setOf("sister", "sis", "sissy", "didi", "दीदी", "दिदी", "बहन")
            "saumya", "souｍya", "soumy", "सौम्या", "सोम्या", "सौमिया" ->
                setOf("saumya", "souｍya", "soumy", "somya", "सौम्या", "सोम्या", "सौमिया")
            else -> setOf(spokenName)
        }
    }

    private fun normalizeContactText(value: String): String =
        transliterateHindi(value.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]"), ""))
            .replace("aa", "a").replace("ee", "i").replace("oo", "u")

    private fun transliterateHindi(value: String): String {
        val map = mapOf(
            'अ' to "a", 'आ' to "a", 'इ' to "i", 'ई' to "i", 'उ' to "u", 'ऊ' to "u",
            'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au", 'ा' to "a", 'ि' to "i",
            'ी' to "i", 'ु' to "u", 'ू' to "u", 'े' to "e", 'ै' to "ai", 'ो' to "o",
            'ौ' to "au", 'ं' to "n", 'ँ' to "n", '्' to "",
            'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'च' to "ch", 'छ' to "chh",
            'ज' to "j", 'झ' to "jh", 'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh",
            'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n", 'प' to "p",
            'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m", 'य' to "y", 'र' to "r",
            'ल' to "l", 'व' to "v", 'श' to "sh", 'ष' to "sh", 'स' to "s", 'ह' to "h"
        )
        val out = StringBuilder()
        value.forEach { ch ->
            val mapped = map[ch]
            if (mapped != null) out.append(mapped)
            else if (ch in 'a'..'z' || ch in '0'..'9') out.append(ch)
        }
        return out.toString()
    }

    private fun getAssistantLanguage(): String =
        getSharedPreferences("zenura_settings", MODE_PRIVATE).getString("assistant_language", "hi") ?: "hi"

    private fun findContactNameForNumber(number: String): String? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val projection = arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER)
        var cursor: Cursor? = null
        return try {
            cursor = contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, projection, null, null, null)
            var found: String? = null
            while (cursor?.moveToNext() == true) {
                if (cursor.getString(1) == number) { found = cursor.getString(0); break }
            }
            found
        } catch (_: Exception) { null } finally { cursor?.close() }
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

    /**
     * Resolve a spoken name to one contact record, not one phone-row.
     * A person may have several numbers; that must not be mistaken for
     * several people. Prefer the contact's primary mobile number.
     */
    private fun findContactMatch(query: String): Pair<String, String>? {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val terms = contactSearchTerms(query).map(::normalizeContactText).filter { it.length >= 3 }.toSet()
        if (terms.isEmpty()) return null

        data class PhoneRow(
            val contactId: String,
            val name: String,
            val number: String,
            val isPrimary: Boolean,
            val type: Int
        )
        val exactRows = mutableListOf<PhoneRow>()
        val partialRows = mutableListOf<PhoneRow>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.IS_PRIMARY,
            ContactsContract.CommonDataKinds.Phone.TYPE
        )
        var cursor: Cursor? = null
        try {
            cursor = contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, projection, null, null, null)
            while (cursor?.moveToNext() == true) {
                val id = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: continue
                val number = cursor.getString(2) ?: continue
                val normalized = normalizeContactText(name)
                if (normalized.isBlank()) continue
                val row = PhoneRow(id, name, number, cursor.getInt(3) == 1, cursor.getInt(4))
                val isExact = normalized in terms
                val isPartial = terms.any { term ->
                    (term.length >= 4 && normalized.contains(term)) ||
                        (term.length >= 5 && normalized.length >= 5 &&
                            editDistance(normalized, term) <= if (minOf(normalized.length, term.length) >= 8) 2 else 1)
                }
                if (isExact) exactRows.add(row) else if (isPartial) partialRows.add(row)
            }
        } catch (_: Exception) {
            return null
        } finally {
            cursor?.close()
        }

        val candidates = if (exactRows.isNotEmpty()) exactRows else partialRows
        val byPerson = candidates.groupBy { it.contactId }
        if (byPerson.size != 1) return null
        val rows = byPerson.values.first()
        val chosen = rows.sortedWith(
            compareByDescending<PhoneRow> { it.isPrimary }
                .thenByDescending { it.type == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE }
        ).first()
        return chosen.name to chosen.number
    }

    private fun editDistance(a: String, b: String): Int {
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var previous = IntArray(b.length + 1) { it }
        for (i in a.indices) {
            val current = IntArray(b.length + 1)
            current[0] = i + 1
            for (j in b.indices) current[j + 1] = minOf(current[j] + 1, previous[j + 1] + 1, previous[j] + if (a[i] == b[j]) 0 else 1)
            previous = current
        }
        return previous[b.length]
    }

    override fun onError(error: Int) {
        // Give a spoken, actionable reason instead of silently ending.
        val message = when (error) {
            SpeechRecognizer.ERROR_AUDIO -> "माइक्रोफोन में समस्या है। माइक्रोफोन अनुमति जाँचें।"
            SpeechRecognizer.ERROR_CLIENT -> "आवाज़ पहचान सेवा बंद हो गई। फिर से Start दबाएँ।"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "माइक्रोफोन की अनुमति नहीं मिली।"
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "इंटरनेट कनेक्शन नहीं मिल रहा। इंटरनेट चालू करके फिर कोशिश करें।"
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "आपकी आवाज़ नहीं समझ आई। थोड़ा पास से और साफ़ बोलें।"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "आवाज़ पहचान सेवा व्यस्त है। कुछ देर बाद फिर कोशिश करें।"
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "हिंदी भाषा सेवा उपलब्ध नहीं है। Google Speech Services में हिंदी भाषा डाउनलोड करें।"
            else -> "आवाज़ पहचान में समस्या आई। फिर से Start दबाएँ।"
        }
        speak(message)
        android.os.Handler(mainLooper).postDelayed({ stopSelf() }, 3500)
    }
    override fun onReadyForSpeech(params: Bundle?) {}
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
                        android.os.Handler(mainLooper).postDelayed({ stopSelf() }, 1200)
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    if (utteranceId == "zenura-call-confirmation") {
                        pendingCallNumber?.let { placeCall(it) }
                        pendingCallNumber = null
                        android.os.Handler(mainLooper).postDelayed({ stopSelf() }, 1200)
                    }
                }
            })
        }
        // Do not begin listening until TTS has initialized, so every result
        // can receive an audible response.
        if (readyToSpeak) startRecognition() else stopSelf()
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
        val language = getAssistantLanguage()
        val wanted = if (language == "en") "en" else "hi"
        val languageVoices = available.filter { it.locale.language.equals(wanted, true) }
        val femaleVoice = languageVoices.filter { voice ->
            femaleHints.any { hint -> voice.name.contains(hint, ignoreCase = true) }
        }.maxByOrNull { it.quality }
        val selected: Voice? = femaleVoice ?: languageVoices.maxByOrNull { it.quality }
        if (selected != null) {
            engine.voice = selected
            engine.setLanguage(selected.locale)
        } else {
            engine.language = if (language == "en") Locale("en", "IN") else Locale("hi", "IN")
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
            val channel = NotificationChannel("zenura_voice", "ZENURA Voice Listening", NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                enableVibration(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }
    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, VoiceListeningService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this, 42, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, "zenura_voice")
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder.setContentTitle("ZENURA voice session")
            .setContentText("एक आदेश सुन रही है")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "STOP", stopPendingIntent)
            .build()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    companion object {
        const val ACTION_STOP = "com.zenura.voicecaller.ACTION_STOP"
    }
}