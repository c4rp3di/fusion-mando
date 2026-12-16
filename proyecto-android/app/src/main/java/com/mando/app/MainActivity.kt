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
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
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

    companion object {
        const val ACTION_SHORTCUT = "com.mando.app.SHORTCUT"
    }

    /** Acción pedida desde un acceso directo del icono (la lee la página al arrancar). */
    private var pendingShortcut = ""

    private fun readShortcut(i: Intent?): String {
        if (i == null || i.action != ACTION_SHORTCUT) return ""
        val t = i.getStringExtra("t") ?: return ""
        return JSONObject().put("t", t).put("p", i.getStringExtra("p") ?: "").toString()
    }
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
        var n = 0
        do {
            val sx = x.coerceIn(-127, 127)
            val sy = y.coerceIn(-127, 127)
            val sw = w.coerceIn(-127, 127)
            h.sendReport(d, 1, byteArrayOf(b.toByte(), sx.toByte(), sy.toByte(), sw.toByte()))
            x -= sx; y -= sy; w -= sw
            n++
        } while ((x != 0 || y != 0 || w != 0) && n < 8)
        sentBtn = b
    }

    /**
     * Descriptor combinado: ratón (Report ID 1: 3 botones, X, Y, rueda -> 4 bytes)
     * y teclado (Report ID 2: modificadores, reservado, 6 teclas -> 8 bytes).
     */
    private val hidDescriptor: ByteArray by lazy {
        intArrayOf(
            // Ratón
            0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, 0x01, 0x09, 0x01, 0xA1, 0x00,
            0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01, 0x95, 0x03, 0x75, 0x01, 0x81, 0x02,
            0x95, 0x01, 0x75, 0x05, 0x81, 0x03,
            0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x09, 0x38, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x03, 0x81, 0x06,
            0xC0, 0xC0,
            // Teclado
            0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, 0x02, 0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7,
            0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
            0x95, 0x01, 0x75, 0x08, 0x81, 0x03,
            0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00,
            0xC0
        ).map { it.toByte() }.toByteArray()
    }

    // Cola de teclas: se espacian para que la caja no pierda ninguna
    private val keyLock = Any()
    private var keyT = 0L

    private fun sendKeyReport(mod: Int, key: Int) {
        val h = hid ?: return
        val d = host ?: return
        h.sendReport(d, 2, byteArrayOf(mod.toByte(), 0, key.toByte(), 0, 0, 0, 0, 0))
    }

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
        pendingShortcut = readShortcut(intent)
        web.loadUrl("file:///android_asset/index.html")
    }

    /** La app ya estaba abierta y se pulsó un acceso directo. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == ACTION_SHORTCUT) {
            val t = JSONObject.quote(intent.getStringExtra("t") ?: "")
            val p = JSONObject.quote(intent.getStringExtra("p") ?: "")
            web.evaluateJavascript("window.mandoShortcut&&window.mandoShortcut($t,$p)", null)
        }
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
            "Mando", "Ratón y teclado virtuales", "Mando",
            BluetoothHidDevice.SUBCLASS1_COMBO, hidDescriptor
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

        // ---------- accesos directos del icono ----------
        @JavascriptInterface
        fun pending(): String { val j = pendingShortcut; pendingShortcut = ""; return j }

        /** Lista de mandos guardados: [{"id":"p1","name":"Samsung"},...] -> accesos directos dinámicos. */
        @JavascriptInterface
        fun setShortcuts(json: String) {
            try {
                val arr = JSONArray(json)
                val list = ArrayList<ShortcutInfoCompat>()
                for (i in 0 until minOf(arr.length(), 4)) {
                    val o = arr.getJSONObject(i)
                    val id = o.getString("id")
                    val name = o.optString("name", "Mando").ifBlank { "Mando" }
                    val sc = Intent(this@MainActivity, MainActivity::class.java)
                        .setAction(ACTION_SHORTCUT)
                        .putExtra("t", "profile")
                        .putExtra("p", id)
                    list.add(
                        ShortcutInfoCompat.Builder(this@MainActivity, "prof_$id")
                            .setShortLabel(name)
                            .setLongLabel(name)
                            .setIcon(IconCompat.createWithResource(this@MainActivity, R.drawable.ic_sc_remote))
                            .setIntent(sc)
                            .setRank(i)
                            .build()
                    )
                }
                ShortcutManagerCompat.setDynamicShortcuts(this@MainActivity, list)
            } catch (_: Exception) {}
        }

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

        /** Teclas: "mod,tecla,mod,tecla,..." (códigos HID de uso). Cada pareja = pulsar y soltar. */
        @JavascriptInterface
        fun btKeys(seq: String): Boolean {
            if (hid == null || host == null) return false
            val v = seq.split(",").mapNotNull { it.trim().toIntOrNull() }
            synchronized(keyLock) {
                var i = 0
                while (i + 1 < v.size) {
                    val mod = v[i]; val key = v[i + 1]; i += 2
                    val now = System.currentTimeMillis()
                    val start = maxOf(now, keyT)
                    keyT = start + 26
                    btSched.schedule(Runnable { try { sendKeyReport(mod, key) } catch (_: Exception) {} }, start - now, TimeUnit.MILLISECONDS)
                    btSched.schedule(Runnable { try { sendKeyReport(0, 0) } catch (_: Exception) {} }, start - now + 12, TimeUnit.MILLISECONDS)
                }
            }
            return true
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
