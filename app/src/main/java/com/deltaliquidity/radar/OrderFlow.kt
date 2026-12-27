package com.deltaliquidity.radar

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale
import kotlin.math.floor

private const val WINDOW = 900L // last 15 minutes

object OrderFlow {
    private class Trade(val t: Long, val price: Double, val size: Double, val buy: Boolean)
    private class Book(val t: Long, val levels: List<Pair<Double, Double>>)
    private val trades = mutableMapOf<String, LinkedHashMap<String, Trade>>()
    private val books = mutableMapOf<String, MutableList<Book>>()
    @Volatile var symbols = listOf<String>()

    fun collect(api: DeltaApi, symbol: String) {
        val arr = api.trades(symbol)
        val ob = api.orderbook(symbol).optJSONObject("result")
        val now = System.currentTimeMillis() / 1000
        synchronized(this) {
            val map = trades.getOrPut(symbol) { LinkedHashMap() }
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                var t = o.optString("timestamp").toLongOrNull() ?: continue
                val key = "$t ${o.optString("price")} ${o.optString("size")} ${o.optString("buyer_role")}"
                while (t > 100_000_000_000L) t /= 1000
                val price = o.optString("price").toDoubleOrNull() ?: continue
                val size = o.optString("size").toDoubleOrNull() ?: continue
                val buy = when {
                    o.optString("buyer_role") == "taker" -> true
                    o.optString("seller_role") == "taker" -> false
                    else -> o.optString("side") == "buy"
                }
                map[key] = Trade(t, price, size, buy)
            }
            map.values.removeAll { it.t < now - WINDOW }
            val levels = mutableListOf<Pair<Double, Double>>()
            for (side in listOf("buy", "sell")) {
                val a = ob?.optJSONArray(side) ?: continue
                for (i in 0 until a.length()) {
                    val o = a.optJSONObject(i) ?: continue
                    val p = o.optString("price").toDoubleOrNull() ?: continue
                    val s = o.optString("size").toDoubleOrNull() ?: continue
                    levels.add(p to s)
                }
            }
            val list = books.getOrPut(symbol) { mutableListOf() }
            list.add(Book(now, levels))
            list.removeAll { it.t < now - WINDOW }
        }
    }

    private fun f(v: Double) = String.format(Locale.US, "%.6f", v)

    private fun swings(c: List<Candle>, high: Boolean): List<Double> =
        (2 until c.size - 2).mapNotNull { i ->
            val v = if (high) c[i].high else c[i].low
            val near = (i - 2..i + 2).map { if (high) c[it].high else c[it].low }
            if (v == (if (high) near.maxOrNull() else near.minOrNull())) v else null
        }

    fun report(symbol: String, m5: List<Candle>, m15: List<Candle>,
               long: Boolean, entry: Double, target: Double): String {
        // CHoCH: the breakout reverses the previous 5M swing direction
        val s = swings(m5.dropLast(1), long).takeLast(2)
        val choch = s.size == 2 && (if (long) s[1] < s[0] else s[1] > s[0])
        val support = swings(m15, false).filter { it < entry }.maxOrNull()
        val resist = swings(m15, true).filter { it > entry }.minOrNull()
        val blocked = if (long) resist != null && resist < target
                      else support != null && support > target
        return (if (choch) "CHoCH (reversal)" else "BOS (continuation)") +
            "\nSupport ${support?.let { f(it) } ?: "none"}  Resistance ${resist?.let { f(it) } ?: "none"}" +
            (if (blocked) "\nWARNING: zone before T1" else "") + "\n" + flow(symbol, long)
    }

    @Synchronized
    private fun flow(symbol: String, long: Boolean?): String {
        val list = trades[symbol]?.values?.sortedBy { it.t } ?: emptyList()
        if (list.size < 30) return "Order flow: not enough data"
        val buy = list.filter { it.buy }.sumOf { it.size }
        val sell = list.filter { !it.buy }.sumOf { it.size }
        val delta = buy - sell
        val change = list.last().price - list.first().price
        val absorb = when {
            delta < 0 && change >= 0 -> "sellers absorbed"
            delta > 0 && change <= 0 -> "buyers absorbed"
            else -> "none"
        }
        val step = list.last().price * 0.001
        val hv = list.groupBy { floor(it.price / step) }
            .maxByOrNull { e -> e.value.sumOf { it.size } }!!.key * step
        val verdict = if (long == null) "" else {
            val agrees = if (long) delta > 0 || absorb == "sellers absorbed"
                         else delta < 0 || absorb == "buyers absorbed"
            if (agrees) "\nFlow AGREES" else "\nFlow AGAINST"
        }
        val minutes = (list.last().t - list.first().t) / 60
        return "Delta ${f(delta)} (${minutes} min sample)\nAbsorption: $absorb\nHigh volume near ${f(hv)}$verdict"
    }

    @Synchronized
    fun screen(symbol: String): String {
        val list = trades[symbol]?.values?.toList() ?: emptyList()
        val snaps = books[symbol] ?: emptyList<Book>()
        val price = list.maxByOrNull { it.t }?.price ?: return "Collecting data..."
        val step = price * 0.001
        val out = StringBuilder(flow(symbol, null))
        out.append("\n\nFOOTPRINT  price | sell x buy (! = 3x)\n")
        list.groupBy { floor(it.price / step) }.toSortedMap(reverseOrder()).forEach { (k, v) ->
            val b = v.filter { it.buy }.sumOf { it.size }
            val s = v.filter { !it.buy }.sumOf { it.size }
            val mark = if (b >= 3 * s || s >= 3 * b) " !" else ""
            out.append("${f(k * step)} | ${"%.1f".format(s)} x ${"%.1f".format(b)}$mark\n")
        }
        out.append("\nLIQUIDITY HEATMAP (average resting size)\n")
        val heat = snaps.flatMap { it.levels }.groupBy { floor(it.first / step) }
            .mapValues { e -> e.value.sumOf { it.second } / snaps.size }
        val top = heat.values.maxOrNull() ?: 1.0
        heat.toSortedMap(reverseOrder()).forEach { (k, v) ->
            out.append("${f(k * step)} ${"█".repeat((v / top * 14).toInt() + 1)}\n")
        }
        return out.toString()
    }
}

class FlowActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var view: TextView
    private var symbol = ""
    private val refresh: Runnable = object : Runnable {
        override fun run() {
            show()
            handler.postDelayed(this, 5000)
        }
    }

    private fun show() {
        if (symbol.isEmpty()) symbol = OrderFlow.symbols.firstOrNull() ?: ""
        view.text = "$symbol   (tap for next coin)\n\n" + OrderFlow.screen(symbol)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        symbol = intent.getStringExtra("symbol") ?: ""
        view = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(30, 30, 30, 30)
            setOnClickListener {
                val all = OrderFlow.symbols
                if (all.isNotEmpty()) symbol = all[(all.indexOf(symbol) + 1) % all.size]
                show()
            }
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
            addView(view)
        })
    }

    override fun onResume() { super.onResume(); refresh.run() }
    override fun onPause() { super.onPause(); handler.removeCallbacks(refresh) }
}
