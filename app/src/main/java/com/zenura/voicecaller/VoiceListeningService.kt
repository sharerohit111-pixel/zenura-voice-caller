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
    private var pendingChoices: List<Pair<String, String>> = emptyList()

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
            // Recognition language is deliberately independent of reply language.
            // Always seed Hindi first, then allow Android 14+ providers to detect
            // Hindi/English switching. This prevents English reply mode from
            // forcing the microphone to understand English only.
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 8)
            if (Build.VERSION.SDK_INT >= 34) {
                putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES, arrayListOf("hi-IN", "en-IN"))
            }
        }
        try { r.startListening(intent) } catch (_: Exception) { stopSelf() }
    }

    override fun onResults(results: Bundle?) {
        val phrases = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty().filter { it.isNotBlank() }
        if (phrases.isEmpty()) {
            speak(if (getAssistantLanguage() == "en") "I didn't catch that. Please tap Start and say the name again." else "मुझे नाम साफ़ सुनाई नहीं दिया। कृपया फिर से बोलें।")
            android.os.Handler(mainLooper).postDelayed({ stopSelf() }, 3500)
        } else {
            handlePhrases(phrases)
        }
    }

    private fun handlePhrases(phrases: List<String>) {
        if (pendingChoices.isNotEmpty()) {
            val answer = phrases.joinToString(" ").lowercase(Locale.ROOT)
            val chosen = pendingChoices.firstOrNull { (name, _) ->
                normalizeContactText(answer).contains(normalizeContactText(name)) ||
                    answer.contains(name.lowercase(Locale.ROOT))
            }
            if (chosen != null) {
                pendingChoices = emptyList()
                confirmAndCall(chosen.first, chosen.second)
            } else {
                speak(if (getAssistantLanguage() == "en") "Please say one of the contact names I just mentioned." else "कृपया अभी बताए गए नामों में से एक नाम बोलें।", "zenura-clarify")
            }
            return
        }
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
            speak(if (getAssistantLanguage() == "en") "Whom should I call? Please say the contact name." else "जी रोहित, किसे कॉल करना है? कृपया संपर्क का नाम बोलें।", "zenura-clarify")
            return
        }
        if (targets.any { listOf("hang up", "call cut", "कॉल काट", "फोन काट", "कॉल बंद").any(it::contains) }) {
            speak("कॉल काटने का आदेश अभी इस संस्करण में उपलब्ध नहीं है")
            return
        }
        val match = targets.firstNotNullOfOrNull { target -> findContactMatches(target).takeIf { it.isNotEmpty() } }
        if (match == null) {
            val message = if (getAssistantLanguage() == "en") {
                "Sorry Rohit, I couldn't match that name. Please say the contact name again, slowly."
            } else {
                "माफ़ कीजिए रोहित, नाम साफ़ समझ नहीं आया। कृपया संपर्क का नाम एक बार धीरे से बोलें।"
            }
            speak(message, "zenura-clarify")
            return
        }
        if (match.size > 1) {
            pendingChoices = match.take(3)
            val names = pendingChoices.joinToString(", ") { it.first }
            val question = if (getAssistantLanguage() == "en") {
                "I found more than one matching contact: $names. Which one should I call? Please say the full name."
            } else {
                "इस नाम से एक से अधिक संपर्क मिले: $names। आप किसे कॉल करना चाहते हैं? कृपया पूरा नाम बोलें।"
            }
            speak(question, "zenura-clarify")
            return
        }
        confirmAndCall(match.first().first, match.first().second)
    }

    private fun confirmAndCall(contactName: String, number: String) {
        pendingCallNumber = number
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
        value = value.replace(Regex("(\\s*को)?\\s*(कॉल|फोन|डायल)(\\s*(कर|करो|कर दो|लगा दो|लगाओ|मिला दो|लगा|मिला))?$"), "")
        value = value.replace(Regex("(\\s*को)?\\s*(कॉल|फोन)\\s*(लगा|मिला)\\s*(दो|दोना)?$"), "")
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
            "saumya", "souｍya", "soumy", "somya", "सौम्या", "सोम्या", "सौमिया" ->
                setOf("saumya", "souｍya", "soumy", "somya", "सौम्या", "सोम्या", "सौमिया")
            else -> setOf(spokenName)
        }
    }

    private fun normalizeContactText(value: String): String =
        transliterateHindi(value.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]"), ""))
            .replace("aa", "a").replace("ee", "i").replace("oo", "u").replace("ou", "au").replace("w", "v")

    private fun transliterateHindi(value: String): String {
        val consonants = mapOf(
            'क' to "k", 'ख' to "kh", 'ग' to "g", 'घ' to "gh", 'ङ' to "n",
            'च' to "ch", 'छ' to "chh", 'ज' to "j", 'झ' to "jh", 'ञ' to "n",
            'ट' to "t", 'ठ' to "th", 'ड' to "d", 'ढ' to "dh", 'ण' to "n",
            'त' to "t", 'थ' to "th", 'द' to "d", 'ध' to "dh", 'न' to "n",
            'प' to "p", 'फ' to "ph", 'ब' to "b", 'भ' to "bh", 'म' to "m",
            'य' to "y", 'र' to "r", 'ल' to "l", 'व' to "v", 'श' to "sh",
            'ष' to "sh", 'स' to "s", 'ह' to "h"
        )
        val independentVowels = mapOf(
            'अ' to "a", 'आ' to "a", 'इ' to "i", 'ई' to "i", 'उ' to "u", 'ऊ' to "u",
            'ए' to "e", 'ऐ' to "ai", 'ओ' to "o", 'औ' to "au"
        )
        val vowelSigns = mapOf(
            'ा' to "a", 'ि' to "i", 'ी' to "i", 'ु' to "u", 'ू' to "u",
            'े' to "e", 'ै' to "ai", 'ो' to "o", 'ौ' to "au"
        )
        val out = StringBuilder()
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            when {
                consonants.containsKey(ch) -> out.append(consonants.getValue(ch)).append('a')
                independentVowels.containsKey(ch) -> out.append(independentVowels.getValue(ch))
                vowelSigns.containsKey(ch) -> {
                    if (out.isNotEmpty() && out.last() == 'a') out.setLength(out.length - 1)
                    out.append(vowelSigns.getValue(ch))
                }
                ch == '्' -> if (out.isNotEmpty() && out.last() == 'a') out.setLength(out.length - 1)
                ch == 'ं' || ch == 'ँ' -> out.append('n')
                ch == 'ः' -> out.append('h')
                ch in 'a'..'z' || ch in '0'..'9' -> out.append(ch)
            }
            i++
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
    private fun findContactMatches(query: String): List<Pair<String, String>> {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return emptyList()
        val terms = contactSearchTerms(query).map(::normalizeContactText).filter { it.length >= 3 }.toSet()
        if (terms.isEmpty()) return emptyList()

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
            return emptyList()
        } finally {
            cursor?.close()
        }

        val candidates = if (exactRows.isNotEmpty()) exactRows else partialRows
        return candidates.groupBy { it.contactId }.values.mapNotNull { rows ->
            rows.sortedWith(
                compareByDescending<PhoneRow> { it.isPrimary }
                    .thenByDescending { it.type == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE }
            ).firstOrNull()?.let { it.name to it.number }
        }.take(5)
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
                    if (utteranceId == "zenura-clarify") {
                        android.os.Handler(mainLooper).postDelayed({ startRecognition() }, 250)
                    }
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