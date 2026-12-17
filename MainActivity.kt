package com.pratik.homeautomation

import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.switchmaterial.SwitchMaterial
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    // ---------- ESP32 settings (firmware se match hone chahiye) ----------
    private val ssid = "HomeAuto-ESP32"
    private val password = "12345678"
    private val baseUrl = "http://192.168.4.1"

    // ---------- Devices: naam + bolne ke shabd (aliases) ----------
    // Yahan apne ghar ke hisaab se badal sakte hain.
    // Aliases hamesha chhote akshar (lowercase) mein, ek-ek shabd.
    data class Device(val name: String, val aliases: Set<String>)

    private val devices = listOf(
        Device("Lamp", setOf("lamp", "lamb", "lamps", "1", "one", "ek", "लैंप", "एक")),
        Device("Fan", setOf("fan", "pankha", "2", "two", "do", "पंखा", "पंखे", "दो")),
        Device("Light", setOf("light", "lights", "batti", "bulb", "3", "three", "teen", "बत्ती", "लाइट", "तीन")),
        Device("Plug", setOf("plug", "socket", "4", "four", "char", "प्लग", "सॉकेट", "चार"))
    )

    // ON / OFF / ALL shabd (English + Hindi + Hinglish)
    private val onWords = setOf(
        "on", "chalu", "chalao", "chala", "jalao", "jala", "start", "open",
        "चालू", "चलाओ", "चला", "जलाओ", "जला", "ऑन", "ओन", "खोलो"
    )
    private val offWords = setOf(
        "off", "of", "band", "bandh", "bund", "stop", "close",
        "बंद", "बन्द", "बुझाओ", "बुझा", "ऑफ", "ऑफ़"
    )
    private val allWords = setOf(
        "all", "everything", "sab", "saare", "sabhi", "सब", "सारी", "सारे", "सभी"
    )

    private lateinit var cm: ConnectivityManager
    private lateinit var switches: List<SwitchMaterial>
    private lateinit var tvStatus: TextView
    private lateinit var tvHeard: TextView

    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private var updatingUi = false
    private var callback: ConnectivityManager.NetworkCallback? = null

    private val poller = object : Runnable {
        override fun run() {
            fetchStatus()
            ui.postDelayed(this, 2000)
        }
    }

    // Google ka voice dialog result
    private val voiceLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val list = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            if (list.isNullOrEmpty()) {
                tvHeard.text = "Kuch sunai nahi diya, dobara try karein"
                return@registerForActivityResult
            }
            tvHeard.text = "Suna: \"${list[0]}\""
            // Sabhi possible results try karo jab tak command samajh na aaye
            val understood = list.any { handleCommand(it) }
            if (!understood) {
                Toast.makeText(this, "Command samajh nahi aaya", Toast.LENGTH_SHORT).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        tvStatus = findViewById(R.id.tvStatus)
        tvHeard = findViewById(R.id.tvHeard)
        switches = listOf(
            findViewById(R.id.sw1), findViewById(R.id.sw2),
            findViewById(R.id.sw3), findViewById(R.id.sw4)
        )

        switches.forEachIndexed { index, sw ->
            sw.text = devices[index].name
            sw.setOnCheckedChangeListener { _, checked ->
                if (!updatingUi) send("/set?ch=${index + 1}&state=${if (checked) 1 else 0}")
            }
        }

        findViewById<Button>(R.id.btnConnect).setOnClickListener { connectToEsp() }
        findViewById<Button>(R.id.btnAllOn).setOnClickListener { send("/all?state=1") }
        findViewById<Button>(R.id.btnAllOff).setOnClickListener { send("/all?state=0") }
        findViewById<Button>(R.id.btnMicEn).setOnClickListener { startVoice("en-IN") }
        findViewById<Button>(R.id.btnMicHi).setOnClickListener { startVoice("hi-IN") }

        bindToWifi(null)
    }

    override fun onResume() {
        super.onResume()
        ui.post(poller)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(poller)
    }

    override fun onDestroy() {
        super.onDestroy()
        callback?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        cm.bindProcessToNetwork(null)
    }

    // ---------- Voice ----------
    private fun startVoice(lang: String) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Bolein: e.g. switch on the lamp")
        }
        try {
            voiceLauncher.launch(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Is phone mein voice recognition available nahi hai", Toast.LENGTH_LONG).show()
        }
    }

    /** Bole hue text se device aur ON/OFF nikalkar ESP32 ko command bhejta hai. */
    private fun handleCommand(spoken: String): Boolean {
        val tokens = spoken.lowercase()
            .split(Regex("[^\\p{L}\\p{M}\\p{N}]+"))
            .filter { it.isNotEmpty() }
            .toSet()

        val wantsOff = tokens.any { it in offWords }
        val wantsOn = tokens.any { it in onWords }
        if (!wantsOn && !wantsOff) return false
        val state = if (wantsOff) 0 else 1          // dono mile to OFF ko priority

        if (tokens.any { it in allWords }) {
            send("/all?state=$state")
            return true
        }

        val targets = devices.indices.filter { i -> devices[i].aliases.any { it in tokens } }
        if (targets.isEmpty()) return false

        sendMany(targets.map { "/set?ch=${it + 1}&state=$state" })
        return true
    }

    // ---------- WiFi connect ----------
    private fun connectToEsp() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val specifier = WifiNetworkSpecifier.Builder()
                .setSsid(ssid)
                .setWpa2Passphrase(password)
                .build()
            bindToWifi(specifier)
            Toast.makeText(this, "ESP32 se connect ho raha hai...", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(
                this, "Phone ki WiFi settings se \"$ssid\" se connect karein", Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun bindToWifi(specifier: WifiNetworkSpecifier?) {
        callback?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }

        val builder = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        if (specifier != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setNetworkSpecifier(specifier)
            builder.removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }

        callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                cm.bindProcessToNetwork(network)
                ui.post { fetchStatus() }
            }

            override fun onUnavailable() {
                ui.post { setStatus(false) }
            }
        }
        try {
            cm.requestNetwork(builder.build(), callback!!)
        } catch (e: Exception) {
            setStatus(false)
        }
    }

    // ---------- HTTP ----------
    private fun http(path: String): String? {
        return try {
            val conn = URL(baseUrl + path).openConnection() as HttpURLConnection
            conn.connectTimeout = 1500
            conn.readTimeout = 1500
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            body
        } catch (e: Exception) {
            null
        }
    }

    private fun send(path: String) = sendMany(listOf(path))

    private fun sendMany(paths: List<String>) {
        io.execute {
            var last: String? = null
            for (p in paths) last = http(p) ?: last
            ui.post { if (last != null) applyStatus(last!!) else setStatus(false) }
        }
    }

    private fun fetchStatus() {
        io.execute {
            val res = http("/status")
            ui.post { if (res != null) applyStatus(res) else setStatus(false) }
        }
    }

    private fun applyStatus(json: String) {
        try {
            val arr = JSONObject(json).getJSONArray("relays")
            updatingUi = true
            for (i in 0 until 4) switches[i].isChecked = arr.getInt(i) == 1
            updatingUi = false
            setStatus(true)
        } catch (e: Exception) {
            updatingUi = false
            setStatus(false)
        }
    }

    private fun setStatus(connected: Boolean) {
        tvStatus.text = if (connected) "Connected to ESP32" else "Not connected"
        tvStatus.setTextColor(if (connected) 0xFF2E9E4F.toInt() else 0xFFD32F2F.toInt())
    }
}
