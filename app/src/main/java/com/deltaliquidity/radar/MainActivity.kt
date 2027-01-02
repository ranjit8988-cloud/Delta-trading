// Add your app's "package ..." line here.
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

// time = candle OPEN time in seconds (UTC). Lists must be oldest first, CLOSED candles only.
data class SmcCandle(val time: Long, val open: Double, val high: Double, val low: Double, val close: Double)
data class SmcSignal(val time: Long, val long: Boolean, val stop: Double)
data class SmcTrade(val time: Long, val r: Double)
data class SmcReport(val closed: List<SmcTrade>, val signalNow: SmcSignal?) {
    val trades get() = closed.size
    val wins get() = closed.count { it.r > 0 }
    val netR get() = closed.sumOf { it.r }
    val maxDrawdownR: Double get() {
        var net = 0.0; var peak = 0.0; var dd = 0.0
        closed.sortedBy { it.time }.forEach {
            net += it.r; peak = maxOf(peak, net); dd = maxOf(dd, peak - net)
        }
        return dd
    }
}
// Turn a filter off to test what it really adds.
data class SmcConfig(
    val fvg: Boolean = true, val orderBlock: Boolean = true,
    val premiumDiscount: Boolean = true, val sessions: Boolean = true
)

object SmcStrategy {
    private const val K = 2                  // candles each side to confirm a swing
    private const val MSS_WAIT = 12          // 5m candles allowed for the structure shift
    private const val STOP_BUFFER = 0.0005   // 0.05% beyond the sweep extreme
    private const val MIN_RISK = 0.0015      // skip very tight stops (fees eat them)

    private fun swingHigh(c: List<SmcCandle>, p: Int) =
        p >= K && (p - K..p + K).all { it == p || c[it].high < c[p].high }

    private fun swingLow(c: List<SmcCandle>, p: Int) =
        p >= K && (p - K..p + K).all { it == p || c[it].low > c[p].low }

    // Step 1: direction. +1 after a close above the last swing high, -1 below the last swing low.
    private fun bias(c: List<SmcCandle>): IntArray {
        var hi = Double.NaN
        var lo = Double.NaN
        var b = 0
        return IntArray(c.size) { i ->
            val p = i - K
            if (p >= K) {
                if (swingHigh(c, p)) hi = c[p].high
                if (swingLow(c, p)) lo = c[p].low
            }
            if (c[i].close > hi) b = 1
            if (c[i].close < lo) b = -1
            b
        }
    }

    // Steps 2 and 3: previous day / previous 4H high and low = key levels and liquidity.
    private class Range(val idOf: (Long) -> Long) {
        var id = -1L
        var hi = Double.NaN
        var lo = Double.NaN
        var prevHi = Double.NaN
        var prevLo = Double.NaN
        fun add(c: SmcCandle) {
            val n = idOf(c.time)
            if (n != id) {
                prevHi = hi; prevLo = lo
                hi = c.high; lo = c.low; id = n
            } else {
                hi = maxOf(hi, c.high); lo = minOf(lo, c.low)
            }
        }
        fun rejected(c: SmcCandle, long: Boolean) =
            if (long) c.low < prevLo && c.close > prevLo
            else c.high > prevHi && c.close < prevHi
    }

    // Sessions in UTC: Asia 00-08, London 08-13, New York 13-24.
    private fun session(t: Long): Long {
        val hour = t % 86_400 / 3600
        return t / 86_400 * 3 + if (hour < 8) 0 else if (hour < 13) 1 else 2
    }

    private fun ranges(cfg: SmcConfig): List<Range> {
        val list = mutableListOf(Range { it / 86_400 }, Range { it / 14_400 })
        if (cfg.sessions) list.add(Range { session(it) })
        return list
    }

    // 4H order block: last opposite candle before a structure break (latest one per 4H candle).
    private fun orderBlocks(c: List<SmcCandle>, bias: IntArray): List<SmcCandle?> {
        var ob: SmcCandle? = null
        return c.indices.map { i ->
            if (bias[i] != 0 && (i == 0 || bias[i] != bias[i - 1])) {
                ob = (i - 1 downTo maxOf(0, i - 10)).map { c[it] }
                    .firstOrNull { (it.close - it.open) * bias[i] < 0 }
            }
            ob
        }
    }

    // 3-candle fair value gap in the trade direction, somewhere between from and to.
    private fun hasFvg(c: List<SmcCandle>, from: Int, to: Int, dir: Int) =
        (maxOf(2, from)..to).any {
            if (dir == 1) c[it].low > c[it - 2].high else c[it].high < c[it - 2].low
        }

    /**
     * main = 5m candles of the coin you trade (e.g. BTCUSD)
     * h4   = 4H candles of the traded coin
     * feePct = fee per side in percent. Check your real Delta Exchange rate.
     */
    fun run(
        main: List<SmcCandle>, h4: List<SmcCandle>,
        rr: Double = 2.0, feePct: Double = 0.059, cfg: SmcConfig = SmcConfig()
    ): SmcReport {
        val h4Bias = bias(h4)
        val blocks = orderBlocks(h4, h4Bias)
        val mine = ranges(cfg)
        val closed = mutableListOf<SmcTrade>()
        var setupAt = 0
        var signalNow: SmcSignal? = null

        var swingH = Double.NaN
        var swingL = Double.NaN
        var h = -1                          // last CLOSED 4H candle

        // waiting setup
        var setup = 0                       // +1 long, -1 short, 0 none
        var trigger = 0.0
        var extreme = 0.0
        var age = 0

        // open trade
        var pending: SmcSignal? = null
        var side = 0
        var entry = 0.0
        var stop = 0.0
        var target = 0.0

        for (i in main.indices) {
            val c = main[i]
            mine.forEach { it.add(c) }

            while (h + 1 < h4.size && h4[h + 1].time + 14_400 <= c.time + 300) h++
            val dir = if (h >= 0) h4Bias[h] else 0

            // enter at the open of the candle after the signal
            pending?.let { s ->
                val d = if (s.long) 1 else -1
                val risk = (c.open - s.stop) * d
                if (risk >= c.open * MIN_RISK) {
                    side = d; entry = c.open; stop = s.stop; target = entry + d * rr * risk
                }
                pending = null
            }

            // manage the open trade (if stop and target hit in one candle, count the stop)
            if (side != 0) {
                val hitStop = if (side == 1) c.low <= stop else c.high >= stop
                val hitTarget = if (side == 1) c.high >= target else c.low <= target
                if (hitStop || hitTarget) {
                    val exit = if (hitStop) stop else target
                    val risk = (entry - stop) * side
                    val r = ((exit - entry) * side - (entry + exit) * feePct / 100) / risk
                    closed.add(SmcTrade(c.time, r))
                    side = 0
                }
            }

            val p = i - K
            if (p >= K) {
                if (swingHigh(main, p)) swingH = main[p].high
                if (swingLow(main, p)) swingL = main[p].low
            }
            if (side != 0) { setup = 0; continue }

            // Step 4a: liquidity sweep + rejection
            if (setup == 0 && dir != 0) {
                val long = dir == 1
                val swept = mine.any { it.rejected(c, long) }
                val level = if (long) swingH else swingL
                var zoneOk = true
                if (cfg.premiumDiscount && h >= 0) {
                    // dealing range = last 30 4H candles; buy below the middle, sell above
                    val recent = h4.subList(maxOf(0, h - 29), h + 1)
                    val mid = (recent.maxOf { it.high } + recent.minOf { it.low }) / 2
                    zoneOk = (mid - c.close) * dir > 0
                }
                if (cfg.orderBlock) {
                    val ob = if (h >= 0) blocks[h] else null
                    zoneOk = zoneOk && ob != null && c.low <= ob.high && c.high >= ob.low
                }
                if (swept && zoneOk && !level.isNaN()) {
                    setupAt = i
                    setup = dir
                    trigger = level
                    extreme = if (long) c.low else c.high
                    age = 0
                    continue
                }
            }

            // Step 4b: market structure shift confirms the entry
            if (setup != 0) {
                age++
                extreme = if (setup == 1) minOf(extreme, c.low) else maxOf(extreme, c.high)
                val shifted = if (setup == 1) c.close > trigger else c.close < trigger
                if (dir != setup || age > MSS_WAIT) {
                    setup = 0
                } else if (shifted && (!cfg.fvg || hasFvg(main, setupAt, i, setup))) {
                    val s = SmcSignal(c.time, setup == 1, extreme * (1 - setup * STOP_BUFFER))
                    pending = s
                    if (i == main.lastIndex) signalNow = s
                    setup = 0
                }
            }
        }
        return SmcReport(closed, signalNow)
    }
}

// Delta Exchange India public API. Call from a background thread.
object SmcScanner {
    private const val BASE = "https://api.india.delta.exchange/v2"

    private fun get(path: String): JSONObject {
        val con = URL(BASE + path).openConnection() as HttpURLConnection
        con.connectTimeout = 15_000
        con.readTimeout = 15_000
        try {
            return JSONObject(con.inputStream.bufferedReader().use { it.readText() })
        } finally {
            con.disconnect()
        }
    }

    fun topSymbols(n: Int = 20): List<String> {
        val a = get("/tickers?contract_types=perpetual_futures").getJSONArray("result")
        return (0 until a.length()).map { a.getJSONObject(it) }
            .sortedByDescending { it.optDouble("turnover_usd", 0.0) }
            .take(n).map { it.getString("symbol") }
    }

    private fun candles(symbol: String, res: String, sec: Long, days: Int): List<SmcCandle> {
        val now = System.currentTimeMillis() / 1000
        var start = now - days * 86_400L
        val out = sortedMapOf<Long, SmcCandle>()
        while (start < now) {
            val end = minOf(now, start + sec * 1999)
            val a = get("/history/candles?resolution=$res&symbol=$symbol&start=$start&end=$end")
                .getJSONArray("result")
            for (i in 0 until a.length()) {
                val j = a.getJSONObject(i)
                val t = j.getLong("time")
                if (t + sec <= now) out[t] = SmcCandle(t, j.getDouble("open"),
                    j.getDouble("high"), j.getDouble("low"), j.getDouble("close"))
            }
            start = end + 1
            Thread.sleep(200) // stay within rate limits
        }
        return out.values.toList()
    }

    // days = 90 for a backtest, 10 for a live scan.
    fun scan(
        days: Int, rr: Double = 2.0, cfg: SmcConfig = SmcConfig(),
        onResult: (String, SmcReport) -> Unit, onError: (String, Exception) -> Unit
    ) {
        for (symbol in topSymbols()) {
            try {
                val main = candles(symbol, "5m", 300, days)
                val h4 = candles(symbol, "4h", 14_400, days + 30)
                onResult(symbol, SmcStrategy.run(main, h4, rr, cfg = cfg))
            } catch (e: Exception) {
                onError(symbol, e)
            }
        }
    }
}

