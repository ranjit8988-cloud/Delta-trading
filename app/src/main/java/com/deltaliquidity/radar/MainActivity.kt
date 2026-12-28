package com.deltaliquidity.radar

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.*
import android.widget.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private const val RISK_USD = 1.0  // loss per trade if stop is hit
private const val TOP = 20        // coins scanned

class C(val t: Long, val o: Double, val h: Double, val l: Double, val c: Double, val v: Double)
class T(val t: Long, val size: Double, val buy: Boolean)

object Store {
    @Volatile var status = "Starting..."
    @Volatile var watch = listOf<String>()
    var signals = ""
    val trades = mutableMapOf<String, LinkedHashMap<String, T>>()
}

private object Api {
    private val client = OkHttpClient()
    private fun get(path: String): JSONObject {
        val req = Request.Builder().url("https://api.india.delta.exchange$path").build()
        client.newCall(req).execute().use {
            if (!it.isSuccessful) error("HTTP ${it.code}")
            return JSONObject(it.body!!.string())
        }
    }
    private fun list(a: JSONArray?) = (0 until (a?.length() ?: 0)).mapNotNull { a?.optJSONObject(it) }
    private fun num(o: JSONObject, k: String) = o.optString(k).toDoubleOrNull() ?: 0.0

    fun coins(): List<String> =
        list(get("/v2/tickers?contract_types=perpetual_futures").optJSONArray("result"))
            .sortedByDescending {
                max(num(it, "turnover_usd"), num(it, "turnover_24h"))
            }.take(TOP).map { it.getString("symbol") }

    fun candles(s: String, res: String, secs: Long, count: Int): List<C> {
        val now = System.currentTimeMillis() / 1000
        val root = get("/v2/history/candles?resolution=$res&symbol=$s&start=${now - secs * count}&end=$now")
        return list(root.optJSONArray("result")).map {
            C(it.getLong("time"), num(it, "open"), num(it, "high"), num(it, "low"),
                num(it, "close"), num(it, "volume"))
        }.filter { it.t + secs <= now }.sortedBy { it.t }
    }

    fun collect(s: String) {
        val root = get("/v2/trades/$s")
        val arr = root.optJSONArray("result")
            ?: root.optJSONObject("result")?.optJSONArray("trades")
            ?: root.optJSONArray("trades")
        synchronized(Store) {
            val map = Store.trades.getOrPut(s) { LinkedHashMap() }
            for (o in list(arr)) {
                var t = o.optString("timestamp").toLongOrNull() ?: continue
                val key = "$t ${o.optString("price")} ${o.optString("size")}"
                while (t > 100_000_000_000L) t /= 1000
                val buy = o.optString("buyer_role") == "taker" || o.optString("side") == "buy"
                map[key] = T(t, num(o, "size"), buy)
            }
            val old = System.currentTimeMillis() / 1000 - 900
            map.values.removeAll { it.t < old }
        }
    }
}

private fun f(v: Double) = String.format(Locale.US, "%.6g", v)
private fun clock() = SimpleDateFormat("dd MMM HH:mm", Locale.US).format(Date())

class ScannerService : Service() {
    @Volatile private var running = false
    private var lock: PowerManager.WakeLock? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channels()
        startForeground(1, note("status", "Delta Radar is scanning", "Starting...").build())
        if (intent?.action == "test") alert(999, "TEST ALERT", "Agar awaaz aayi to alarm sahi hai")
        if (!running) {
            running = true
            Store.signals = getSharedPreferences("s", Context.MODE_PRIVATE).getString("s", "") ?: ""
            lock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "radar:scan").apply { acquire() }
            thread { loop() }
            thread {
                while (running) {
                    val coins = Store.watch.map { it.substringBefore(" ") }
                    for (s in coins) try { Api.collect(s) } catch (_: Exception) {}
                    Thread.sleep(3000)
                }
            }
        }
        return START_STICKY
    }

    private fun loop() {
        var coins = listOf<String>()
        val done = mutableMapOf<String, Long>()
        val rows = mutableMapOf<String, String>()
        while (running) {
            var failed = 0
            try {
                coins = Api.coins()
                for (s in coins) {
                    val slot = (System.currentTimeMillis() / 1000 - 10) / 300
                    if (done[s] == slot) continue
                    try {
                        if (check(s, slot, rows)) done[s] = slot
                    } catch (e: Exception) { failed++ }
                    Store.watch = coins.map { rows[it] ?: "$it  loading" }
                }
                Store.status = "${coins.size} coins • last scan ${clock()} • $failed failed"
            } catch (e: Exception) {
                Store.status = "Network/API error, retrying"
            }
            getSystemService(NotificationManager::class.java)
                .notify(1, note("status", "Delta Radar is scanning", Store.status).build())
            Thread.sleep(15_000)
        }
    }

    private fun check(s: String, slot: Long, rows: MutableMap<String, String>): Boolean {
        val m15 = Api.candles(s, "15m", 900, 90)
        val m5 = Api.candles(s, "5m", 300, 60)
        if (m15.size < 60 || m5.size < 30) { rows[s] = "$s  data kam hai"; return true }
        val c = m5[m5.size - 2]   // rejection candle
        val d = m5.last()         // confirmation candle
        if (d.t < (slot - 1) * 300) return false
        val zone = m15.dropLast(4).takeLast(48)
        val sup = zone.minOf { it.l }
        val res = zone.maxOf { it.h }
        val atr = m5.takeLast(14).map { it.h - it.l }.average()
        val avgVol = m5.dropLast(2).takeLast(20).map { it.v }.average()
        val range = max(c.h - c.l, 1e-12)
        val volX = c.v / max(avgVol, 1e-12)
        rows[s] = "$s  ${f(d.c)}\nSupport ${f(sup)} | Resistance ${f(res)}"

        val long = c.l <= sup + 0.2 * atr && c.c > sup &&
            (min(c.o, c.c) - c.l) / range >= 0.4 && d.c > c.h
        val short = c.h >= res - 0.2 * atr && c.c < res &&
            (c.h - max(c.o, c.c)) / range >= 0.4 && d.c < c.l
        if ((!long && !short) || volX < 1.8) return true

        val stop = if (long) c.l - 0.1 * atr else c.h + 0.1 * atr
        val risk = abs(d.c - stop)
        if (risk <= 0 || risk > 4 * atr) return true
        val inCandle = synchronized(Store) {
            Store.trades[s]?.values?.filter { it.t >= c.t && it.t < c.t + 300 } ?: emptyList()
        }
        val delta = inCandle.sumOf { if (it.buy) it.size else -it.size }
        val avg = if (inCandle.isEmpty()) 0.0 else inCandle.sumOf { it.size } / inCandle.size
        val big = inCandle.count { it.size >= 5 * avg }
        val grade = when {
            inCandle.size < 20 -> "B (order flow data kam)"
            (long && delta < 0) || (short && delta > 0) -> "A (absorption dikha)"
            else -> "B (absorption nahi)"
        }
        val trendUp = m15.last().c >= m15.takeLast(80).map { it.c }.average()
        val dir = if (long) 1 else -1
        val side = if (long) "LONG" else "SHORT"
        val text = "Grade $grade\nEntry ${f(d.c)}  Stop ${f(stop)}\n" +
            "T1 ${f(d.c + dir * 2 * risk)}  T2 ${f(d.c + dir * 3 * risk)}\n" +
            "Volume ${"%.1f".format(volX)}x | Delta ${f(delta)} | Big trades $big\n" +
            "Trend ${if (trendUp == long) "saath" else "khilaaf"} | Size ${f(RISK_USD / risk)} coin"
        alert("$s${d.t}".hashCode(), "$side: $s", text)
        synchronized(Store) {
            Store.signals = ("$side $s  ${clock()}\n$text\n\n" + Store.signals).take(6000)
            getSharedPreferences("s", Context.MODE_PRIVATE).edit().putString("s", Store.signals).apply()
        }
        return true
    }

    private fun channels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("status", "Scanner status", NotificationManager.IMPORTANCE_LOW))
        val loud = NotificationChannel("signals", "Trade signals", NotificationManager.IMPORTANCE_HIGH)
        loud.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
        loud.enableVibration(true)
        loud.vibrationPattern = longArrayOf(0, 800, 300, 800, 300, 800)
        nm.createNotificationChannel(loud)
    }

    private fun note(ch: String, title: String, text: String) = Notification.Builder(this, ch)
        .setSmallIcon(android.R.drawable.ic_dialog_alert)
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(Notification.BigTextStyle().bigText(text))
        .setContentIntent(PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))

    private fun alert(id: Int, title: String, text: String) =
        getSystemService(NotificationManager::class.java)
            .notify(id, note("signals", title, text).build())

    override fun onDestroy() {
        running = false
        lock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var box: LinearLayout
    private var shown = ""
    private val tick: Runnable = object : Runnable {
        override fun run() { draw(); handler.postDelayed(this, 3000) }
    }

    private fun card(text: String, color: Int = Color.WHITE) {
        val v = TextView(this)
        v.text = text
        v.textSize = 14f
        v.setTextColor(color)
        v.setPadding(28, 24, 28, 24)
        v.background = GradientDrawable().apply {
            setColor(Color.rgb(17, 27, 43)); cornerRadius = 28f
        }
        box.addView(v, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 16 })
    }

    private fun draw() {
        val now = Store.status + Store.signals + Store.watch.joinToString()
        if (now == shown) return
        shown = now
        box.removeAllViews()
        card("DELTA ABSORPTION RADAR\n${Store.status}", Color.CYAN)
        val button = Button(this)
        button.text = "TEST ALARM"
        button.setOnClickListener {
            startForegroundService(Intent(this, ScannerService::class.java).setAction("test"))
        }
        box.addView(button)
        card("SIGNALS (naya sabse upar)", Color.YELLOW)
        if (Store.signals.isBlank()) card("Abhi koi signal nahi")
        Store.signals.split("\n\n").filter { it.isNotBlank() }.take(15).forEach {
            card(it, if (it.startsWith("LONG")) Color.GREEN else Color.rgb(255, 100, 124))
        }
        card("WATCHLIST", Color.YELLOW)
        Store.watch.forEach { card(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        }
        startForegroundService(Intent(this, ScannerService::class.java))
        box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.rgb(8, 13, 24))
            fitsSystemWindows = true
            addView(box)
        })
    }

    override fun onResume() { super.onResume(); tick.run() }
    override fun onPause() { super.onPause(); handler.removeCallbacks(tick) }
}

