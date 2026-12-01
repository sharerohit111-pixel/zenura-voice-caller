package com.zenura.voicecaller

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val requestCode = 100
    private lateinit var status: TextView
    private lateinit var simChoice: Spinner

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("zenura_settings", MODE_PRIVATE)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 48, 36, 36)
        }
        layout.addView(TextView(this).apply {
            text = "ZENURA Voice Caller"
            textSize = 26f
        })
        val userNameInput = EditText(this).apply {
            hint = "आपका नाम (जैसे Rohit)"
            setSingleLine(true)
            setText(prefs.getString("user_name", "Rohit"))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    prefs.edit().putString("user_name", s?.toString()?.trim().orEmpty()).apply()
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
        }
        layout.addView(TextView(this).apply { text = "Assistant आपको किस नाम से बुलाए?" })
        layout.addView(userNameInput)
        status = TextView(this).apply {
            text = "पहले अनुमतियाँ दें। फिर सुनना शुरू करें।\nएक बार Start दबाकर सीधे नाम बोलें। एक आदेश के बाद Listening अपने-आप बंद होगी।"
            textSize = 15f
            setPadding(0, 24, 0, 24)
        }
        layout.addView(status)
        layout.addView(TextView(this).apply {
            text = "Assistant reply language / जवाब की भाषा"
            textSize = 16f
            setPadding(0, 8, 0, 4)
        })
        val languageChoice = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            val hindi = RadioButton(this@MainActivity).apply { text = "हिंदी"; id = 1 }
            val english = RadioButton(this@MainActivity).apply { text = "English"; id = 2 }
            addView(hindi); addView(english)
            check(if (prefs.getString("assistant_language", "hi") == "en") 2 else 1)
            setOnCheckedChangeListener { _, checkedId ->
                prefs.edit().putString("assistant_language", if (checkedId == 2) "en" else "hi").apply()
            }
        }
        layout.addView(languageChoice)
        layout.addView(TextView(this).apply {
            text = "आप हिंदी या English में बोल सकते हैं। चुनी हुई भाषा में जवाब मिलेगा।\nVoice: फोन में उपलब्ध बेहतर महिला आवाज़ को प्राथमिकता"
            textSize = 14f
            setPadding(0, 0, 0, 16)
        })
        layout.addView(TextView(this).apply { text = "Preferred SIM (जहाँ Android अनुमति दे)" })
        simChoice = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Ask every time", "SIM 1", "SIM 2"))
            setSelection(prefs.getInt("sim_choice", 0))
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                    prefs.edit().putInt("sim_choice", position).apply()
                }
            }
        }
        layout.addView(simChoice)
        layout.addView(Button(this).apply {
            text = "अनुमतियाँ दें / Grant permissions"
            setOnClickListener { requestNeededPermissions() }
        })
        layout.addView(Button(this).apply {
            text = "Start ZENURA listening"
            setOnClickListener {
                if (!hasCorePermissions()) {
                    status.text = "Microphone, Contacts और Phone permissions देना जरूरी है।"
                    requestNeededPermissions()
                } else {
                    val serviceIntent = Intent(this@MainActivity, VoiceListeningService::class.java)
                    ContextCompat.startForegroundService(this@MainActivity, serviceIntent)
                    status.text = "ZENURA listening चालू है। सूचना पट्टी से स्थिति देखें।\nकहें: ‘ZENURA, mummy ko call karo’"
                }
            }
        })
        layout.addView(Button(this).apply {
            text = "Stop listening"
            setOnClickListener {
                stopService(Intent(this@MainActivity, VoiceListeningService::class.java))
                status.text = "Listening बंद कर दी गई।"
            }
        })
        layout.addView(TextView(this).apply {
            text = "ध्यान दें: Android की speech service उपलब्ध भाषा-पैक के अनुसार offline या online चल सकती है। यह संस्करण आवाज़ की व्यक्तिगत पहचान नहीं करता और कॉल काटने का आदेश अभी उपलब्ध नहीं है।"
            textSize = 13f
            setPadding(0, 24, 0, 0)
        })
        setContentView(ScrollView(this).apply { addView(layout) })
    }

    private fun hasCorePermissions(): Boolean {
        val required = arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE)
        return required.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun requestNeededPermissions() {
        val required = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE)
        if (Build.VERSION.SDK_INT >= 33) required.add(Manifest.permission.POST_NOTIFICATIONS)
        ActivityCompat.requestPermissions(this, required.toTypedArray(), requestCode)
    }
}
