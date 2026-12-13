package com.avr.assistant

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.GridLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private val tr = Locale("tr", "TR")
    private val reqMic = 10
    private val reqContacts = 11

    private lateinit var prefs: SharedPreferences
    private lateinit var sphere: SphereView
    private lateinit var mainPanel: View
    private lateinit var lockPanel: View
    private lateinit var txtStatus: TextView
    private lateinit var txtHeard: TextView
    private lateinit var txtResponse: TextView
    private lateinit var txtPinTitle: TextView
    private lateinit var txtPinDots: TextView
    private lateinit var inputCommand: EditText
    private lateinit var btnMic: TextView

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var listening = false

    private var unlocked = false
    private var enteredPin = ""
    private var firstPin: String? = null
    private var stoppedAt = 0L
    private var assistRequested = false
    private var pendingContact: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences("avr", Context.MODE_PRIVATE)
        sphere = findViewById(R.id.sphere)
        mainPanel = findViewById(R.id.mainPanel)
        lockPanel = findViewById(R.id.lockPanel)
        txtStatus = findViewById(R.id.txtStatus)
        txtHeard = findViewById(R.id.txtHeard)
        txtResponse = findViewById(R.id.txtResponse)
        txtPinTitle = findViewById(R.id.txtPinTitle)
        txtPinDots = findViewById(R.id.txtPinDots)
        inputCommand = findViewById(R.id.inputCommand)
        btnMic = findViewById(R.id.btnMic)

        tts = TextToSpeech(this, this)
        buildPinPad()
        lock()

        btnMic.setOnClickListener { if (listening) stopListening() else startListening() }
        sphere.setOnClickListener { if (listening) stopListening() else startListening() }
        findViewById<View>(R.id.btnSend).setOnClickListener { sendTyped() }
        inputCommand.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendTyped()
                true
            } else {
                false
            }
        }

        assistRequested = isAssistIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (isAssistIntent(intent)) {
            if (unlocked) assistRequested = true else assistRequested = true
        }
    }

    override fun onStart() {
        super.onStart()
        if (unlocked && stoppedAt != 0L && SystemClock.elapsedRealtime() - stoppedAt > 60_000L) {
            lock()
        }
    }

    override fun onResume() {
        super.onResume()
        if (unlocked && assistRequested) {
            assistRequested = false
            btnMic.postDelayed({ startListening() }, 400)
        }
    }

    override fun onStop() {
        super.onStop()
        stoppedAt = SystemClock.elapsedRealtime()
        stopListening()
    }

    override fun onDestroy() {
        recognizer?.destroy()
        tts?.shutdown()
        super.onDestroy()
    }

    private fun isAssistIntent(i: Intent?): Boolean =
        i?.action == Intent.ACTION_ASSIST || i?.action == Intent.ACTION_VOICE_COMMAND

    // ───────────── PIN KİLİDİ ─────────────

    private fun buildPinPad() {
        val pad = findViewById<GridLayout>(R.id.pinPad)
        val size = (76 * resources.displayMetrics.density).toInt()
        val margin = (7 * resources.displayMetrics.density).toInt()

        for (key in listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "", "0", "⌫")) {
            val button = TextView(this)
            button.text = key
            button.textSize = 24f
            button.gravity = Gravity.CENTER
            button.setTextColor(getColor(R.color.silver))
            if (key.isNotEmpty()) {
                button.setBackgroundResource(R.drawable.bg_button)
                button.setOnClickListener { onPinKey(key) }
            }
            val params = GridLayout.LayoutParams()
            params.width = size
            params.height = size
            params.setMargins(margin, margin, margin, margin)
            pad.addView(button, params)
        }
    }

    private fun lock() {
        unlocked = false
        enteredPin = ""
        firstPin = null
        stopListening()
        tts?.stop()
        txtHeard.text = ""
        txtResponse.text = "Merhaba, ben AvR. Mikrofona dokun ve konuş."
        mainPanel.visibility = View.GONE
        lockPanel.visibility = View.VISIBLE
        txtPinTitle.text =
            if (prefs.contains("pin_hash")) "PIN kodunu gir" else "4 haneli PIN belirle"
        updateDots()
    }

    private fun updateDots() {
        txtPinDots.text = "●".repeat(enteredPin.length) + "○".repeat(4 - enteredPin.length)
    }

    private fun onPinKey(key: String) {
        val wait = prefs.getLong("locked_until", 0L) - System.currentTimeMillis()
        if (wait > 0) {
            txtPinTitle.text = "Çok fazla deneme. ${wait / 1000 + 1} sn bekle."
            return
        }
        if (key == "⌫") {
            enteredPin = enteredPin.dropLast(1)
            updateDots()
            return
        }
        if (enteredPin.length >= 4) return
        enteredPin += key
        updateDots()
        if (enteredPin.length == 4) checkPin()
    }

    private fun checkPin() {
        val pin = enteredPin
        enteredPin = ""
        val saved = prefs.getString("pin_hash", null)

        if (saved == null) {
            val first = firstPin
            if (first == null) {
                firstPin = pin
                txtPinTitle.text = "PIN'i tekrar gir"
            } else if (first == pin) {
                val salt = UUID.randomUUID().toString()
                prefs.edit()
                    .putString("pin_salt", salt)
                    .putString("pin_hash", hash(salt, pin))
                    .apply()
                unlock()
            } else {
                firstPin = null
                txtPinTitle.text = "Eşleşmedi. Yeni PIN belirle"
            }
        } else if (hash(prefs.getString("pin_salt", "") ?: "", pin) == saved) {
            prefs.edit().putInt("fails", 0).apply()
            unlock()
        } else {
            val fails = prefs.getInt("fails", 0) + 1
            val editor = prefs.edit().putInt("fails", fails)
            if (fails >= 5) {
                editor.putLong("locked_until", System.currentTimeMillis() + 30_000L)
                editor.putInt("fails", 0)
                txtPinTitle.text = "5 yanlış deneme. 30 sn bekle."
            } else {
                txtPinTitle.text = "Yanlış PIN"
            }
            editor.apply()
        }
        updateDots()
    }

    private fun hash(salt: String, pin: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest((salt + pin).toByteArray())
            .joinToString("") { "%02x".format(it) }

    private fun unlock() {
        unlocked = true
        lockPanel.visibility = View.GONE
        mainPanel.visibility = View.VISIBLE
        if (assistRequested) {
            assistRequested = false
            btnMic.postDelayed({ startListening() }, 400)
        }
    }

    // ───────────── KONUŞMA VE DİNLEME ─────────────

    override fun onInit(status: Int) {
        val engine = tts ?: return
        if (status != TextToSpeech.SUCCESS) return
        val result = engine.setLanguage(tr)
        ttsReady = result != TextToSpeech.LANG_MISSING_DATA &&
            result != TextToSpeech.LANG_NOT_SUPPORTED

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                runOnUiThread { setState(SphereView.State.SPEAKING) }
            }

            override fun onDone(utteranceId: String?) {
                runOnUiThread { if (!listening) setState(SphereView.State.IDLE) }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                runOnUiThread { if (!listening) setState(SphereView.State.IDLE) }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                runOnUiThread { if (!listening) setState(SphereView.State.IDLE) }
            }

            override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                runOnUiThread { sphere.pulse() }
            }
        })
    }

    private fun speak(text: String) {
        txtResponse.text = text
        if (ttsReady) {
            tts?.speak(text.take(3500), TextToSpeech.QUEUE_FLUSH, null, "avr")
        }
    }

    private fun setState(state: SphereView.State) {
        sphere.state = state
        txtStatus.text = when (state) {
            SphereView.State.IDLE -> "BEKLEMEDE"
            SphereView.State.LISTENING -> "DİNLİYORUM"
            SphereView.State.SPEAKING -> "KONUŞUYORUM"
        }
        btnMic.text = if (state == SphereView.State.LISTENING) "■  DURDUR" else "🎙  DİNLE"
    }

    private fun startListening() {
        if (!unlocked) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), reqMic)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            speak("Bu telefonda ses tanıma servisi bulunamadı. Google uygulamasını güncelle.")
            return
        }
        tts?.stop()
        val engine = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
            it.setRecognitionListener(listener)
            recognizer = it
        }
        val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        listening = true
        setState(SphereView.State.LISTENING)
        engine.startListening(request)
    }

    private fun stopListening() {
        if (!listening) return
        listening = false
        recognizer?.cancel()
        setState(SphereView.State.IDLE)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onRmsChanged(rmsdB: Float) {
            sphere.setVoiceLevel(rmsdB)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
            if (!text.isNullOrBlank()) txtHeard.text = text
        }

        override fun onResults(results: Bundle?) {
            listening = false
            setState(SphereView.State.IDLE)
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
            if (!text.isNullOrBlank()) handle(text)
        }

        override fun onError(error: Int) {
            if (!listening) return
            listening = false
            setState(SphereView.State.IDLE)
            speak(
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Seni duyamadım, tekrar dener misin?"
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "İnternet bağlantısı gerekiyor."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mikrofon izni eksik."
                    12, 13 -> "Türkçe ses paketi yüklü değil."
                    else -> "Ses tanıma hatası. Kod: $error"
                }
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        if (requestCode == reqMic) {
            if (granted) startListening() else speak("Mikrofon izni olmadan seni duyamam.")
        } else if (requestCode == reqContacts) {
            val name = pendingContact
            pendingContact = null
            if (granted && name != null) callContact(name)
            else speak("Rehber izni verilmedi.")
        }
    }

    private fun sendTyped() {
        val text = inputCommand.text.toString().trim()
        if (text.isEmpty()) return
        inputCommand.setText("")
        val keyboard = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        keyboard.hideSoftInputFromWindow(inputCommand.windowToken, 0)
        stopListening()
        handle(text)
    }

    // ───────────── KOMUT YORUMLAMA ─────────────

    /** Türkçe küçük harfe çevirir ve aksanları sadeleştirir. Uzunluk değişmez. */
    private fun fold(s: String): String =
        s.lowercase(tr).map {
            when (it) {
                'ı' -> 'i'
                'ş' -> 's'
                'ç' -> 'c'
                'ğ' -> 'g'
                'ö' -> 'o'
                'ü' -> 'u'
                'â', 'á' -> 'a'
                'î' -> 'i'
                'û' -> 'u'
                else -> it
            }
        }.joinToString("")

    private fun key(s: String): String = fold(s).filter { it.isLetterOrDigit() }

    private fun handle(input: String) {
        if (!unlocked) return
        val raw = input.trim().trimEnd('.', '!', '?').trim()
        val f = fold(raw)
        txtHeard.text = raw
        addHistory(raw)

        val note = Regex("^not al\\b[\\s:,]*").find(f)
        if (note != null) {
            addNote(raw.substring(note.range.last + 1).trim())
            return
        }

        val money = Regex("^(gelir|gider) ekle\\b").find(f)
        if (money != null) {
            addMoney(money.groupValues[1] == "gelir", raw.substring(money.range.last + 1).trim())
            return
        }

        val appMatch = Regex("^(.+?)\\s+(ac|baslat)$").find(f)

        when {
            f.contains("notlarimi oku") || f.contains("notlari oku") -> readNotes()
            f.contains("bakiye") -> readBalance()
            f.contains("son islemi sil") -> deleteLastMoney()
            f.contains("gecmis") -> readHistory()
            f.contains("fener") -> when {
                f.contains("kapat") || f.contains("sondur") -> torch(false)
                else -> torch(true)
            }
            f.contains("sarj") || f.contains("batarya") || f.contains("pil durum") -> battery()
            (f.contains("wifi") || f.contains("wi-fi") || f.contains("wi fi")) &&
                f.contains("ayar") -> open(Intent(Settings.ACTION_WIFI_SETTINGS), "Wi-Fi ayarlarını açıyorum.")
            f.contains("bluetooth") && f.contains("ayar") ->
                open(Intent(Settings.ACTION_BLUETOOTH_SETTINGS), "Bluetooth ayarlarını açıyorum.")
            f.contains("alarm") && f.contains("kur") -> setAlarm(f)
            f.contains("zamanlayici") || f.contains("geri sayim") -> setTimer(f)
            f.contains("vardiya") || f.contains("ne zaman uyu") -> planShift(f)
            f.contains("saat kac") -> speak("Saat " + SimpleDateFormat("HH:mm", tr).format(Date()))
            f.contains("gunlerden") || f.contains("tarih") || f.contains("ayin kaci") ->
                speak("Bugün " + SimpleDateFormat("d MMMM yyyy, EEEE", tr).format(Date()))
            f.startsWith("hesapla") -> calculate(f.removePrefix("hesapla"))
            Regex("google\\s*['’]?\\s*(da|de)\\b.*\\bara\\b").containsMatchIn(f) -> search(raw, f)
            f.startsWith("ara ") -> call(raw.substring(4))
            f.endsWith(" ara") -> call(raw.substring(0, raw.length - 4))
            f.contains("yardim") || f.contains("neler yapabilirsin") -> help()
            appMatch != null -> {
                val range = appMatch.groups[1]!!.range
                openApp(raw.substring(range.first, range.last + 1))
            }
            else -> speak("Bunu henüz anlayamadım. \"Yardım\" diyebilirsin.")
        }
    }

    private fun help() {
        speak(
            "Şunları yapabilirim: feneri aç, şarjım kaç, WhatsApp aç, alarm kur 07:30, " +
                "zamanlayıcı başlat 5 dakika, Ahmet'i ara, Google'da ara, vardiya planla, " +
                "gelir ekle, gider ekle, bakiye ne kadar, not al, notlarımı oku, hesapla."
        )
    }

    private fun open(intent: Intent, message: String) {
        try {
            startActivity(intent)
            speak(message)
        } catch (e: Exception) {
            speak("Bu işlemi açacak bir uygulama bulamadım.")
        }
    }

    // ───────────── TELEFON KONTROLÜ ─────────────

    private fun torch(on: Boolean) {
        try {
            val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = manager.cameraIdList.firstOrNull {
                val info = manager.getCameraCharacteristics(it)
                info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    info.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            if (id == null) {
                speak("Bu telefonda flaş bulamadım.")
                return
            }
            manager.setTorchMode(id, on)
            speak(if (on) "Fener açıldı." else "Fener kapatıldı.")
        } catch (e: Exception) {
            speak("Fenere erişemedim. Kamera başka bir uygulamada açık olabilir.")
        }
    }

    private fun battery() {
        val status = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = status?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = status?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        if (level < 0 || scale <= 0) {
            speak("Pil bilgisini okuyamadım.")
            return
        }
        val state = status?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
  
