package com.mando.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.ConsumerIrManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Mando: interfaz HTML (assets/index.html) + emisor infrarrojo del móvil
 * + ratón Bluetooth (el móvil se anuncia como ratón HID ante la caja).
 */
@SuppressLint("MissingPermission")
class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private val prefs by lazy { getSharedPreferences("mando", Context.MODE_PRIVATE) }

    // ---- Bluetooth HID ----
    private val btExec = Executors.newSingleThreadExecutor()
    private var hid: BluetoothHidDevice? = null
    @Volatile private var hidRegistered = false
    @Volatile private var host: BluetoothDevice? = null
    @Volatile private var hostName = ""
    @Volatile private var btWanted = false
    private var lastReg = 0L

    // Envío de informes a ritmo fijo desde un hilo propio: el WebView solo encola y no se bloquea.
    private val btLock = Any()
    private var pdx = 0
    private var pdy = 0
    private var pw = 0
    private var pbtn = 0
    private var sentBtn = 0
    private var btRateMs = 8L
    private val btSched = Executors.newSingleThreadScheduledExecutor()
    private var btTimer: ScheduledFuture<*>? = null

    // Diagnóstico: cuánto tarda sendReport y qué huecos hay entre informes durante un movimiento continuo
    @Volatile private var stN = 0
    @Volatile private var stMaxSend = 0L
    @Volatile private var stMaxGap = 0L
    private var stLastMove = 0L

    private fun startSender() {
        btTimer?.cancel(false)
        btTimer = btSched.scheduleAtFixedRate({
            try { pump() } catch (_: Exception) {}
        }, 0L, btRateMs, TimeUnit.MILLISECONDS)
    }

    /** Siempre se ejecuta en el hilo de btSched. */
    private fun pump() {
        val h = hid
        val d = host
        var x = 0
        var y = 0
        var w = 0
        var b = 0
        synchronized(btLock) { x = pdx; y = pdy; w = pw; b = pbtn; pdx = 0; pdy = 0; pw = 0 }
        if (h == null || d == null) return
        if (x == 0 && y == 0 && w == 0 && b == sentBtn) return
        val moving = x != 0 || y != 0 || w != 0
        var n = 0
        do {
            val sx = x.coerceIn(-127, 127)
            val sy = y.coerceIn(-127, 127)
            val sw = w.coerceIn(-127, 127)
            val t0 = System.nanoTime()
            h.sendReport(d, 0, byteArrayOf(b.toByte(), sx.toByte(), sy.toByte(), sw.toByte()))
            val ms = (System.nanoTime() - t0) / 1_000_000
            if (ms > stMaxSend) stMaxSend = ms
            stN++
            x -= sx; y -= sy; w -= sw
            n++
        } while ((x != 0 || y != 0 || w != 0) && n < 8)
        sentBtn = b
        if (moving) {
            val now = System.currentTimeMillis()
            if (stLastMove != 0L && now - stLastMove < 400) {
                val gap = now - stLastMove
                if (gap > stMaxGap) stMaxGap = gap
            }
            stLastMove = now
        }
    }

    /** Descriptor de ratón estándar: 3 botones, X, Y, rueda (informe de 4 bytes, sin Report ID). */
    private val mouseDescriptor = byteArrayOf(
        0x05, 0x01, 0x09, 0x02, 0xA1.toByte(), 0x01, 0x09, 0x01, 0xA1.toByte(), 0x00,
        0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01, 0x95.toByte(), 0x03, 0x75, 0x01, 0x81.toByte(), 0x02,
        0x95.toByte(), 0x01, 0x75, 0x05, 0x81.toByte(), 0x03,
        0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38, 0x15, 0x81.toByte(), 0x25, 0x7F, 0x75, 0x08, 0x95.toByte(), 0x03, 0x81.toByte(), 0x06,
        0xC0.toByte(), 0xC0.toByte()
    )

    private val hidCallback by lazy { object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            hidRegistered = registered
            if (registered) autoConnect()
            pushBt()
        }

        override fun onConnectionStateChanged(device: BluetoothDevice?, state: Int) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    host = device
                    hostName = try { device?.name ?: device?.address ?: "" } catch (_: Exception) { "" }
                    device?.address?.let { prefs.edit().putString("lasthost", it).apply() }
                }
                BluetoothProfile.STATE_DISCONNECTED -> if (device == host) { host = null; hostName = "" }
            }
            pushBt()
        }
    } }

    private val proxyListener by lazy { object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile == BluetoothProfile.HID_DEVICE) {
                hid = proxy as BluetoothHidDevice
                registerHid()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HID_DEVICE) {
                hid = null; hidRegistered = false; host = null; pushBt()
            }
        }
    } }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "Rumbo")
        web.loadUrl("file:///android_asset/index.html")
    }

    override fun onResume() {
        super.onResume()
        if (btWanted) { startHid(); pushBt() }
    }

    override fun onDestroy() {
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                hid?.unregisterApp()
                btAdapter()?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid)
            }
        } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 77) { if (hasBtPerm()) startHid(); pushBt() }
    }

    private fun ir(): ConsumerIrManager? =
        getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager

    // ---------- Bluetooth ----------
    private fun btAdapter(): BluetoothAdapter? =
        (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    private fun hasBtPerm(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun pushBt() {
        runOnUiThread { web.evaluateJavascript("window.btEvt&&window.btEvt()", null) }
    }

    private fun startHid() {
        if (Build.VERSION.SDK_INT < 28) return
        val ad = btAdapter() ?: return
        if (!ad.isEnabled || !hasBtPerm()) return
        if (hid != null) { if (!hidRegistered) registerHid(); return }
        ad.getProfileProxy(this, proxyListener, BluetoothProfile.HID_DEVICE)
    }

    private fun registerHid() {
        if (Build.VERSION.SDK_INT < 28) return
        val now = System.currentTimeMillis()
        if (now - lastReg < 1500) return          // evita registros en ráfaga
        lastReg = now
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "Mando", "Ratón virtual", "Mando",
            BluetoothHidDevice.SUBCLASS1_MOUSE, mouseDescriptor
        )
        val ok = try { hid?.registerApp(sdp, null, null, btExec, hidCallback) } catch (_: Exception) { false }
        if (ok == false) {
            // El proxy puede haber quedado obsoleto: se pide uno nuevo en el siguiente intento
            hid = null
            hidRegistered = false
        }
    }

    private fun autoConnect() {
        try {
            val last = prefs.getString("lasthost", null) ?: return
            val d = btAdapter()?.getRemoteDevice(last) ?: return
            if (host == null) hid?.connect(d)
        } catch (_: Exception) {}
    }

    inner class Bridge {

        // ---------- infrarrojos ----------
        @JavascriptInterface
        fun irInfo(): String {
            val o = JSONObject()
            val m = ir()
            val has = m?.hasIrEmitter() == true
            o.put("has", has)
            val arr = JSONArray()
            if (has) {
                val rs = m?.carrierFrequencies
                if (rs != null) for (r in rs) arr.put(JSONArray().put(r.minFrequency).put(r.maxFrequency))
            }
            o.put("ranges", arr)
            return o.toString()
        }

        /** Frecuencia en Hz y duraciones en µs separadas por comas. */
        @JavascriptInterface
        fun irSend(freq: Int, pattern: String): String {
            val m = ir() ?: return "no"
            if (!m.hasIrEmitter()) return "no"
            val rs = m.carrierFrequencies
            if (rs != null && rs.isNotEmpty() && rs.none { freq >= it.minFrequency && freq <= it.maxFrequency }) return "freq"
            val p = pattern.split(",").mapNotNull { it.trim().toIntOrNull() }.toIntArray()
            if (p.isEmpty()) return "bad"
            return try { m.transmit(freq, p); "ok" } catch (e: Exception) { "err" }
        }

        @JavascriptInterface
        fun save(k: String, v: String) { prefs.edit().putString(k, v).apply() }

        @JavascriptInterface
        fun load(k: String): String = prefs.getString(k, "") ?: ""

        // ---------- ratón Bluetooth ----------
        @JavascriptInterface
        fun btStatus(): String {
            val o = JSONObject()
            val ad = btAdapter()
            o.put("sup", Build.VERSION.SDK_INT >= 28 && ad != null)
            o.put("on", ad?.isEnabled == true)
            o.put("perm", hasBtPerm())
            o.put("reg", hidRegistered)
            val h = host
            o.put("con", h != null)
            o.put("host", hostName)
            return o.toString()
        }

        /** Pide permisos si faltan y registra el ratón HID. */
        @JavascriptInterface
        fun btStart(): String {
            btWanted = true
            runOnUiThread {
                if (!hasBtPerm()) {
                    ActivityCompat.requestPermissions(
                        this@MainActivity,
                        arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE), 77
                    )
                } else startHid()
            }
            return "ok"
        }

        /** Dispositivos ya emparejados con el móvil (la caja debería estar aquí). */
        @JavascriptInterface
        fun btDevices(): String {
            val arr = JSONArray()
            try {
                if (hasBtPerm()) btAdapter()?.bondedDevices?.forEach {
                    arr.put(JSONObject().put("n", it.name ?: it.address).put("a", it.address))
                }
            } catch (e: Exception) {}
            return arr.toString()
        }

        @JavascriptInterface
        fun btConnect(addr: String): String {
            val h = hid ?: return "no"
            return try {
                host?.let { h.disconnect(it) }
                val d = btAdapter()?.getRemoteDevice(addr) ?: return "no"
                if (h.connect(d)) "ok" else "fail"
            } catch (e: Exception) { "err" }
        }

        @JavascriptInterface
        fun btDisconnect(): String {
            val h = hid ?: return "no"
            val d = host ?: return "no"
            return try { if (h.disconnect(d)) "ok" else "fail" } catch (e: Exception) { "err" }
        }

        /** Hace visible el móvil durante 2 minutos para emparejarlo desde la caja. */
        @JavascriptInterface
        fun btDiscoverable(): String {
            runOnUiThread {
                try {
                    startActivity(
                        Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                            .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
                    )
                } catch (e: Exception) {}
            }
            return "ok"
        }

        /** Estadísticas del último periodo (se reinician al leerlas). */
        @JavascriptInterface
        fun btStats(): String {
            val o = JSONObject()
            o.put("n", stN); o.put("maxSend", stMaxSend); o.put("maxGap", stMaxGap)
            stN = 0; stMaxSend = 0; stMaxGap = 0
            return o.toString()
        }

        /** Cadencia de envío en ms (4 a 50). */
        @JavascriptInterface
        fun btRate(ms: Int): String {
            btRateMs = ms.coerceIn(4, 50).toLong()
            startSender()
            return "ok"
        }

        /** Movimiento relativo, rueda y estado de botones (bit0 izq, bit1 der, bit2 medio). Solo encola. */
        @JavascriptInterface
        fun btMove(dx: Int, dy: Int, wheel: Int, buttons: Int): Boolean {
            if (hid == null || host == null) return false
            if (btTimer == null) startSender()
            var changed = false
            synchronized(btLock) {
                pdx += dx; pdy += dy; pw += wheel
                if (buttons != pbtn) { pbtn = buttons; changed = true }
            }
            // Un cambio de botón se envía enseguida para no perder pulsaciones cortas
            if (changed) btSched.execute { try { pump() } catch (_: Exception) {} }
            return true
        }
    }
}
