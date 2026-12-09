package pl.edith.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQ_PERMISSIONS = 2026
        private const val PREFS_NAME = "edith_native_prefs"
        private const val DEFAULT_PRIMARY_URL = "https://openrouter.ai/api/v1"
        private const val DEFAULT_PRIMARY_MODEL = "nvidia/nemotron-3.5-super-vl:free"
        private const val DEFAULT_JARVIS_HOST = "192.168.1.50"
        private const val DEFAULT_JARVIS_PORT = 8765
        private const val DEFAULT_JARVIS_PHONE = "+48500100200"
    }

    private val uiScope = CoroutineScope(Dispatchers.Main + Job())
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var rootContainer: FrameLayout
    private lateinit var mainLayout: LinearLayout
    private var micBannerView: TextView? = null
    private var logView: TextView? = null
    private var previewView: PreviewView? = null
    private var cameraProvider: ProcessCameraProvider? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var isSpeaking = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening = false
    private var alwaysOnActive = true
    private var jarvisSessionActive = false

    private var lastHeardStatus = "MIC ALWAYS-ON // CZEKAM NA 'EDITH, ...'"
    private var currentScreen = "menu"
    private var cameraRunning = false

    private val conversationHistory = mutableListOf<Pair<String, String>>()
    private val contacts = mutableListOf<Pair<String, String>>()

    private val bgColor = Color.parseColor("#040A14")
    private val panelColor = Color.parseColor("#081A2E")
    private val cyanColor = Color.parseColor("#8CE8FF")
    private val blueAccent = Color.parseColor("#2EB8FF")
    private val textColor = Color.parseColor("#D6F4FF")
    private val mutedColor = Color.parseColor("#5C9EB8")

    private val listenRunnable = object : Runnable {
        override fun run() {
            if (alwaysOnActive && !isSpeaking && !isListening) {
                startContinuousSpeechListening()
            }
            mainHandler.postDelayed(this, 3200L)
        }
    }

    private val clockRunnable = object : Runnable {
        override fun run() {
            val now = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            findViewById<TextView?>(9901)?.text = now
            mainHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        loadContactsFromPrefs()
        ensureRuntimePermissions()
        initTextToSpeech()
        initSpeechRecognizer()

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(bgColor)
        }
        mainLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(16)
            setPadding(pad, pad, pad, pad)
        }
        rootContainer.addView(
            mainLayout,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(rootContainer)

        showMenuScreen()
        mainHandler.post(clockRunnable)
        mainHandler.postDelayed(listenRunnable, 1500L)
    }

    override fun onDestroy() {
        alwaysOnActive = false
        mainHandler.removeCallbacks(listenRunnable)
        mainHandler.removeCallbacks(clockRunnable)
        stopCameraPreview()
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun ensureRuntimePermissions() {
        val needed = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE
        )
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQ_PERMISSIONS)
        }
    }

    // -------------------------------------------------------------------------
    // PREFERENCES & CONTACTS
    // -------------------------------------------------------------------------

    private fun prefs() = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)

    private fun primaryUrl(): String =
        prefs().getString("primary_url", DEFAULT_PRIMARY_URL)?.trim().orEmpty().ifEmpty { DEFAULT_PRIMARY_URL }

    private fun primaryKey(): String =
        prefs().getString("primary_key", "")?.trim().orEmpty()

    private fun primaryModel(): String =
        prefs().getString("primary_model", DEFAULT_PRIMARY_MODEL)?.trim().orEmpty().ifEmpty { DEFAULT_PRIMARY_MODEL }

    private fun backupUrl(): String =
        prefs().getString("backup_url", "")?.trim().orEmpty()

    private fun backupKey(): String =
        prefs().getString("backup_key", "")?.trim().orEmpty()

    private fun backupModel(): String =
        prefs().getString("backup_model", "")?.trim().orEmpty()

    private fun jarvisHost(): String =
        prefs().getString("jarvis_host", DEFAULT_JARVIS_HOST)?.trim().orEmpty().ifEmpty { DEFAULT_JARVIS_HOST }

    private fun jarvisPort(): Int =
        prefs().getInt("jarvis_port", DEFAULT_JARVIS_PORT)

    private fun jarvisPhone(): String =
        prefs().getString("jarvis_phone", DEFAULT_JARVIS_PHONE)?.trim().orEmpty().ifEmpty { DEFAULT_JARVIS_PHONE }

    private fun loadContactsFromPrefs() {
        contacts.clear()
        val rawJson = prefs().getString("contacts_json", null)
        if (!rawJson.isNullOrBlank()) {
            try {
                val arr = JSONArray(rawJson)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name", "Kontakt").trim()
                    val phone = obj.optString("phone", "").trim()
                    if (phone.isNotEmpty()) {
                        contacts.add(name to phone)
                    }
                }
            } catch (_: Exception) {
            }
        }
        if (contacts.isEmpty()) {
            contacts.add("J.A.R.V.I.S." to jarvisPhone())
            contacts.add("Stark Lab" to "+48500300400")
        }
    }

    private fun saveContactsToPrefs() {
        val arr = JSONArray()
        for ((name, phone) in contacts) {
            arr.put(JSONObject().put("name", name).put("phone", phone))
        }
        prefs().edit().putString("contacts_json", arr.toString()).apply()
    }

    // -------------------------------------------------------------------------
    // SPEECH-TO-TEXT (ALWAYS-ON) & TEXT-TO-SPEECH
    // -------------------------------------------------------------------------

    private fun initTextToSpeech() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val langRes = tts?.setLanguage(Locale("pl", "PL"))
                ttsReady = langRes != TextToSpeech.LANG_MISSING_DATA && langRes != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }
    }

    private fun speakPolish(text: String, speaker: String = "edith") {
        val cleaned = text.replace(Regex("[*#`_•|]+"), " ").replace(Regex("\\s+"), " ").trim()
        if (cleaned.isEmpty() || !ttsReady) return
        isSpeaking = true
        try {
            if (speaker == "jarvis") {
                tts?.setPitch(0.86f)
                tts?.setSpeechRate(1.0f)
            } else {
                tts?.setPitch(1.0f)
                tts?.setSpeechRate(1.0f)
            }
            tts?.speak(cleaned, TextToSpeech.QUEUE_FLUSH, null, "edith_utt_${System.currentTimeMillis()}")
        } catch (_: Exception) {
        }
        val approxHoldMs = (cleaned.length * 48L).coerceIn(900L, 4500L)
        mainHandler.postDelayed({ isSpeaking = false }, approxHoldMs)
    }

    private fun initSpeechRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    isListening = false
                }

                override fun onError(error: Int) {
                    isListening = false
                }

                override fun onResults(results: Bundle?) {
                    isListening = false
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val heard = matches?.firstOrNull()?.trim().orEmpty()
                    if (heard.isNotEmpty() && !isSpeaking) {
                        handleSpokenUtterance(heard)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }
    }

    private fun startContinuousSpeechListening() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            lastHeardStatus = "BRAK UPRAWNIENIA MIKROFONU"
            refreshMicBanner()
            return
        }
        val rec = speechRecognizer ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "pl-PL")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        try {
            isListening = true
            rec.startListening(intent)
        } catch (_: Exception) {
            isListening = false
        }
    }

    // -------------------------------------------------------------------------
    // VOICE ROUTING & COMMANDS
    // -------------------------------------------------------------------------

    private fun extractEdithCommand(text: String): String? {
        val regex = Regex(
            "^(?:hej\\s+|ej\\s+|ok\\s+|okay\\s+)?e\\.?d\\.?i\\.?t\\.?h+(?:u|o|e)?[\\s,:;\\-!?]+(.+)$",
            RegexOption.IGNORE_CASE
        )
        val match = regex.find(text.trim()) ?: return null
        val cmd = match.groupValues[1].trim()
        return if (cmd.isNotEmpty()) cmd else null
    }

    private fun isExitJarvisCommand(text: String): Boolean {
        val norm = text.trim().lowercase(Locale.getDefault()).replace(Regex("\\s+"), " ")
        return listOf(
            "koniec jarvis",
            "koniec z jarvisem",
            "rozłącz z jarvisem",
            "rozłącz jarvis",
            "wyjdź z jarvisa",
            "wróć do edith",
            "rozmowa z edith"
        ).any { norm.contains(it) }
    }

    private fun isVisualQuestion(text: String): Boolean {
        val norm = text.trim().lowercase(Locale.getDefault()).replace(Regex("\\s+"), " ")
        val cues = listOf(
            "co to jest", "co to za", "co widzisz", "co trzymam", "co pokazuję", "co pokazuje",
            "na co wskazuję", "na co pokazuje", "który", "które", "którą", "ręką", "rękami",
            "dłonią", "dłońmi", "palcem", "pod kamerą", "przed kamerą", "na kamerze", "w kadrze",
            "spójrz", "zobacz"
        )
        return cues.any { norm.contains(it) }
    }

    private fun handleSpokenUtterance(phrase: String) {
        lastHeardStatus = "SŁYSZĘ: $phrase"
        refreshMicBanner()

        if (jarvisSessionActive) {
            if (isExitJarvisCommand(phrase)) {
                jarvisSessionActive = false
                val msg = "Rozłączono z trybem JARVIS. Wracam do hasła Edith."
                appendHudLog("JARVIS: $msg")
                speakPolish(msg, "edith")
                return
            }
            sendQuestionToJarvis(phrase)
            return
        }

        val edithCmd = extractEdithCommand(phrase) ?: return
        executeEdithCommand(edithCmd, fromVoice = true)
    }

    private fun executeEdithCommand(command: String, fromVoice: Boolean) {
        val c = command.trim().lowercase(Locale.getDefault()).replace(Regex("\\s+"), " ")

        if (c.contains("zadzwoń do jarvisa") || c.contains("zadzwoń do jarvis") || c.contains("zadzwoń na jarvis")) {
            callPhone(jarvisPhone(), speakLabel = "Dzwonię do Jarvisa.")
            return
        }

        val numMatch = Regex("(?:zadzwoń|połącz|wybierz numer)\\s+(?:na\\s+|do\\s+)?([+\\d][\\d\\s\\-]{4,})").find(c)
        if (numMatch != null) {
            val digits = numMatch.groupValues[1].replace(Regex("[^\\d+]"), "")
            if (digits.length >= 5) {
                callPhone(digits, speakLabel = "Wybieram numer.")
                return
            }
        }

        if ((c.contains("połącz z jarvis") || c.contains("tryb jarvis") || c.contains("rozmawiaj z jarvis") || c.contains("otwórz jarvis")) &&
            !c.contains("zadzwoń") && !c.contains("połączenia")
        ) {
            activateJarvisSession(announce = fromVoice)
            return
        }

        if (c.contains("menu główne") || c.contains("wróć do menu") || c.contains("otwórz menu")) {
            showMenuScreen()
            if (fromVoice) speakPolish("Otwieram menu główne.", "edith")
            return
        }

        if (c.contains("otwórz kamerę") || c.contains("włącz kamerę") || c.contains("uruchom kamerę") || c.contains("zakładka kamera")) {
            showCameraScreen(autoStart = true)
            if (fromVoice) speakPolish("Uruchamiam kamerę.", "edith")
            return
        }

        if (c.contains("wyłącz kamerę") || c.contains("zatrzymaj kamerę") || c.contains("zamknij kamerę")) {
            stopCameraPreview()
            appendHudLog("EDITH: Zatrzymano kamerę.")
            if (fromVoice) speakPolish("Zatrzymuję kamerę.", "edith")
            return
        }

        if (c.contains("otwórz ustawienia") || c.contains("zakładka ustawienia") || c.contains("settings")) {
            showSettingsScreen()
            if (fromVoice) speakPolish("Otwieram ustawienia.", "edith")
            return
        }

        if (c.contains("otwórz połączenia") || c.contains("zakładka połączenia") || c.contains("kontakty") || c.contains("calls")) {
            showCallsScreen()
            if (fromVoice) speakPolish("Otwieram połączenia.", "edith")
            return
        }

        if (c.contains("informacje o systemie") || c.contains("status systemu") || c.contains("otwórz info")) {
            showInfoScreen()
            if (fromVoice) speakPolish("Wyświetlam informacje o systemie.", "edith")
            return
        }

        if (c.contains("wyczyść pamięć") || c.contains("wyczyść rozmowę")) {
            conversationHistory.clear()
            appendHudLog("EDITH: Wyczyszczono historię rozmowy.")
            if (fromVoice) speakPolish("Wyczyszczono pamięć rozmowy.", "edith")
            return
        }

        if (isVisualQuestion(command) && !cameraRunning) {
            showCameraScreen(autoStart = true)
            appendHudLog("TY: $command\nEDITH: uruchamiam kamerę, aby zobaczyć dłonie i obiekty...")
            mainHandler.postDelayed({
                askEdithWithLiveCamera(command)
            }, 1100L)
            return
        }

        askEdithWithLiveCamera(command)
    }

    private fun activateJarvisSession(announce: Boolean) {
        jarvisSessionActive = true
        if (currentScreen != "jarvis") {
            showJarvisScreen()
        }
        appendHudLog("POŁĄCZONO Z JARVIS (${jarvisHost()}:${jarvisPort()}). Zadawaj same pytania bez hasła.")
        if (announce) {
            speakPolish("Połączono z Jarvisem. Możesz zadawać pytania.", "jarvis")
        }
    }

    private fun sendQuestionToJarvis(question: String) {
        appendHudLog("TY -> JARVIS: $question\nŁączę z JARVIS Bridge...")
        uiScope.launch {
            val reply = withContext(Dispatchers.IO) {
                callJarvisBridge(jarvisHost(), jarvisPort(), question)
            }
            appendHudLog("TY: $question\nJARVIS: $reply")
            speakPolish(reply, "jarvis")
        }
    }

    private fun callJarvisBridge(host: String, port: Int, command: String): String {
        val payload = JSONObject().put("source", "EDITH").put("command", command).toString()
        for (path in listOf("/edith", "/command", "/api/command", "/")) {
            try {
                val url = URL("http://$host:$port$path")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 3500
                    readTimeout = 4500
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload) }
                val code = conn.responseCode
                val body = conn.inputStream.bufferedReader().use { it.readText() }.trim()
                conn.disconnect()
                if (code in 200..299) {
                    if (body.isNotEmpty()) {
                        try {
                            val obj = JSONObject(body)
                            return obj.optString("reply").ifBlank {
                                obj.optString("response").ifBlank {
                                    obj.optString("status").ifBlank { body }
                                }
                            }
                        } catch (_: Exception) {
                            return body
                        }
                    }
                    return "JARVIS Bridge [$code]: polecenie przyjęte."
                }
            } catch (_: Exception) {
            }
        }
        return try {
            Socket(host, port).use { sock ->
                sock.soTimeout = 4000
                sock.getOutputStream().write((payload + "\n").toByteArray(Charsets.UTF_8))
                sock.getOutputStream().flush()
                val resp = sock.getInputStream().bufferedReader().readLine()?.trim()
                if (!resp.isNullOrBlank()) resp else "JARVIS Bridge (TCP): wysłano."
            }
        } catch (e: Exception) {
            "Brak połączenia z JARVIS Bridge ($host:$port): ${e.message}"
        }
    }

    private fun captureCurrentFrameBase64(): String? {
        val pv = previewView ?: return null
        val bmp: Bitmap = pv.bitmap ?: return null
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 76, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun askEdithWithLiveCamera(userText: String) {
        val imageB64 = if (cameraRunning) captureCurrentFrameBase64() else null
        appendHudLog("TY${if (imageB64 != null) " [+ KAMERA]" else ""}: $userText\nEDITH: analizuję...")

        uiScope.launch {
            val result = withContext(Dispatchers.IO) {
                queryDualApi(userText, imageB64)
            }
            conversationHistory.add(userText to result)
            if (conversationHistory.size > 20) {
                conversationHistory.removeAt(0)
            }
            appendHudLog("TY: $userText\nEDITH: $result")
            speakPolish(result, "edith")
        }
    }

    private fun queryDualApi(userText: String, imageBase64: String?): String {
        val systemPrompt =
            "Jesteś E.D.I.T.H. (Even Dead I'm The Hero), asystentem taktycznym i wizyjnym Stark Industries. " +
            "Odpowiadaj zawsze po polsku, zwięźle i konkretnie. Gdy dołączony jest obraz z kamery: " +
            "1) obserwuj dłonie, palce i czynności pod/przed kamerą (np. na pytanie 'co robię rękami?'), " +
            "2) na pytanie 'co to jest?' opisz przedmiot, na który wskazuje dłoń/palec, lub zapytaj o wskazanie, jeśli jest ich kilka bez jednoznacznego gestu, " +
            "3) rozmiary podawaj wyłącznie jako przybliżony szacunek wizualny."

        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            for ((u, a) in conversationHistory.takeLast(8)) {
                put(JSONObject().put("role", "user").put("content", u))
                put(JSONObject().put("role", "assistant").put("content", a))
            }
            if (imageBase64 != null) {
                val contentArr = JSONArray().apply {
                    put(JSONObject().put("type", "text").put("text", "[OBRAZ Z KAMERY NA ŻYWO] $userText"))
                    put(
                        JSONObject().put("type", "image_url").put(
                            "image_url",
                            JSONObject().put("url", "data:image/jpeg;base64,$imageBase64")
                        )
                    )
                }
                put(JSONObject().put("role", "user").put("content", contentArr))
            } else {
                put(JSONObject().put("role", "user").put("content", userText))
            }
        }

        val slots = listOf(
            Triple(primaryUrl(), primaryKey(), primaryModel()),
            Triple(backupUrl(), backupKey(), backupModel())
        )
        val errors = mutableListOf<String>()

        for ((idx, slot) in slots.withIndex()) {
            val (baseUrl, key, model) = slot
            if (baseUrl.isBlank() || key.isBlank() || model.isBlank()) continue
            try {
                val endpoint = if (baseUrl.endsWith("/chat/completions")) baseUrl else "${baseUrl.trimEnd('/')}/chat/completions"
                val body = JSONObject().put("model", model).put("messages", messages).put("temperature", 0.25).toString()
                val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 4500
                    readTimeout = 9000
                    doOutput = true
                    setRequestProperty("Authorization", "Bearer $key")
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("HTTP-Referer", "https://localhost/edith-hud")
                    setRequestProperty("X-Title", "EDITH Android")
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
                val code = conn.responseCode
                val raw = if (code in 200..299) {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } else {
                    conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP $code"
                }
                conn.disconnect()
                if (code !in 200..299) {
                    errors.add("API ${idx + 1} HTTP $code: ${raw.take(140)}")
                    continue
                }
                val json = JSONObject(raw)
                val choices = json.optJSONArray("choices")
                val msgObj = choices?.optJSONObject(0)?.optJSONObject("message")
                val content = msgObj?.optString("content", "")?.trim().orEmpty()
                if (content.isNotEmpty()) return content
                errors.add("API ${idx + 1}: pusta odpowiedź")
            } catch (e: Exception) {
                errors.add("API ${idx + 1}: ${e.message}")
            }
        }

        return if (errors.isEmpty()) {
            "Brak skonfigurowanego klucza API. Wejdź w SETTINGS i wpisz klucz OpenRouter."
        } else {
            "Błąd połączenia z AI: ${errors.joinToString(" | ")}"
        }
    }

    private fun callPhone(phone: String, speakLabel: String) {
        val cleaned = phone.filter { it.isDigit() || it == '+' }
        if (cleaned.isEmpty()) {
            appendHudLog("CALL ERROR: brak numeru telefonu.")
            return
        }
        try {
            val hasCall = ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
            val action = if (hasCall) Intent.ACTION_CALL else Intent.ACTION_DIAL
            startActivity(Intent(action, Uri.parse("tel:$cleaned")))
            appendHudLog("TELEFON: wybieranie numeru $cleaned...")
            speakPolish(speakLabel, "edith")
        } catch (e: Exception) {
            appendHudLog("CALL ERROR: ${e.message}")
        }
    }

    // -------------------------------------------------------------------------
    // CAMERA LIFECYCLE (CAMERAX)
    // -------------------------------------------------------------------------

    private fun startCameraPreview(pv: PreviewView) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ensureRuntimePermissions()
            appendHudLog("CAMERA: przyznaj uprawnienie kamery i spróbuj ponownie.")
            return
        }
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                provider.unbindAll()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(pv.surfaceProvider)
                }
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview)
                cameraProvider = provider
                cameraRunning = true
                appendHudLog("CAMERA ONLINE: podgląd aktywny. Pokaż dłonie lub obiekt i zapytaj 'Edith, co to jest?'.")
            } catch (e: Exception) {
                cameraRunning = false
                appendHudLog("CAMERA ERROR: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCameraPreview() {
        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }
        cameraRunning = false
    }

    // -------------------------------------------------------------------------
    // HUD SCREENS
    // -------------------------------------------------------------------------

    private fun makeHudButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            setTextColor(cyanColor)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            background = GradientDrawable().apply {
                setColor(panelColor)
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), blueAccent)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeHudInput(hint: String, password: Boolean = false): EditText {
        return EditText(this).apply {
            this.hint = hint
            setHintTextColor(mutedColor)
            setTextColor(textColor)
            textSize = 13f
            setSingleLine(true)
            if (password) inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#061322"))
                cornerRadius = dp(6).toFloat()
                setStroke(dp(1), Color.parseColor("#1D6288"))
            }
            val pad = dp(10)
            setPadding(pad, pad, pad, pad)
        }
    }

    private fun refreshMicBanner() {
        val mode = if (jarvisSessionActive) "SESJA JARVIS (BEZ HASŁA)" else "MIC ALWAYS-ON ('EDITH, ...')"
        micBannerView?.text = "$mode  |  $lastHeardStatus"
    }

    private fun appendHudLog(text: String) {
        refreshMicBanner()
        logView?.text = text
    }

    private fun addTopBar(title: String, showBack: Boolean) {
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(this).apply {
            text = title
            setTextColor(cyanColor)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        top.addView(titleTv)

        val clockTv = TextView(this).apply {
            id = 9901
            text = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
            setTextColor(textColor)
            textSize = 12f
        }
        top.addView(clockTv)

        if (showBack) {
            val backBtn = makeHudButton("← MENU") { showMenuScreen() }.apply {
                layoutParams = LinearLayout.LayoutParams(dp(92), dp(38)).apply {
                    leftMargin = dp(10)
                }
            }
            top.addView(backBtn)
        }
        mainLayout.addView(top)

        val banner = TextView(this).apply {
            setTextColor(blueAccent)
            textSize = 11f
            setPadding(0, dp(4), 0, dp(8))
        }
        micBannerView = banner
        refreshMicBanner()
        mainLayout.addView(banner)
    }

    private fun showMenuScreen() {
        currentScreen = "menu"
        mainLayout.removeAllViews()
        addTopBar("E.D.I.T.H. // ANDROID NATIVE", showBack = false)

        val grid = GridLayout(this).apply {
            columnCount = 2
            rowCount = 3
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val items = listOf(
            "◎ CAMERA\nDłonie i obiekty" to { showCameraScreen(autoStart = true) },
            "◈ J.A.R.V.I.S.\nSesja i Bridge" to { showJarvisScreen() },
            "⌁ CALLS\nTelefon i Jarvis" to { showCallsScreen() },
            "⚙ SETTINGS\nAPI i ustawienia" to { showSettingsScreen() },
            "▣ INFO\nStatus systemu" to { showInfoScreen() },
            "🎤 TRYB\n${if (jarvisSessionActive) "Wróć do Edith" else "Połącz Jarvis"}" to {
                if (jarvisSessionActive) {
                    jarvisSessionActive = false
                    refreshMicBanner()
                    speakPolish("Wrócono do trybu Edith.", "edith")
                } else {
                    activateJarvisSession(announce = true)
                }
            }
        )

        for ((label, action) in items) {
            val btn = makeHudButton(label, action)
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                rowSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(dp(6), dp(6), dp(6), dp(6))
            }
            grid.addView(btn, lp)
        }
        mainLayout.addView(grid)
    }

    private fun showCameraScreen(autoStart: Boolean) {
        currentScreen = "camera"
        mainLayout.removeAllViews()
        addTopBar("CAMERA // DŁONIE I OBIEKTY", showBack = true)

        val pv = PreviewView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(250))
        }
        previewView = pv
        mainLayout.addView(pv)

        val ctrlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val bStart = makeHudButton("START CAM") { startCameraPreview(pv) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(4) }
        }
        val bStop = makeHudButton("STOP") { stopCameraPreview() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { leftMargin = dp(4); rightMargin = dp(4) }
        }
        val bScan = makeHudButton("CO WIDZISZ?") { askEdithWithLiveCamera("Co widzisz na kamerze, w tym dłonie i obiekty?") }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { leftMargin = dp(4) }
        }
        ctrlRow.addView(bStart)
        ctrlRow.addView(bStop)
        ctrlRow.addView(bScan)
        mainLayout.addView(ctrlRow)

        val outTv = TextView(this).apply {
            text = "Wskaż przedmiot ręką pod kamerą i powiedz: 'Edith, co to jest?' albo 'Edith, co robię rękami?'."
            setTextColor(textColor)
            textSize = 13f
        }
        logView = outTv
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        scroll.addView(outTv)
        mainLayout.addView(scroll)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val et = makeHudInput("Wpisz pytanie (np. 'Edith, co to jest?')...").apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(6) }
        }
        val sendBtn = makeHudButton("SEND") {
            val txt = et.text.toString().trim()
            if (txt.isNotEmpty()) {
                et.text.clear()
                executeEdithCommand(extractEdithCommand(txt) ?: txt, fromVoice = false)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(78), dp(44))
        }
        inputRow.addView(et)
        inputRow.addView(sendBtn)
        mainLayout.addView(inputRow)

        if (autoStart) {
            startCameraPreview(pv)
        }
    }

    private fun showJarvisScreen() {
        if (currentScreen == "camera") stopCameraPreview()
        currentScreen = "jarvis"
        mainLayout.removeAllViews()
        addTopBar("J.A.R.V.I.S. // SESJA BEZ HASŁA", showBack = true)

        val info = TextView(this).apply {
            text = "Po komendzie 'Edith, połącz z Jarvisem' zadawaj same pytania bez 'Edith' i 'Jarvis'. Powiedz 'Koniec Jarvis', aby wrócić."
            setTextColor(textColor)
            textSize = 12f
            setPadding(0, 0, 0, dp(8))
        }
        mainLayout.addView(info)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        val bConnect = makeHudButton("POŁĄCZ JARVIS") { activateJarvisSession(announce = true) }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(4) }
        }
        val bExit = makeHudButton("KONIEC JARVIS") {
            jarvisSessionActive = false
            appendHudLog("Rozłączono z JARVIS.")
            speakPolish("Rozłączono z Jarvisem.", "edith")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { leftMargin = dp(4) }
        }
        btnRow.addView(bConnect)
        btnRow.addView(bExit)
        mainLayout.addView(btnRow)

        val outTv = TextView(this).apply {
            text = "Target: ${jarvisHost()}:${jarvisPort()}"
            setTextColor(textColor)
            textSize = 13f
        }
        logView = outTv
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        scroll.addView(outTv)
        mainLayout.addView(scroll)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val et = makeHudInput("Pytanie do J.A.R.V.I.S...").apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(6) }
        }
        val sendBtn = makeHudButton("SEND") {
            val txt = et.text.toString().trim()
            if (txt.isNotEmpty()) {
                et.text.clear()
                if (jarvisSessionActive) sendQuestionToJarvis(txt) else executeEdithCommand(extractEdithCommand(txt) ?: txt, fromVoice = false)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(78), dp(44))
        }
        inputRow.addView(et)
        inputRow.addView(sendBtn)
        mainLayout.addView(inputRow)
    }

    private fun showCallsScreen() {
        if (currentScreen == "camera") stopCameraPreview()
        currentScreen = "calls"
        mainLayout.removeAllViews()
        addTopBar("CALLS // POŁĄCZENIA", showBack = true)

        val callJarvisBtn = makeHudButton("ZADZWOŃ DO J.A.R.V.I.S. (${jarvisPhone()})") {
            callPhone(jarvisPhone(), speakLabel = "Dzwonię do Jarvisa.")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply {
                bottomMargin = dp(8)
            }
        }
        mainLayout.addView(callJarvisBtn)

        val dialRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        val phoneEt = makeHudInput("Numer telefonu, np. +48500100200").apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(6) }
        }
        val callBtn = makeHudButton("CALL") {
            callPhone(phoneEt.text.toString(), speakLabel = "Wybieram numer.")
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(80), dp(44))
        }
        dialRow.addView(phoneEt)
        dialRow.addView(callBtn)
        mainLayout.addView(dialRow)

        val addRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8))
        }
        val nameEt = makeHudInput("Nazwa kontaktu").apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(6) }
        }
        val saveBtn = makeHudButton("+ ZAPISZ") {
            val ph = phoneEt.text.toString().trim()
            val nm = nameEt.text.toString().trim().ifEmpty { "Kontakt" }
            if (ph.isNotEmpty()) {
                contacts.add(nm to ph)
                saveContactsToPrefs()
                nameEt.text.clear()
                showCallsScreen()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(90), dp(40))
        }
        addRow.addView(nameEt)
        addRow.addView(saveBtn)
        mainLayout.addView(addRow)

        val logTv = TextView(this).apply {
            text = "Wybierz kontakt poniżej lub powiedz: 'Edith, zadzwoń do Jarvisa'."
            setTextColor(cyanColor)
            textSize = 12f
            setPadding(0, 0, 0, dp(6))
        }
        logView = logTv
        mainLayout.addView(logTv)

        val listLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for ((name, phone) in contacts) {
            val rowBtn = makeHudButton("$name  //  $phone") {
                callPhone(phone, speakLabel = "Dzwonię do $name.")
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply {
                    bottomMargin = dp(6)
                }
            }
            listLayout.addView(rowBtn)
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        scroll.addView(listLayout)
        mainLayout.addView(scroll)
    }

    private fun showSettingsScreen() {
        if (currentScreen == "camera") stopCameraPreview()
        currentScreen = "settings"
        mainLayout.removeAllViews()
        addTopBar("SETTINGS // DUAL API & JARVIS", showBack = true)

        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun addField(label: String, initial: String, password: Boolean = false): EditText {
            container.addView(TextView(this).apply {
                text = label
                setTextColor(cyanColor)
                textSize = 12f
                setPadding(0, dp(6), 0, dp(2))
            })
            return makeHudInput(label, password).apply {
                setText(initial)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42))
                container.addView(this)
            }
        }

        val pUrl = addField("API 1 URL", primaryUrl())
        val pKey = addField("API 1 KLUCZ (OpenRouter)", primaryKey(), password = true)
        val pModel = addField("API 1 MODEL", primaryModel())
        val bUrl = addField("API 2 BACKUP URL", backupUrl())
        val bKey = addField("API 2 BACKUP KLUCZ", backupKey(), password = true)
        val bModel = addField("API 2 BACKUP MODEL", backupModel())
        val jHost = addField("JARVIS BRIDGE IP", jarvisHost())
        val jPort = addField("JARVIS BRIDGE PORT", jarvisPort().toString())
        val jPhone = addField("NUMER TELEFONU JARVIS", jarvisPhone())

        val saveBtn = makeHudButton("SAVE CONFIG") {
            val portInt = jPort.text.toString().trim().toIntOrNull() ?: DEFAULT_JARVIS_PORT
            prefs().edit()
                .putString("primary_url", pUrl.text.toString().trim())
                .putString("primary_key", pKey.text.toString().trim())
                .putString("primary_model", pModel.text.toString().trim())
                .putString("backup_url", bUrl.text.toString().trim())
                .putString("backup_key", bKey.text.toString().trim())
                .putString("backup_model", bModel.text.toString().trim())
                .putString("jarvis_host", jHost.text.toString().trim())
                .putInt("jarvis_port", portInt)
                .putString("jarvis_phone", jPhone.text.toString().trim())
                .apply()
            showMenuScreen()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply {
                topMargin = dp(12)
            }
        }
        container.addView(saveBtn)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        scroll.addView(container)
        mainLayout.addView(scroll)
    }

    private fun showInfoScreen() {
        if (currentScreen == "camera") stopCameraPreview()
        currentScreen = "info"
        mainLayout.removeAllViews()
        addTopBar("SYSTEM INFO // EDITH NATIVE", showBack = true)

        val tv = TextView(this).apply {
            text = """
                E.D.I.T.H. Native Android (Kotlin + Gradle)
                Model AI: ${primaryModel()}
                JARVIS Bridge: ${jarvisHost()}:${jarvisPort()}
                Telefon JARVIS: ${jarvisPhone()}
                Mikrofon stale nasłuchujący: ${if (alwaysOnActive) "TAK" else "NIE"}
                Sesja JARVIS aktywna: ${if (jarvisSessionActive) "TAK" else "NIE"}
            """.trimIndent()
            setTextColor(textColor)
            textSize = 13f
        }
        mainLayout.addView(tv)
    }
}
