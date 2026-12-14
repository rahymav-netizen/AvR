package com.avr.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private lateinit var webView: WebView
    private var tts: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var mediaRecorder: MediaRecorder? = null
    private var isRecordingAudio = false
    private var currentRecordingPath: String = ""

    private val mainHandler = Handler(Looper.getMainLooper())
    private val networkExecutor = Executors.newSingleThreadExecutor()

    private var isContinuousListening = false
    private var isSpeaking = false

    private val prefs by lazy {
        getSharedPreferences("avr_roki_prefs", Context.MODE_PRIVATE)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestRequiredPermissions()

        tts = TextToSpeech(this, this)
        setupSpeechRecognizer()

        webView = WebView(this)
        setContentView(webView)
        setupWebView()
    }

    private fun hasPerm(permission: String): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun requestRequiredPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val perms = arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.CALL_PHONE
            )
            val missing = perms.filter { !hasPerm(it) }
            if (missing.isNotEmpty()) {
                requestPermissions(missing.toTypedArray(), 101)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = true
        settings.mediaPlaybackRequiresUserGesture = false

        webView.webViewClient = WebViewClient()
        webView.webChromeClient = WebChromeClient()
        webView.addJavascriptInterface(AvrBridge(), "AvRBridge")
        webView.loadDataWithBaseURL(null, buildHtmlInterface(), "text/html", "UTF-8", null)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("tr", "TR")
            applyVoiceProfile(prefs.getString("voice_profile", "canan") ?: "canan")
        }
    }

    private fun applyVoiceProfile(profile: String) {
        prefs.edit().putString("voice_profile", profile).apply()
        val engine = tts ?: return
        val voices = engine.voices?.filter { it.locale.language == "tr" } ?: emptyList()

        when (profile) {
            "canan" -> {
                val female = voices.firstOrNull {
                    it.name.contains("female", true) || it.name.contains("tr-tr-x-trg", true)
                }
                if (female != null) engine.voice = female
                engine.setPitch(1.07f)
                engine.setSpeechRate(1.02f)
            }
            "kaan" -> {
                val male = voices.firstOrNull {
                    it.name.contains("male", true) || it.name.contains("tr-tr-x-trm", true)
                }
                if (male != null) engine.voice = male
                engine.setPitch(0.75f)
                engine.setSpeechRate(0.95f)
            }
            "evren" -> {
                engine.setPitch(0.86f)
                engine.setSpeechRate(1.08f)
            }
            "asya" -> {
                val female = voices.firstOrNull {
                    it.name.contains("female", true) || it.name.contains("tr-tr-x-trg", true)
                }
                if (female != null) engine.voice = female
                engine.setPitch(1.16f)
                engine.setSpeechRate(1.06f)
            }
        }
    }
        private fun setupSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                updateUiStatus("DİNLENİYOR • \"${getWakeWord()}\"")
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {
                evaluateJs("if(window.setAudioLevel) setAudioLevel(${rmsdB.coerceIn(0f, 12f)});")
            }

            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                evaluateJs("if(window.setAudioLevel) setAudioLevel(0);")
            }

            override fun onError(error: Int) {
                evaluateJs("if(window.setAudioLevel) setAudioLevel(0);")
                if (isContinuousListening && !isSpeaking && !isRecordingAudio) {
                    mainHandler.postDelayed({ startListeningInternal() }, 450)
                } else {
                    updateUiStatus("BEKLEMEDE • HAZIR")
                }
            }

            override fun onResults(results: Bundle?) {
                val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val spoken = matches?.firstOrNull()?.trim() ?: ""
                if (spoken.isNotEmpty()) {
                    handleSpokenInput(spoken)
                } else if (isContinuousListening && !isSpeaking && !isRecordingAudio) {
                    startListeningInternal()
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
    }

    private fun startListeningInternal() {
        if (isSpeaking || isRecordingAudio) return
        if (!hasPerm(Manifest.permission.RECORD_AUDIO)) {
            requestRequiredPermissions()
            return
        }
        mainHandler.post {
            try {
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                }
                speechRecognizer?.startListening(intent)
            } catch (_: Exception) {
            }
        }
    }

    private fun getWakeWord(): String {
        return prefs.getString("wake_word", "Hey Roki") ?: "Hey Roki"
    }

    private fun handleSpokenInput(rawText: String) {
        val wakeWord = getWakeWord()
        val normalizedInput = rawText.lowercase(Locale("tr", "TR")).replace(",", "").replace(".", "").trim()
        val normalizedWake = wakeWord.lowercase(Locale("tr", "TR")).replace(",", "").replace(".", "").trim()
        val coreName = normalizedWake.removePrefix("hey ").trim()

        val hasWakeMatch = normalizedInput.startsWith(normalizedWake) ||
                (coreName.isNotEmpty() && normalizedInput.startsWith(coreName)) ||
                normalizedInput.contains(normalizedWake)

        if (isContinuousListening && !hasWakeMatch) {
            updateUiStatus("BEKLEMEDE • \"$wakeWord\"")
            mainHandler.postDelayed({ startListeningInternal() }, 300)
            return
        }

        val cleanedCommand = rawText
            .replace(Regex("(?i)^hey[,\\s]*${Regex.escape(coreName)}[,\\s]*"), "")
            .replace(Regex("(?i)^${Regex.escape(normalizedWake)}[,\\s]*"), "")
            .replace(Regex("(?i)^${Regex.escape(coreName)}[,\\s]*"), "")
            .trim()

        if (cleanedCommand.isEmpty()) {
            speakResponse("Dinliyorum dostum, emrin nedir?")
            return
        }

        processCommand(cleanedCommand)
    }

    private fun processCommand(command: String) {
        evaluateJs("if(window.onUserCommand) onUserCommand(${JSONObject.quote(command)});")
        val lower = command.lowercase(Locale("tr", "TR")).trim()

        val nameMatch = Regex("(?:adını|ismini|seslenme adını)\\s+([a-zA-ZçğıöşüÇĞİÖŞÜ0-9\\s]{2,20})\\s+(?:yap|koy|olsun|olarak değiştir)").find(lower)
        if (nameMatch != null) {
            val newName = nameMatch.groupValues[1].trim().replaceFirstChar { it.uppercase(Locale("tr", "TR")) }
            val fullWake = if (newName.lowercase(Locale("tr", "TR")).startsWith("hey ")) newName else "Hey $newName"
            prefs.edit().putString("wake_word", fullWake).apply()
            syncDashboardToWeb()
            speakResponse("Tamamdır dostum, bundan sonra bana '$fullWake' diyerek seslenebilirsin.")
            return
        }

        if (lower.contains("otomasyon izni") || lower.contains("erişilebilirlik")) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK })
            speakResponse("Erişilebilirlik ayarlarını açtım dostum. Listeden AvR Otomasyon Servisini aktif edebilirsin.")
            return
        }

        if (lower.contains(" ardından ") || lower.contains(" sonra ")) {
            val parts = command.split(Regex("(?i)\\s+(?:ardından|sonra)\\s+"))
            val responses = mutableListOf<String>()
            for (part in parts) {
                val res = tryExecuteOfflineCommand(part.trim())
                if (res != null) responses.add(res)
            }
            if (responses.isNotEmpty()) {
                syncDashboardToWeb()
                speakResponse(responses.joinToString(" Ardından "))
                return
            }
        }

        val offlineResult = tryExecuteOfflineCommand(command)
        if (offlineResult != null) {
            syncDashboardToWeb()
            speakResponse(offlineResult)
            return
        }

        if (isNetworkAvailable()) {
            askGeminiOnline(command)
        } else {
            speakResponse("Şu an çevrimdışıyım dostum. Ses kaydı, uygulama açma, WhatsApp mesajı, arama, cüzdan ve not komutlarını internetsiz kullanabilirsin.")
        }
    }

    private fun tryExecuteOfflineCommand(command: String): String? {
        val lower = command.lowercase(Locale("tr", "TR")).trim()

        if (lower.contains("ses kaydet") || lower.contains("ses kaydı başlat") || lower.contains("kaydı başlat")) {
            return startAudioRecording()
        }
        if (lower.contains("kaydı durdur") || lower.contains("ses kaydını durdur") || lower.contains("kayıt durdur")) {
            return stopAudioRecording()
        }

        if (lower.contains("whatsapp") && (lower.contains("mesaj") || lower.contains("yaz") || lower.contains("gönder"))) {
            val regex1 = Regex("(?i)whatsapp['’]?(?:tan|dan| üzerinden)?\\s+([a-zA-ZçğıöşüÇĞİÖŞÜ\\s]+?)['’]?(?:e|a|ye|ya)\\s+(.+?)(?:\\s+(?:yaz|gönder|mesaj at))?$")
            val m1 = regex1.find(command)
            if (m1 != null) {
                val person = m1.groupValues[1].trim()
                val msg = m1.groupValues[2].trim()
                return sendWhatsAppMessage(person, msg)
            }
        }

        if (lower.contains("whatsapp") && lower.contains("ara")) {
            val person = command.replace(Regex("(?i)whatsapp['’]?(?:tan|dan| üzerinden)?|ara|lütfen"), "")
                .replace(Regex("(?i)['’](i|ı|u|ü|yi|yı|yu|yü)\\b"), "")
                .trim()
            if (person.isNotEmpty()) {
                return callViaWhatsApp(person)
            }
        }

        if (lower.startsWith("sms ") || lower.contains("mesaj gönder")) {
            val smsRegex = Regex("(?i)(?:sms\\s+(?:ile\\s+)?)?([a-zA-ZçğıöşüÇĞİÖŞÜ\\s]+?)['’]?(?:e|a|ye|ya)\\s+(.+?)\\s+(?:sms\\s+)?(?:gönder|yaz)$")
            val sm = smsRegex.find(command)
            if (sm != null) {
                val person = sm.groupValues[1].trim()
                val body = sm.groupValues[2].trim()
                val number = findContactNumber(person) ?: return "Rehberde $person bulunamadı."
                val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number")).apply {
                    putExtra("sms_body", body)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                startActivity(smsIntent)
                return "$person için SMS ekranı hazırlandı."
            }
        }

        if (lower.endsWith(" ara") || lower.startsWith("ara ")) {
            val target = command.replace(Regex("(?i)\\b(ara|lütfen)\\b"), "")
                .replace(Regex("(?i)['’](i|ı|u|ü|yi|yı|yu|yü)\\b"), "")
                .trim()
            if (target.isNotEmpty()) {
                val digits = target.filter { it.isDigit() }
                return if (digits.length >= 7) {
                    dialNumber(digits)
                    "$digits aranıyor."
                } else {
                    val number = findContactNumber(target)
                    if (number != null) {
                        dialNumber(number)
                        "$target aranıyor."
                    } else {
                        "Rehberde $target isimli kayıt bulunamadı."
                    }
                }
            }
        }

        if (lower.startsWith("gelir ") || lower.startsWith("gider ")) {
            val isIncome = lower.startsWith("gelir ")
            val numMatch = Regex("(\\d+(?:[.,]\\d+)?)").find(lower)
            if (numMatch != null) {
                val amount = numMatch.groupValues[1].replace(",", ".").toDoubleOrNull() ?: 0.0
                val current = prefs.getFloat("wallet_balance", 2320f).toDouble()
                val updated = if (isIncome) current + amount else current - amount
                prefs.edit().putFloat("wallet_balance", updated.toFloat()).apply()
                return "${amount.toInt()} TL${if (isIncome) "gelir" else "gider"} işlendi. Güncel bakiye ${updated.toInt()} TL."
            }
        }
        if (lower.contains("bakiye") || lower.contains("cüzdan")) {
            val bal = prefs.getFloat("wallet_balance", 2320f).toInt()
            return "Cüzdan bakiyen $bal Türk Lirası."
        }

        if (lower.contains("vardiya")) {
            val timeMatch = Regex("(\\d{1,2}[:.]\\d{2})\\s*(?:-|ile|ve|\\s)\\s*(\\d{1,2}[:.]\\d{2})").find(lower)
            if (timeMatch != null) {
                val shiftText = "${timeMatch.groupValues[1]} -${timeMatch.groupValues[2]}"
                prefs.edit().putString("shift_schedule", shiftText).apply()
                return "Vardiyan $shiftText olarak güncellendi."
            } else {
                val savedShift = prefs.getString("shift_schedule", "00:00 - 08:00") ?: "00:00 - 08:00"
                return "Vardiyan $savedShift olarak planlı."
            }
        }

        if (lower.startsWith("not al ") || lower.startsWith("not ekle ")) {
            val noteText = command.replace(Regex("(?i)^not\\s+(?:al|ekle)\\s+"), "").trim()
            if (noteText.isNotEmpty()) {
                prefs.edit().putString("latest_note", noteText).apply()
                return "Not kaydedildi: $noteText"
            }
        }
        if (lower.contains("notları oku") || lower.contains("notum ne") || lower.contains("son not")) {
            val note = prefs.getString("latest_note", "Kargo gelecek") ?: "Kargo gelecek"
            return "Kayıtlı notun: $note"
        }

        if (lower.contains("alarm")) {
            val t = Regex("(\\d{1,2})[:.](\\d{2})").find(lower)
            if (t != null) {
                val h = t.groupValues[1].toInt()
                val m = t.groupValues[2].toInt()
                startActivity(Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_HOUR, h)
                    putExtra(AlarmClock.EXTRA_MINUTES, m)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                })
                return "Saat %02d:%02d için alarm kuruldu.".format(h, m)
            }
        }
        if (lower.contains("zamanlayıcı") || lower.contains("sayaç")) {
            val m = Regex("(\\d+)\\s*dakika").find(lower)
            if (m != null) {
                startActivity(Intent(AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(AlarmClock.EXTRA_LENGTH, m.groupValues[1].toInt() * 60)
                    putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                })
                return "${m.groupValues[1]} dakikalık zamanlayıcı başlatıldı."
            }
        }

        if (lower.endsWith(" aç") || lower.startsWith("aç ")) {
            val appName = lower.removeSuffix(" aç").removePrefix("aç ").trim()
            if (appName.isNotEmpty() && openInstalledApp(appName)) {
                return "$appName açılıyor."
            }
        }

        return null
    }

    private fun startAudioRecording(): String {
        if (isRecordingAudio) return "Ses kaydı zaten devam ediyor dostum."
        if (!hasPerm(Manifest.permission.RECORD_AUDIO)) {
            requestRequiredPermissions()
            return "Ses kaydı için mikrofon izni gerekiyor."
        }
        return try {
            speechRecognizer?.stopListening()
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_MUSIC), "AvR_Kayitlar")
            if (!dir.exists()) dir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
            val outFile = File(dir, "Roki_Kayit_$stamp.m4a")
            currentRecordingPath = outFile.absolutePath

            mediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(128000)
                setAudioSamplingRate(44100)
                setOutputFile(currentRecordingPath)
                prepare()
                start()
            }
            isRecordingAudio = true
            updateUiStatus("🔴 SES KAYDEDİLİYOR...")
            "Ses kaydı başladı dostum. Bitirmek için 'kaydı durdur' diyebilirsin."
        } catch (e: Exception) {
            isRecordingAudio = false
            "Ses kaydı başlatılırken bir hata oluştu."
        }
    }

    private fun stopAudioRecording(): String {
        if (!isRecordingAudio) return "Şu an aktif bir ses kaydı yok."
        return try {
            mediaRecorder?.stop()
            mediaRecorder?.release()
            mediaRecorder = null
            isRecordingAudio = false
            updateUiStatus("BEKLEMEDE • HAZIR")
            "Ses kaydı kaydedildi dostum."
        } catch (e: Exception) {
            isRecordingAudio = false
            "Ses kaydı durduruldu."
        }
    }

    private fun sendWhatsAppMessage(contactName: String, message: String): String {
        val rawNumber = findContactNumber(contactName) ?: return "Rehberde $contactName bulunamadı dostum."
        val cleanPhone = normalizeTurkishPhone(rawNumber)
        return try {
            AvRAccessibilityService.scheduleAction("SEND_WHATSAPP")
            val url = "https://api.whatsapp.com/send?phone=$cleanPhone&text=${URLEncoder.encode(message, "UTF-8")}"
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                setPackage("com.whatsapp")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            startActivity(intent)
            "WhatsApp üzerinden $contactName kişisine mesaj hazırlanıyor."
        } catch (e: Exception) {
            "WhatsApp açılamadı."
        }
    }

    private fun callViaWhatsApp(contactName: String): String {
        val rawNumber = findContactNumber(contactName) ?: return "Rehberde $contactName bulunamadı dostum."
        val cleanPhone = normalizeTurkishPhone(rawNumber)
        return try {
            AvRAccessibilityService.scheduleAction("CALL_WHATSAPP")
            val url = "https://api.whatsapp.com/send?phone=$cleanPhone"
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                setPackage("com.whatsapp")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            startActivity(intent)
            "WhatsApp üzerinden $contactName aranıyor."
        } catch (e: Exception) {
            "WhatsApp araması başlatılamadı."
        }
    }
        private fun normalizeTurkishPhone(phone: String): String {
        val digits = phone.filter { it.isDigit() }
        return when {
            digits.startsWith("90") && digits.length == 12 -> digits
            digits.startsWith("0") && digits.length == 11 -> "9$digits"
            digits.length == 10 -> "90$digits"
            else -> digits
        }
    }

    private fun askGeminiOnline(userPrompt: String) {
        val apiKey = prefs.getString("gemini_api_key", "")?.trim() ?: ""
        if (apiKey.isEmpty()) {
            speakResponse("Çevrimiçi yapay zeka sohbeti için sağ üstteki ayarlar simgesinden Gemini API anahtarını ekle dostum.")
            return
        }

        val persona = prefs.getString("persona_style", "highsmith") ?: "highsmith"
        val personaInstruction = when (persona) {
            "highsmith" -> "Sen Roki adlı kişisel asistansın. Kullanıcıya 'dostum' diye hitap et. Highsmith gibi zeki, keskin, hafif esprili ve soğukkanlı konuş. Sesli okunacağı için 2-3 cümleyi geçme ve yıldız işareti kullanma."
            "samimi" -> "Sen Roki adlı asistansın. Kullanıcıya 'dostum' diye hitap et. Sıcak, enerjik ve doğal konuş, kısa tut."
            else -> "Sen Roki adlı profesyonel asistansın. Kısa, kibar ve net Türkçe yanıt ver."
        }

        updateUiStatus("ÇEVRİMİÇİ • DÜŞÜNÜLÜYOR...")

        networkExecutor.execute {
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    connectTimeout = 15000
                    readTimeout = 15000
                    doOutput = true
                }

                val payload = JSONObject().apply {
                    put("systemInstruction", JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().put("text", personaInstruction)))
                    })
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().put("text", userPrompt)))
                    }))
                }

                OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(payload.toString()) }

                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val reply = JSONObject(body).getJSONArray("candidates")
                        .getJSONObject(0)
                        .getJSONObject("content")
                        .getJSONArray("parts")
                        .getJSONObject(0)
                        .getString("text")
                        .replace("*", "")
                        .trim()
                    mainHandler.post { speakResponse(reply) }
                } else {
                    mainHandler.post { speakResponse("Gemini bağlantısında hata oluştu (Kod: ${conn.responseCode}).") }
                }
            } catch (e: Exception) {
                mainHandler.post { speakResponse("İnternete ulaşılamadı, çevrimdışı komutlarla devam edebilirsin dostum.") }
            }
        }
    }

    private fun speakResponse(text: String) {
        isSpeaking = true
        evaluateJs("if(window.onAssistantReply) onAssistantReply(${JSONObject.quote(text)});")
        updateUiStatus("KONUŞUYOR • AKTİF")
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "avr_utterance")

        val durationMs = (text.length * 68L).coerceIn(1500L, 12000L)
        mainHandler.postDelayed({
            isSpeaking = false
            if (isContinuousListening && !isRecordingAudio) {
                startListeningInternal()
            } else if (!isRecordingAudio) {
                updateUiStatus("BEKLEMEDE • HAZIR")
            }
        }, durationMs)
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            @Suppress("DEPRECATION")
            return cm.activeNetworkInfo?.isConnected == true
        }
    }

    private fun findContactNumber(nameQuery: String): String? {
        if (!hasPerm(Manifest.permission.READ_CONTACTS)) return null
        val cursor = contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, null
        )
        cursor?.use {
            val nameIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numIdx = it.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            while (it.moveToNext()) {
                val cName = it.getString(nameIdx) ?: continue
                if (cName.lowercase(Locale("tr", "TR")).contains(nameQuery.lowercase(Locale("tr", "TR")))) {
                    return it.getString(numIdx)
                }
            }
        }
        return null
    }

    private fun dialNumber(number: String) {
        val hasCall = hasPerm(Manifest.permission.CALL_PHONE)
        val intent = Intent(if (hasCall) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:$number")).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(intent)
    }

    private fun openInstalledApp(appQuery: String): Boolean {
        val pm = packageManager
        val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
        for (app in apps) {
            val label = pm.getApplicationLabel(app).toString().lowercase(Locale("tr", "TR"))
            if (label.contains(appQuery)) {
                val launch = pm.getLaunchIntentForPackage(app.packageName)
                if (launch != null) {
                    launch.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    startActivity(launch)
                    return true
                }
            }
        }
        return false
    }

    private fun updateUiStatus(statusText: String) {
        evaluateJs("if(window.setStatusText) setStatusText(${JSONObject.quote(statusText)});")
    }

    private fun syncDashboardToWeb() {
        val wake = getWakeWord()
        val voice = prefs.getString("voice_profile", "canan") ?: "canan"
        val persona = prefs.getString("persona_style", "highsmith") ?: "highsmith"
        val shift = prefs.getString("shift_schedule", "00:00 - 08:00") ?: "00:00 - 08:00"
        val wallet = prefs.getFloat("wallet_balance", 2320f).toInt()
        val note = prefs.getString("latest_note", "Kargo gelecek") ?: "Kargo gelecek"
        val online = isNetworkAvailable()

        val js = """
            if(window.syncState) syncState({
                wakeWord: ${JSONObject.quote(wake)},
                voice: ${JSONObject.quote(voice)},
                persona: ${JSONObject.quote(persona)},
                shift: ${JSONObject.quote(shift)},
                wallet: "$wallet ₺",
                note: ${JSONObject.quote(note)},
                online: $online
            });
        """.trimIndent()
        evaluateJs(js)
    }

    private fun evaluateJs(script: String) {
        mainHandler.post { webView.evaluateJavascript(script, null) }
    }

    inner class AvrBridge {
        @JavascriptInterface
        fun onPageReady() { syncDashboardToWeb() }

        @JavascriptInterface
        fun sendCommand(cmd: String) { mainHandler.post { processCommand(cmd) } }

        @JavascriptInterface
        fun toggleListening() {
            mainHandler.post {
                isContinuousListening = !isContinuousListening
                if (isContinuousListening) startListeningInternal()
                else {
                    speechRecognizer?.stopListening()
                    updateUiStatus("BEKLEMEDE • HAZIR")
                }
                evaluateJs("if(window.setListeningActive) setListeningActive($isContinuousListening);")
            }
        }

        @JavascriptInterface
        fun selectVoice(profile: String) {
            mainHandler.post {
                applyVoiceProfile(profile)
                syncDashboardToWeb()
            }
        }

        @JavascriptInterface
        fun saveSettings(wakeWord: String, apiKey: String, persona: String, voice: String) {
            mainHandler.post {
                val cleanWake = wakeWord.trim().ifEmpty { "Hey Roki" }
                prefs.edit()
                    .putString("wake_word", cleanWake)
                    .putString("gemini_api_key", apiKey.trim())
                    .putString("persona_style", persona)
                    .apply()
                applyVoiceProfile(voice)
                syncDashboardToWeb()
            }
        }

        @JavascriptInterface
        fun openAccessibilitySettings() {
            mainHandler.post {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK })
            }
        }
    }

    override fun onDestroy() {
        speechRecognizer?.destroy()
        tts?.stop()
        tts?.shutdown()
        if (isRecordingAudio) {
            try { mediaRecorder?.stop(); mediaRecorder?.release() } catch (_: Exception) {}
        }
        networkExecutor.shutdown()
        super.onDestroy()
    }
        private fun buildHtmlInterface(): String {
        return """
<!DOCTYPE html>
<html lang="tr">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover" />
<title>AvR • Hey Roki</title>
<style>
  :root {
    --bg: #020203;
    --surface: rgba(14, 14, 17, 0.86);
    --border: rgba(255, 255, 255, 0.14);
    --border-strong: rgba(255, 255, 255, 0.48);
    --white: #ffffff;
    --silver: #d4d4d8;
    --dim: #71717a;
  }
  * { box-sizing: border-box; margin: 0; padding: 0; -webkit-tap-highlight-color: transparent; }
  html, body {
    height: 100%; overflow: hidden; background: var(--bg); color: var(--white);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; user-select: none;
  }
  canvas#starfield { position: fixed; inset: 0; width: 100%; height: 100%; pointer-events: none; z-index: 0; }
  #app {
    position: relative; z-index: 1; height: 100%; max-width: 520px; margin: 0 auto;
    display: flex; flex-direction: column; justify-content: space-between;
    padding: max(12px, env(safe-area-inset-top)) 14px max(14px, env(safe-area-inset-bottom)); gap: 8px;
  }
  header { display: flex; justify-content: space-between; align-items: center; }
  .brand-wrap { display: inline-flex; align-items: center; gap: 8px; }
  .brand-svg { width: 44px; height: 28px; filter: drop-shadow(0 0 10px rgba(255,255,255,0.55)); }
  .brand { font-size: 19px; font-weight: 300; letter-spacing: 0.36em; color: var(--white); }
  .brand b { font-weight: 700; }
  .hdr-btn {
    width: 40px; height: 40px; border-radius: 13px; background: var(--surface);
    border: 1px solid var(--border); color: var(--white); font-size: 16px;
    display: grid; place-items: center; backdrop-filter: blur(10px);
  }
  .status-row { display: flex; justify-content: center; }
  .status-pill {
    display: inline-flex; align-items: center; gap: 7px; padding: 5px 14px; border-radius: 99px;
    background: rgba(255, 255, 255, 0.05); border: 1px solid var(--border);
    font-size: 10px; letter-spacing: 0.14em; color: var(--silver);
  }
  .dot { width: 7px; height: 7px; border-radius: 50%; background: var(--white); box-shadow: 0 0 10px rgba(255,255,255,0.9); }
  #stage { position: relative; flex: 1 1 auto; min-height: 245px; }
  canvas#orb { position: absolute; inset: 0; width: 100%; height: 100%; }
  .node-card {
    position: absolute; width: 39%; padding: 9px 11px; text-align: left; color: var(--white);
    font: inherit; background: linear-gradient(145deg, rgba(255,255,255,0.08), rgba(255,255,255,0.02));
    border: 1px solid var(--border); border-radius: 14px; backdrop-filter: blur(10px);
  }
  .node-card small { display: block; font-size: 8.5px; letter-spacing: 0.16em; color: var(--dim); }
  .node-card span { display: block; margin-top: 3px; font-size: 12.5px; font-weight: 600; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  #c1 { left: 0; top: 8px; } #c2 { right: 0; top: 8px; } #c3 { left: 0; bottom: 8px; } #c4 { right: 0; bottom: 8px; }
  #chat { max-height: 112px; overflow-y: auto; display: flex; flex-direction: column; gap: 6px; scrollbar-width: none; }
  .msg { max-width: 86%; padding: 8px 12px; border-radius: 15px; font-size: 12.5px; line-height: 1.4; word-wrap: break-word; }
  .me { align-self: flex-end; background: rgba(255,255,255,0.15); border: 1px solid var(--border-strong); border-bottom-right-radius: 4px; color: var(--white); }
  .ai { align-self: flex-start; background: var(--surface); border: 1px solid var(--border); border-left: 3px solid var(--white); border-bottom-left-radius: 4px; color: var(--silver); }
  canvas#wave { width: 100%; height: 22px; display: block; }
  form { display: flex; gap: 8px; }
  input, select {
    width: 100%; background: var(--surface); border: 1px solid var(--border);
    color: var(--white); border-radius: 99px; padding: 11px 15px; font: inherit; font-size: 13.5px; outline: none;
  }
  form button {
    flex: 0 0 44px; height: 44px; border-radius: 50%; border: 1px solid var(--border-strong);
    background: rgba(255,255,255,0.14); color: var(--white); font-size: 17px;
  }
  #listen {
    width: 100%; padding: 14px; border-radius: 99px; border: 1px solid var(--white);
    color: #050505; font: inherit; font-size: 13px; font-weight: 800; letter-spacing: 0.24em;
    background: linear-gradient(120deg, #d4d4d8, #ffffff 50%, #d4d4d8);
    box-shadow: 0 0 26px rgba(255, 255, 255, 0.32);
  }
  .on #listen { color: var(--white); background: #141416; border-color: var(--white); }
  #sheet {
    position: fixed; inset: 0; background: rgba(0, 0, 0, 0.86); backdrop-filter: blur(8px);
    display: none; align-items: flex-end; justify-content: center; z-index: 20;
  }
  #sheet.open { display: flex; }
  .panel {
    width: 100%; max-width: 520px; max-height: 90vh; overflow-y: auto; background: #0a0a0c;
    border-top: 1px solid var(--border-strong); border-radius: 24px 24px 0 0;
    padding: 20px 18px max(22px, env(safe-area-inset-bottom));
  }
  .panel h2 { font-size: 13px; letter-spacing: 0.2em; color: var(--white); margin-bottom: 10px; }
  .panel label { display: block; font-size: 10.5px; color: var(--dim); margin: 10px 0 5px; }
  .panel input, .panel select { border-radius: 12px; }
  .voice-grid { display: grid; grid-template-columns: repeat(2, 1fr); gap: 7px; }
  .v-opt {
    border: 1px solid var(--border); background: rgba(255,255,255,0.03); color: var(--silver);
    padding: 9px 10px; border-radius: 12px; text-align: left; font: inherit; font-size: 12px; font-weight: 600;
  }
  .v-opt small { display: block; font-size: 9.5px; font-weight: 400; color: var(--dim); margin-top: 2px; }
  .v-opt.sel { border-color: var(--white); background: rgba(255,255,255,0.16); color: var(--white); }
  .auto-btn {
    width: 100%; margin-top: 10px; padding: 10px; border-radius: 12px;
    border: 1px dashed var(--border-strong); background: rgba(255,255,255,0.05); color: var(--white); font-size: 11.5px;
  }
  .row { display: flex; gap: 10px; margin-top: 16px; }
  .row button { flex: 1; padding: 12px; border-radius: 99px; font: inherit; font-weight: 700; border: 1px solid var(--border); background: none; color: var(--white); }
  .row .save { background: var(--white); border-color: var(--white); color: #050505; }
</style>
</head>
<body>
<canvas id="starfield"></canvas>
<div id="app">
  <header>
    <div class="brand-wrap">
      <svg class="brand-svg" viewBox="0 0 92 52" fill="none" xmlns="http://www.w3.org/2000/svg">
        <defs>
          <linearGradient id="avrChrome" x1="4" y1="4" x2="88" y2="48" gradientUnits="userSpaceOnUse">
            <stop offset="0%" stop-color="#ffffff"/>
            <stop offset="40%" stop-color="#e4e4e7"/>
            <stop offset="75%" stop-color="#a1a1aa"/>
            <stop offset="100%" stop-color="#ffffff"/>
          </linearGradient>
        </defs>
        <path d="M8 44L25 8L41 44L54 18" stroke="url(#avrChrome)" stroke-width="3.8" stroke-linecap="round" stroke-linejoin="round"/>
        <path d="M13 31C21 25 30 27 36 35" stroke="#ffffff" stroke-width="2.6" stroke-linecap="round"/>
        <path d="M50 14H71C78 14 82 18 82 23.5C82 29 78 33 71 33H56L79 45" stroke="url(#avrChrome)" stroke-width="3.8" stroke-linecap="round" stroke-linejoin="round"/>
        <circle cx="25" cy="8" r="1.8" fill="#ffffff"/>
        <circle cx="79" cy="45" r="1.6" fill="#ffffff"/>
      </svg>
      <div class="brand">A<b>v</b>R</div>
    </div>
    <button class="hdr-btn" id="cfgBtn" aria-label="Ayarlar">⚙</button>
  </header>

  <div class="status-row">
    <div class="status-pill">
      <span class="dot"></span>
      <span id="statusText">BEKLEMEDE • "HEY ROKİ" HAZIR</span>
    </div>
  </div>

  <section id="stage">
    <canvas id="orb"></canvas>
    <button class="node-card" id="c1"><small>🎙 UYANDIRMA</small><span id="nodeWake">Hey Roki</span></button>
    <button class="node-card" id="c2"><small>⏰ VARDİYA</small><span id="nodeShift">00:00 - 08:00</span></button>
    <button class="node-card" id="c3"><small>💰 CÜZDAN</small><span id="nodeWallet">2.320 ₺</span></button>
    <button class="node-card" id="c4"><small>📝 NOTLAR</small><span id="nodeNote">Kargo gelecek</span></button>
  </section>

  <div id="chat"></div>
  <canvas id="wave" width="360" height="22"></canvas>

  <form id="form">
    <input id="cmd" placeholder="Komut yaz veya seslen…" autocomplete="off" />
    <button type="submit" aria-label="Gönder">➤</button>
  </form>

  <button id="listen">🎙 DİNLE (HEY ROKİ)</button>
</div>

<div id="sheet">
  <div class="panel">
    <h2>⚙ ASİSTAN & SES AYARLARI</h2>
    <label for="wakeInput">Asistan Adı (Uyandırma Kelimesi)</label>
    <input id="wakeInput" placeholder="Örn: Hey Roki" />

    <label>Asistan Sesi (Kadın & Erkek)</label>
    <div class="voice-grid" id="voiceGrid">
      <button type="button" class="v-opt sel" data-v="canan">Canan<small>Doğal Kadın</small></button>
      <button type="button" class="v-opt" data-v="kaan">Kaan<small>Tok Erkek</small></button>
      <button type="button" class="v-opt" data-v="evren">Evren<small>Yapay Zeka</small></button>
      <button type="button" class="v-opt" data-v="asya">Asya<small>Sıcak Kadın</small></button>
    </div>

    <label for="apiInput">Gemini API Anahtarı (Çevrimiçi Zeka)</label>
    <input id="apiInput" type="password" placeholder="AIzaSy..." />

    <label for="personaSelect">Konuşma Karakteri</label>
    <select id="personaSelect">
      <option value="highsmith">Highsmith (Zeki, Keskin & Esprili)</option>
      <option value="samimi">Samimi Dost (Sıcak & Enerjik)</option>
      <option value="profesyonel">Profesyonel (Net & Resmi)</option>
    </select>

    <button type="button" class="auto-btn" onclick="AvRBridge.openAccessibilitySettings()">⚡ WhatsApp Otomatik Gönderme İznini Aç</button>

    <div class="row">
      <button type="button" id="cancel">Vazgeç</button>
      <button type="button" class="save" id="save">Kaydet</button>
    </div>
  </div>
</div>

<script>
"use strict";
const $ = s => document.querySelector(s);
const native = () => window.AvRBridge;
let target = 0, level = 0, lastAudio = 0, listening = false;
let currentState = { wakeWord: "Hey Roki", shift: "00:00 - 08:00", wallet: "2.320 ₺", note: "Kargo gelecek", voice: "canan", persona: "highsmith" };

function appendMsg(role, text) {
  const d = document.createElement("div");
  d.className = "msg " + (role === "user" ? "me" : "ai");
  d.textContent = String(text);
  const chat = $("#chat");
  chat.appendChild(d);
  while (chat.children.length > 30) chat.firstChild.remove();
  chat.scrollTop = chat.scrollHeight;
}

window.setAudioLevel = v => { const n = Number(v); if (Number.isFinite(n)) { target = Math.max(0, Math.min(1, n > 1 ? n / 12 : n)); lastAudio = performance.now(); } };
window.setStatusText = txt => { $("#statusText").textContent = String(txt).toUpperCase(); };
window.onUserCommand = txt => appendMsg("user", txt);
window.onAssistantReply = txt => appendMsg("ai", txt);
window.setListeningActive = on => {
  listening = !!on;
  $("#app").classList.toggle("on", listening);
  const wake = (currentState.wakeWord || "HEY ROKİ").toUpperCase();
  $("#listen").textContent = listening ? "⚪ DİNLENİYOR (" + wake + ")" : "🎙 DİNLE (" + wake + ")";
  if (!listening) target = 0;
};
window.syncState = st => {
  if (!st) return;
  Object.assign(currentState, st);
  $("#nodeWake").textContent = currentState.wakeWord;
  $("#nodeShift").textContent = currentState.shift;
  $("#nodeWallet").textContent = currentState.wallet;
  $("#nodeNote").textContent = currentState.note;
  $("#personaSelect").value = currentState.persona || "highsmith";
  document.querySelectorAll("#voiceGrid .v-opt").forEach(b => b.classList.toggle("sel", b.dataset.v === currentState.voice));
  window.setListeningActive(listening);
};

$("#listen").onclick = () => { if (native() && native().toggleListening) native().toggleListening(); };
$("#form").onsubmit = e => {
  e.preventDefault();
  const val = $("#cmd").value.trim();
  if (!val) return;
  $("#cmd").value = "";
  if (native() && native().sendCommand) native().sendCommand(val);
};
$("#voiceGrid").onclick = e => {
  const btn = e.target.closest(".v-opt");
  if (!btn) return;
  currentState.voice = btn.dataset.v;
  document.querySelectorAll("#voiceGrid .v-opt").forEach(b => b.classList.toggle("sel", b === btn));
  if (native() && native().selectVoice) native().selectVoice(currentState.voice);
};
function openSheet() {
  $("#wakeInput").value = currentState.wakeWord || "Hey Roki";
  $("#sheet").classList.add("open");
}
const closeSheet = () => $("#sheet").classList.remove("open");
$("#cfgBtn").onclick = openSheet;
document.querySelectorAll(".node-card").forEach(c => c.onclick = openSheet);
$("#cancel").onclick = closeSheet;
$("#sheet").onclick = e => { if (e.target.id === "sheet") closeSheet(); };
$("#save").onclick = () => {
  const w = $("#wakeInput").value.trim() || "Hey Roki";
  const k = $("#apiInput").value.trim();
  const p = $("#personaSelect").value;
  currentState.wakeWord = w;
  currentState.persona = p;
  $("#nodeWake").textContent = w;
  window.setListeningActive(listening);
  closeSheet();
  if (native() && native().saveSettings) native().saveSettings(w, k, p, currentState.voice);
};

const scv = $("#starfield"), sg = scv.getContext("2d");
let SW = 0, SH = 0;
const bgStars = Array.from({ length: 75 }, () => ({ x: Math.random(), y: Math.random(), r: 0.5 + Math.random() * 1.15, a: 0.25 + Math.random() * 0.65, tw: Math.random() * 6 }));
const shootingStars = [];
function spawnShootingStar() {
  const fromTop = Math.random() > 0.35;
  shootingStars.push({
    x: fromTop ? Math.random() * SW : -20, y: fromTop ? -20 : Math.random() * SH * 0.65,
    vx: 4.5 + Math.random() * 5.5, vy: 3.0 + Math.random() * 4.5,
    len: 60 + Math.random() * 90, life: 1.0, decay: 0.013 + Math.random() * 0.012
  });
}
function resizeStars() {
  const d = Math.min(devicePixelRatio || 1, 2);
  SW = innerWidth; SH = innerHeight;
  scv.width = SW * d; scv.height = SH * d;
  sg.setTransform(d, 0, 0, d, 0, 0);
}
resizeStars();
addEventListener("resize", resizeStars);

const cv = $("#orb"), g = cv.getContext("2d"), wcv = $("#wave"), wg = wcv.getContext("2d");
let W = 0, H = 0;
function resizeOrb() {
  const r = cv.getBoundingClientRect(), d = Math.min(devicePixelRatio || 1, 2);
  W = r.width; H = r.height; cv.width = W * d; cv.height = H * d; g.setTransform(d, 0, 0, d, 0, 0);
}
new ResizeObserver(resizeOrb).observe(cv);

const rings = [
  { r: 1.00, tx: 1.05, tz: 0.20, s: 0.55, c: "255,255,255", w: 2.1, f: 6 },
  { r: 0.90, tx: -0.85, tz: 0.75, s: -0.42, c: "212,212,216", w: 1.4, f: 5 },
  { r: 1.10, tx: 0.35, tz: -0.95, s: 0.30, c: "161,161,170", w: 1.2, f: 8 },
  { r: 0.72, tx: 1.45, tz: -0.35, s: -0.80, c: "255,255,255", w: 1.0, f: 4 },
  { r: 1.24, tx: 1.25, tz: 0.05, s: 0.18, c: "228,228,231", w: 0.6, f: 0 }
];
const dots = Array.from({ length: 64 }, (_, i) => ({ a: i * 2.399, y: 1 - 2 * (i + 0.5) / 64, d: 1.04 + (i % 7) * 0.06 }));
function project(x, y, z, cx, cy) {
  const k = 3.6 / (3.6 - z / Math.max(1, Math.min(W, H) * 0.25));
  return [cx + x * k, cy + y * k, z];
}
function drawLinks(cx, cy, R, t) {
  const box = cv.getBoundingClientRect();
  document.querySelectorAll(".node-card").forEach((c, i) => {
    const b = c.getBoundingClientRect(), left = i % 2 === 0, top = i < 2;
    const x = (left ? b.right : b.left) - box.left + (left ? -14 : 14);
    const y = (top ? b.bottom : b.top) - box.top;
    const a = Math.atan2(y - cy, x - cx);
    const ex = cx + Math.cos(a) * R * 1.06, ey = cy + Math.sin(a) * R * 1.06;
    const gr = g.createLinearGradient(x, y, ex, ey);
    gr.addColorStop(0, "rgba(255,255,255,0.22)"); gr.addColorStop(1, "rgba(255,255,255,0.75)");
    g.strokeStyle = gr; g.lineWidth = 0.85;
    g.beginPath(); g.moveTo(x, y); g.lineTo(x, (y + ey) / 2); g.lineTo(ex, ey); g.stroke();
    const p = (t * 0.45 + i * 0.25) % 1, m = (y + ey) / 2;
    const px = p < 0.5 ? x : x + (ex - x) * (p - 0.5) * 2;
    const py = p < 0.5 ? y + (m - y) * p * 2 : m + (ey - m) * (p - 0.5) * 2;
    g.fillStyle = "rgba(255,255,255,0.95)"; g.beginPath(); g.arc(px, py, 1.8, 0, Math.PI * 2); g.fill();
  });
}

let time = 0, spin = 0, prev = performance.now(), wavePhase = 0;
function frame(now) {
  requestAnimationFrame(frame);
  const dt = Math.min(0.05, (now - prev) / 1000); prev = now; time += dt;
  sg.clearRect(0, 0, SW, SH);
  for (const s of bgStars) {
    const alpha = s.a * (0.65 + 0.35 * Math.sin(time * 2 + s.tw));
    sg.fillStyle = "rgba(255,255,255," + alpha.toFixed(3) + ")";
    sg.beginPath(); sg.arc(s.x * SW, s.y * SH, s.r, 0, Math.PI * 2); sg.fill();
  }
  if (Math.random() < 0.048 && shootingStars.length < 7) spawnShootingStar();
  for (let i = shootingStars.length - 1; i >= 0; i--) {
    const st = shootingStars[i];
    st.x += st.vx; st.y += st.vy; st.life -= st.decay;
    if (st.life <= 0 || st.x > SW + 100 || st.y > SH + 100) { shootingStars.splice(i, 1); continue; }
    const mag = Math.hypot(st.vx, st.vy), tx = st.x - (st.vx / mag) * st.len, ty = st.y - (st.vy / mag) * st.len;
    const grad = sg.createLinearGradient(st.x, st.y, tx, ty);
    grad.addColorStop(0, "rgba(255,255,255," + (st.life * 0.95).toFixed(3) + ")");
    grad.addColorStop(1, "rgba(255,255,255,0)");
    sg.strokeStyle = grad; sg.lineWidth = 1.4; sg.beginPath(); sg.moveTo(st.x, st.y); sg.lineTo(tx, ty); sg.stroke();
  }

  if (now - lastAudio > 300) target *= 0.9;
  level += (target - level) * (target > level ? 0.35 : 0.1);
  spin += dt * (1 + level * 2.5 + (listening ? 0.6 : 0));

  if (W && H) {
    const cx = W / 2, cy = H / 2;
    const base = Math.max(38, Math.min(W * 0.27, H * 0.29, H / 2 - 58));
    const R = base * (1 + 0.035 * Math.sin(time * 1.6) + 0.16 * level);
    g.clearRect(0, 0, W, H);
    g.globalCompositeOperation = "lighter";
    const glow = g.createRadialGradient(cx, cy, 0, cx, cy, R * 1.35);
    glow.addColorStop(0, "rgba(255,255,255," + (0.26 + level * 0.42).toFixed(3) + ")");
    glow.addColorStop(0.25, "rgba(212,212,216," + (0.14 + level * 0.22).toFixed(3) + ")");
    glow.addColorStop(1, "rgba(0,0,0,0)");
    g.fillStyle = glow; g.beginPath(); g.arc(cx, cy, R * 1.35, 0, Math.PI * 2); g.fill();
    drawLinks(cx, cy, R, time);
    rings.forEach((o, n) => {
      const N = 96, pts = [], ry = spin * o.s, tx = o.tx + 0.18 * Math.sin(time * 0.5 + n);
      for (let i = 0; i <= N; i++) {
        const a = (i / N) * Math.PI * 2, wave = o.f ? Math.sin(a * o.f + time * 3 + n) * (0.015 + level * 0.13) : 0;
        let x = Math.cos(a) * R * o.r * (1 + wave), y = Math.sin(a) * R * o.r * (1 + wave), z = 0;
        [y, z] = [y * Math.cos(tx) - z * Math.sin(tx), y * Math.sin(tx) + z * Math.cos(tx)];
        [x, z] = [x * Math.cos(ry) + z * Math.sin(ry), -x * Math.sin(ry) + z * Math.cos(ry)];
        [x, y] = [x * Math.cos(o.tz) - y * Math.sin(o.tz), x * Math.sin(o.tz) + y * Math.cos(o.tz)];
        pts.push(project(x, y, z, cx, cy));
      }
      for (let i = 0; i < N; i += 4) {
        const depth = Math.max(0, Math.min(1, (pts[i + 2][2] / (R * o.r) + 1) / 2));
        const path = () => { g.beginPath(); g.moveTo(pts[i][0], pts[i][1]); for (let j = 1; j <= 4; j++) g.lineTo(pts[i + j][0], pts[i + j][1]); g.stroke(); };
        g.strokeStyle = "rgba(" + o.c + "," + (0.04 + depth * 0.09).toFixed(3) + ")"; g.lineWidth = o.w * 4.5; path();
        g.strokeStyle = "rgba(" + o.c + "," + (0.22 + depth * 0.72).toFixed(3) + ")"; g.lineWidth = o.w * (0.6 + depth * 0.7); path();
      }
    });
    dots.forEach(p => {
      const a = p.a + spin * 0.35, s = Math.sqrt(1 - p.y * p.y), rr = R * p.d * (1 + level * 0.2);
      const q = project(Math.cos(a) * s * rr, p.y * rr, Math.sin(a) * s * rr, cx, cy);
      g.fillStyle = "rgba(255,255,255," + (0.15 + 0.6 * (q[2] / rr + 1) / 2).toFixed(3) + ")";
      g.beginPath(); g.arc(q[0], q[1], 0.7 + level * 1.3, 0, Math.PI * 2); g.fill();
    });
    g.globalCompositeOperation = "source-over";
  }

  wg.clearRect(0, 0, 360, 22); wavePhase += 0.08;
  const amp = 2.5 + level * 11;
  for (let k = 0; k < 2; k++) {
    wg.beginPath(); wg.strokeStyle = k ? "rgba(255,255,255,0.22)" : "rgba(255,255,255,0.78)"; wg.lineWidth = k ? 1 : 1.5;
    for (let x = 0; x <= 360; x += 4) {
      const env = Math.sin((x / 360) * Math.PI), y = 11 + Math.sin(x * 0.045 + wavePhase + k) * amp * env;
      if (x === 0) wg.moveTo(x, y); else wg.lineTo(x, y);
    }
    wg.stroke();
  }
}
requestAnimationFrame(frame);
window.onload = () => { if (native() && native().onPageReady) native().onPageReady(); };
</script>
</body>
</html>
        """.trimIndent()
    }
}
