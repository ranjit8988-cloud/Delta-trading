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
    @Volatile var backtest = ""
    @Volatile var testing = false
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

    fun history(s: String, res: String, secs: Long, days: Int): List<C> {
        val now = System.currentTimeMillis() / 1000
        var start = now - days * 86400L
        val out = mutableListOf<C>()
        while (start < now) {
            val end = min(start + secs * 1000, now)
            val root = get("/v2/history/candles?resolution=$res&symbol=$s&start=$start&end=$end")
            out += list(root.optJSONArray("result")).map {
                C(it.getLong("time"), num(it, "open"), num(it, "high"), num(it, "low"),
                    num(it, "close"), num(it, "volume"))
            }
            start = end
            Thread.sleep(200)
        }
        return out.filter { it.t + secs <= now }.distinctBy { it.t }.sortedBy { it.t }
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

private const val DAYS = 180
private const val FEE = 0.00059  // per side, assumed: 0.05% taker + 18% GST

// entry candles on a small timeframe, support/resistance on a bigger one.
// exits are always checked on 5M candles.
private fun simulate(zones: List<C>, zoneSecs: Long, entries: List<C>, secs: Long,
                     m5: List<C>): String {
    val r2 = mutableListOf<Double>()
    val r3 = mutableListOf<Double>()
    var feeSum = 0.0
    var count = 0
    var b = 0
    for (k in 29 until entries.size) {
        val c = entries[k - 1]
        val d = entries[k]
        val closeTime = d.t + secs
        while (b < zones.size && zones[b].t + zoneSecs <= closeTime) b++
        if (b < 60) continue
        val zone = zones.subList(b - 52, b - 4)
        val sup = zone.minOf { it.l }
        val res = zone.maxOf { it.h }
        val atr = entries.subList(k - 13, k + 1).map { it.h - it.l }.average()
        val avgVol = entries.subList(k - 21, k - 1).map { it.v }.average()
        val range = max(c.h - c.l, 1e-12)
        val long = c.l <= sup + 0.2 * atr && c.c > sup &&
            (min(c.o, c.c) - c.l) / range >= 0.4 && d.c > c.h
        val short = c.h >= res - 0.2 * atr && c.c < res &&
            (c.h - max(c.o, c.c)) / range >= 0.4 && d.c < c.l
        if ((!long && !short) || c.v / max(avgVol, 1e-12) < 1.8) continue
        val stop = if (long) c.l - 0.1 * atr else c.h + 0.1 * atr
        val risk = abs(d.c - stop)
        if (risk <= 0 || risk > 4 * atr) continue
        feeSum += FEE * 2 * d.c / risk
        count++
        var start = m5.binarySearchBy(closeTime) { it.t }
        if (start < 0) start = -start - 1
        for ((rr, results) in listOf(2 to r2, 3 to r3)) {
            val target = if (long) d.c + rr * risk else d.c - rr * risk
            for (j in start until m5.size) {
                val x = m5[j]
                val lost = if (long) x.l <= stop else x.h >= stop  // stop checked first
                val won = if (long) x.h >= target else x.l <= target
                if (lost || won) {
                    val exit = if (lost) stop else target
                    results.add((if (lost) -1.0 else rr.toDouble()) - FEE * (d.c + exit) / risk)
                    break
                }
            }
        }
    }
    fun line(name: String, x: List<Double>): String {
        if (x.isEmpty()) return "$name: koi trade nahi"
        var streak = 0
        var worst = 0
        for (v in x) {
            streak = if (v < 0) streak + 1 else 0
            worst = max(worst, streak)
        }
        val half = x.size / 2
        return "$name: ${x.size} trades, win ${x.count { it > 0 } * 100 / x.size}%\n" +
            "  Total ${"%.1f".format(x.sum())}R (1st ${"%.1f".format(x.take(half).sum())}, " +
            "2nd ${"%.1f".format(x.drop(half).sum())})\n  Lagataar loss: $worst"
    }
    val fee = if (count == 0) "" else "\nFees lagbhag ${"%.2f".format(feeSum / count)}R per trade"
    return "${line("2R", r2)}\n${line("3R", r3)}$fee"
}

private fun backtest(symbol: String): String {
    val h1 = Api.history(symbol, "1h", 3600, DAYS)
    val m15 = Api.history(symbol, "15m", 900, DAYS)
    val m5 = Api.history(symbol, "5m", 300, DAYS)
    return "$symbol, $DAYS din, fees ke baad\n\n" +
        "[A] 5M entry + 15M zone\n${simulate(m15, 900, m5, 300, m5)}\n\n" +
        "[B] 15M entry + 1H zone\n${simulate(h1, 3600, m15, 900, m5)}"
}

private fun runBacktest() {
    if (Store.testing) return
    Store.testing = true
    thread {
        var out = ""
        for (s in listOf("BTCUSD", "ETHUSD")) {
            Store.backtest = out + "$s test ho raha hai..."
            out += try { backtest(s) } catch (e: Exception) { "$s error: ${e.message}" }
            out += "\n\n"
        }
        Store.backtest = out.trim()
        Store.testing = false
    }
}

// 4H breakout: enter on a close beyond 20 candles, first stop 2 ATR,
// then trail at the 10-candle low (long) or high (short).
private const val LONG_DAYS = 730

private class Trade(val entryTime: Long, val exitTime: Long, val r: Double)

private fun breakout(c: List<C>): List<Trade> {
    val out = mutableListOf<Trade>()
    var dir = 0
    var entry = 0.0
    var stop = 0.0
    var risk = 0.0
    var entryTime = 0L
    for (i in 20 until c.size) {
        val x = c[i]
        if (dir != 0) {
            val last = c.subList(i - 10, i)
            stop = if (dir > 0) max(stop, last.minOf { it.l }) else min(stop, last.maxOf { it.h })
            if (if (dir > 0) x.l <= stop else x.h >= stop) {
                val exit = if (dir > 0) min(stop, x.o) else max(stop, x.o)
                out.add(Trade(entryTime, x.t, (dir * (exit - entry) - FEE * (entry + exit)) / risk))
                dir = 0
            }
            continue
        }
        val before = c.subList(i - 20, i)
        val d = when {
            x.c > before.maxOf { it.h } -> 1
            x.c < before.minOf { it.l } -> -1
            else -> 0
        }
        val atr = c.subList(i - 13, i + 1).map { it.h - it.l }.average()
        if (d == 0 || atr <= 0) continue
        dir = d
        entry = x.c
        risk = 2 * atr
        stop = x.c - d * risk
        entryTime = x.t
    }
    return out
}

private fun sum(t: List<Trade>) = "%.1f".format(t.sumOf { it.r })

private fun runBreakout() {
    if (Store.testing) return
    Store.testing = true
    thread {
        val all = mutableListOf<Trade>()
        val lines = StringBuilder()
        var plus = 0
        var tested = 0
        try {
            val coins = Api.coins()
            coins.forEachIndexed { i, s ->
                Store.backtest = "4H test: ${i + 1}/${coins.size} $s ..."
                try {
                    val t = breakout(Api.history(s, "4h", 14400, LONG_DAYS))
                    all += t
                    tested++
                    if (t.sumOf { it.r } > 0) plus++
                    lines.append("$s: ${t.size} trades, ${sum(t)}R\n")
                } catch (e: Exception) {
                    lines.append("$s: error\n")
                }
            }
            val byEntry = all.sortedBy { it.entryTime }
            val half = byEntry.size / 2
            var total = 0.0
            var peak = 0.0
            var drop = 0.0
            for (t in all.sortedBy { it.exitTime }) {
                total += t.r
                peak = max(peak, total)
                drop = max(drop, peak - total)
            }
            val wins = all.filter { it.r > 0 }
            val losses = all.filter { it.r <= 0 }
            val avgWin = if (wins.isEmpty()) 0.0 else wins.sumOf { it.r } / wins.size
            val avgLoss = if (losses.isEmpty()) 0.0 else losses.sumOf { it.r } / losses.size
            Store.backtest = "4H BREAKOUT, 2 saal tak, fees ke baad\n" +
                "Trades ${all.size}, win ${if (all.isEmpty()) 0 else wins.size * 100 / all.size}%\n" +
                "Avg win ${"%.2f".format(avgWin)}R, avg loss ${"%.2f".format(avgLoss)}R\n" +
                "TOTAL ${sum(all)}R\n" +
                "Purana half ${sum(byEntry.take(half))}R, naya half ${sum(byEntry.drop(half))}R\n" +
                "Sabse badi girawat ${"%.1f".format(drop)}R\n" +
                "Plus wale coins $plus/$tested\n\n" + lines.toString().trim()
        } catch (e: Exception) {
            Store.backtest = "4H test error: ${e.message}"
        }
        Store.testing = false
    }
}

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
        val now = Store.status + Store.signals + Store.backtest + Store.watch.joinToString()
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
        val test = Button(this)
        test.text = "BACKTEST (180 din)"
        test.setOnClickListener { runBacktest() }
        box.addView(test)
        val four = Button(this)
        four.text = "BACKTEST 4H (20 coins)"
        four.setOnClickListener { runBreakout() }
        box.addView(four)
        if (Store.backtest.isNotBlank()) card(Store.backtest, Color.CYAN)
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
