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
        val extra = when (state) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "şarj oluyor"
            BatteryManager.BATTERY_STATUS_FULL -> "tamamen dolu"
            else -> "şarjda değil"
        }
        speak("Pil yüzde ${level * 100 / scale}, $extra.")
    }

    private fun setAlarm(f: String) {
        val match = Regex("(\\d{1,2})(?:\\s*[:. ]\\s*(\\d{2}))?").find(f)
        if (match == null) {
            speak("Saati söyler misin? Örneğin: alarm kur 07:30.")
            return
        }
        val hour = match.groupValues[1].toInt()
        var minute = match.groupValues[2].toIntOrNull() ?: 0
        if (match.groupValues[2].isEmpty() && f.contains("bucuk")) minute = 30
        if (hour > 23 || minute > 59) {
            speak("Bu geçerli bir saat değil.")
            return
        }
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, "AvR")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        open(intent, "Alarm isteği gönderildi: ${clock(hour * 60 + minute)}")
    }

    private fun setTimer(f: String) {
        var seconds = 0L
        for (m in Regex("(\\d+)\\s*(saniye|dakika|dk|saat)").findAll(f)) {
            val value = m.groupValues[1].toLongOrNull() ?: continue
            seconds += when (m.groupValues[2]) {
                "saniye" -> value
                "saat" -> value * 3600
                else -> value * 60
            }
        }
        if (f.contains("yarim saat")) seconds += 1800
        if (seconds <= 0 || seconds > 86400) {
            speak("Süreyi söyler misin? Örneğin: zamanlayıcı başlat 5 dakika.")
            return
        }
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds.toInt())
            .putExtra(AlarmClock.EXTRA_MESSAGE, "AvR")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        open(intent, "Zamanlayıcı isteği gönderildi.")
    }

    private fun search(raw: String, f: String) {
        val marker = Regex("google\\s*['’]?\\s*(da|de)\\b")
        val found = marker.find(f) ?: return
        val before = raw.substring(0, found.range.first)
        val after = raw.substring(found.range.last + 1)
        var query = "$before $after".trim()
        val word = Regex("\\bara\\b").find(fold(query))
        if (word != null) query = query.removeRange(word.range).trim()
        if (query.isEmpty()) {
            speak("Ne aramamı istersin?")
            return
        }
        val url = "https://www.google.com/search?q=" + Uri.encode(query)
        open(Intent(Intent.ACTION_VIEW, Uri.parse(url)), "Google'da arıyorum: $query")
    }

    // ───────────── ARAMA VE UYGULAMALAR ─────────────

    private fun stripSuffix(s: String): String =
        s.replace(Regex("['’]\\p{L}+"), "").trim()

    private fun variants(k: String): List<String> {
        val list = mutableListOf(k)
        for (suffix in listOf("yi", "yu", "i", "u")) {
            if (k.endsWith(suffix) && k.length > suffix.length + 2) {
                list.add(k.dropLast(suffix.length))
            }
        }
        return list
    }

    private fun call(target: String) {
        val clean = stripSuffix(target)
        val digits = clean.filter { it.isDigit() || it == '+' }
        if (digits.length >= 3 && clean.none { it.isLetter() }) {
            dial(digits, digits)
            return
        }
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            pendingContact = clean
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), reqContacts)
            return
        }
        callContact(clean)
    }

    private fun callContact(name: String) {
        val contacts = ArrayList<Pair<String, String>>()
        contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            ),
            null, null, null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val person = cursor.getString(0) ?: continue
                val number = cursor.getString(1) ?: continue
                contacts.add(person to number)
            }
        }

        val wanted = variants(key(name)).filter { it.isNotEmpty() }
        if (wanted.isEmpty()) {
            speak("Kimi aramamı istersin?")
            return
        }
        var matches = contacts.filter { key(it.first) in wanted }
        if (matches.isEmpty()) {
            matches = contacts.filter { c -> wanted.any { key(c.first).startsWith(it) } }
        }
        val names = matches.map { it.first }.distinct()
        when {
            names.isEmpty() -> speak("$name rehberde bulunamadı.")
            names.size > 1 -> speak("Birden fazla kişi buldum: " + names.take(4).joinToString(", ") + ". Tam adını söyle.")
            else -> dial(matches[0].second, matches[0].first)
        }
    }

    private fun dial(number: String, label: String) {
        val intent = Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))
        open(intent, "$label için arama ekranını açıyorum.")
    }

    private fun openApp(spoken: String) {
        val name = fold(stripSuffix(spoken))
            .replace("uygulamasini", "")
            .replace("uygulamasi", "")
        val wanted = variants(key(name)).filter { it.isNotEmpty() }
        if (wanted.isEmpty()) {
            speak("Hangi uygulamayı açayım?")
            return
        }

        val known = mapOf(
            "youtubemusic" to listOf("com.google.android.apps.youtube.music"),
            "youtube" to listOf("com.google.android.youtube"),
            "tiktok" to listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"),
            "capcut" to listOf("com.lemon.lvoverseas"),
            "whatsapp" to listOf("com.whatsapp", "com.whatsapp.w4b"),
            "chrome" to listOf("com.android.chrome"),
            "instagram" to listOf("com.instagram.android")
        )
        for (w in wanted) {
            for (pkg in known[w].orEmpty()) {
                val launch = packageManager.getLaunchIntentForPackage(pkg)
                if (launch != null) {
                    open(launch, "Açıyorum.")
                    return
                }
            }
        }

        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = packageManager.queryIntentActivities(launcher, 0).map {
            it.loadLabel(packageManager).toString() to it.activityInfo.packageName
        }
        val app = apps.firstOrNull { key(it.first) in wanted }
            ?: apps.firstOrNull { a -> wanted.any { it.length >= 3 && key(a.first).startsWith(it) } }
            ?: apps.firstOrNull { a -> wanted.any { it.length >= 3 && key(a.first).contains(it) } }
            ?: apps.firstOrNull { a -> wanted.any { it.length >= 4 && a.second.lowercase(Locale.ROOT).contains(it) } }

        val launch = app?.let { packageManager.getLaunchIntentForPackage(it.second) }
        if (app == null || launch == null) {
            speak("$spoken adında bir uygulama bulamadım.")
        } else {
            open(launch, "${app.first} açılıyor.")
        }
    }

    // ───────────── NOTLAR, CÜZDAN, GEÇMİŞ ─────────────

    private fun load(name: String): JSONArray =
        try {
            JSONArray(prefs.getString(name, "[]"))
        } catch (e: Exception) {
            JSONArray()
        }

    private fun save(name: String, array: JSONArray) {
        prefs.edit().putString(name, array.toString()).apply()
    }

    private fun addHistory(text: String) {
        val history = load("history")
        history.put(text)
        while (history.length() > 50) history.remove(0)
        save("history", history)
    }

    private fun readHistory() {
        val history = load("history")
        val end = history.length() - 1
        val start = maxOf(0, end - 5)
        val items = (start until end).map { history.getString(it) }
        speak(if (items.isEmpty()) "Geçmiş boş." else "Son komutların: " + items.joinToString(". "))
    }

    private fun addNote(text: String) {
        if (text.isEmpty()) {
            speak("Ne not alayım? Örneğin: not al süt alınacak.")
            return
        }
        val notes = load("notes")
        notes.put(text)
        save("notes", notes)
        speak("Not alındı.")
    }

    private fun readNotes() {
        val notes = load("notes")
        if (notes.length() == 0) {
            speak("Hiç notun yok.")
            return
        }
        val start = maxOf(0, notes.length() - 10)
        val items = (start until notes.length()).mapIndexed { i, index ->
            "${i + 1}. ${notes.getString(index)}"
        }
        speak("Notların:\n" + items.joinToString("\n"))
    }

    private fun parseNumber(s: String): Double? =
        s.trimEnd('.', ',')
            .replace(Regex("\\.(?=\\d{3}(\\D|$))"), "")
            .replace(',', '.')
            .toDoubleOrNull()

    private fun format(value: Double): String =
        DecimalFormat("#,##0.##", DecimalFormatSymbols(tr)).format(value)

    private fun addMoney(income: Boolean, rest: String) {
        val restFolded = fold(rest)
        val match = Regex("(\\d[\\d.,]*)(\\s*bin\\b(\\s+\\d{1,3}\\b)?)?").find(restFolded)
        var amount = match?.let { parseNumber(it.groupValues[1]) }
        if (match == null || amount == null || amount <= 0) {
            speak("Tutarı anlayamadım. Örneğin: gider ekle 250 market.")
            return
        }
        if (match.groupValues[2].isNotEmpty()) {
            amount = amount * 1000 + (match.groupValues[3].trim().toDoubleOrNull() ?: 0.0)
        }

        var description = rest.removeRange(match.range).trim()
        val unit = Regex("^(tl\\b|lira\\S*|₺)").find(fold(description))
        if (unit != null) description = description.substring(unit.range.last + 1).trim()
        if (description.isEmpty()) description = "Açıklamasız"

        val wallet = load("wallet")
        wallet.put(
            JSONObject()
                .put("income", income)
                .put("amount", amount)
                .put("text", description)
                .put("time", System.currentTimeMillis())
        )
        save("wallet", wallet)
        val type = if (income) "Gelir" else "Gider"
        speak("$type kaydedildi: ${format(amount)} TL, $description.")
    }

    private fun readBalance() {
        val wallet = load("wallet")
        var income = 0.0
        var expense = 0.0
        for (i in 0 until wallet.length()) {
            val item = wallet.getJSONObject(i)
            if (item.getBoolean("income")) income += item.getDouble("amount")
            else expense += item.getDouble("amount")
        }
        speak(
            "Bakiyen ${format(income - expense)} TL. " +
                "Toplam gelir ${format(income)} TL, toplam gider ${format(expense)} TL."
        )
    }

    private fun deleteLastMoney() {
        val wallet = load("wallet")
        if (wallet.length() == 0) {
            speak("Silinecek kayıt yok.")
            return
        }
        val last = wallet.getJSONObject(wallet.length() - 1)
        wallet.remove(wallet.length() - 1)
        save("wallet", wallet)
        speak("Silindi: ${format(last.getDouble("amount"))} TL, ${last.getString("text")}.")
    }

    // ───────────── VARDİYA VE HESAP ─────────────

    private fun clock(minutes: Int): String {
        val m = ((minutes % 1440) + 1440) % 1440
        return "%02d:%02d".format(m / 60, m % 60)
    }

    private fun planShift(f: String) {
        val times = Regex("\\b(\\d{1,2})(?:[:.](\\d{2}))?\\b").findAll(f).mapNotNull {
            val h = it.groupValues[1].toInt()
            val m = it.groupValues[2].toIntOrNull() ?: 0
            if (h < 24 && m < 60) h * 60 + m else null
        }.toList()

        if (times.size >= 2) {
            prefs.edit().putInt("shift_start", times[0]).putInt("shift_end", times[1]).apply()
        }
        val start = prefs.getInt("shift_start", 22 * 60)
        val end = prefs.getInt("shift_end", 6 * 60)
        val sleep = end + 60
        val wake = sleep + 450
        val caffeine = sleep - 360

        speak(
            "Vardiyan ${clock(start)} ile ${clock(end)} arası. " +
                "Önerim: ${clock(sleep)} gibi uyu, ${clock(wake)} gibi kalk. " +
                "Son kafeini en geç ${clock(caffeine)} saatinde al. Bu genel bir öneridir."
        )
    }

    private fun calculate(text: String) {
        val expression = text
            .replace(Regex("\\.(?=\\d{3}(\\D|$))"), "")
            .replace(Regex("\\s*virgul\\s*"), ".")
            .replace(',', '.')
            .replace("kac eder", "")
            .replace("esittir", "")
            .replace("kac", "")
            .replace("arti", "+")
            .replace("eksi", "-")
            .replace("carpi", "*")
            .replace("kere", "*")
            .replace("bolu", "/")
            .replace('x', '*')
            .replace('×', '*')
            .replace('÷', '/')
            .replace(" ", "")

        var pos = 0

        fun peek(): Char = if (pos < expression.length) expression[pos] else ' '

        fun sum(): Double {
            fun factor(): Double {
                if (peek() == '-') {
                    pos++
                    return -factor()
                }
                if (peek() == '(') {
                    pos++
                    val inner = sum()
                    require(peek() == ')')
                    pos++
                    return inner
                }
                val begin = pos
                while (peek().isDigit() || peek() == '.') pos++
                return expression.substring(begin, pos).toDouble()
            }

            fun term(): Double {
                var value = factor()
                while (peek() == '*' || peek() == '/') {
                    val op = expression[pos++]
                    val next = factor()
                    value = if (op == '*') value * next else value / next
                }
                return value
            }

            var total = term()
            while (peek() == '+' || peek() == '-') {
                val op = expression[pos++]
                val next = term()
                total = if (op == '+') total + next else total - next
            }
            return total
        }

        try {
            val result = sum()
            require(pos == expression.length)
            if (result.isInfinite() || result.isNaN()) speak("Sıfıra bölünemez.")
            else speak("Sonuç: ${format(result)}")
        } catch (e: Exception) {
            speak("Bu işlemi anlayamadım. Örneğin: hesapla 12 çarpı 5.")
        }
    }
}
