package com.deltaliquidity.radar

import android.app.*
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.IBinder
import android.os.PowerManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs

private const val RISK_USD = 1.0   // money lost if stop is hit: CHANGE THIS
private const val TOP_COINS = 40   // most traded coins to scan

class ScannerService : Service() {
    @Volatile private var running = false
    private var wakeLock: PowerManager.WakeLock? = null
    private val api = DeltaApi()
    private val alerted = mutableSetOf<String>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannels()
        startForeground(1, status("Scanner starting..."))
        if (!running) {
            running = true
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "radar:scan")
                .apply { acquire() }
            thread { scanLoop() }
            thread {
                while (running) {
                    for (symbol in OrderFlow.symbols) {
                        try { OrderFlow.collect(api, symbol) } catch (_: Exception) {}
                        Thread.sleep(100)
                    }
                    Thread.sleep(2000)
                }
            }
        }
        return START_STICKY
    }

    private fun scanLoop() {
        val done = mutableMapOf<String, Long>()
        while (running) {
            var failed = 0
            try {
                val coins = api.tickers().take(TOP_COINS)
                OrderFlow.symbols = coins.take(20).map { it.symbol }
                for (coin in coins) {
                    if (!running) return
                    val slot = (System.currentTimeMillis() / 1000 - 10) / 300
                    if (done[coin.symbol] == slot) continue
                    try {
                        if (check(coin.symbol, slot)) done[coin.symbol] = slot
                    } catch (e: Exception) {
                        failed++
                    }
                    Thread.sleep(150)
                }
                val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                update("${coins.size} coins • last scan $time • $failed failed")
            } catch (e: Exception) {
                update("Network/API error, retrying")
            }
            try { Thread.sleep(15_000) } catch (_: InterruptedException) { return }
        }
    }

    private fun closed(symbol: String, tf: String, secs: Long): List<Candle> {
        val now = System.currentTimeMillis() / 1000
        return api.candles(symbol, tf).filter { it.time + secs <= now }
    }

    // returns false if the newest candle is not available yet
    private fun check(symbol: String, slot: Long): Boolean {
        // 1) 1H direction
        val h = closed(symbol, "1h", 3600)
        if (h.size < 20) return true
        val long = h.last().close >= h.takeLast(20).map { it.close }.average()

        // 2) 15M liquidity sweep within the last 4 candles
        val m15 = closed(symbol, "15m", 900)
        if (m15.size < 25) return true
        val sweep = (m15.size - 4 until m15.size).reversed().map { i ->
            val c = m15[i]
            val before = m15.subList(i - 20, i)
            val swept = if (long) {
                val level = before.minOf { it.low }
                c.low < level && c.close > level
            } else {
                val level = before.maxOf { it.high }
                c.high > level && c.close < level
            }
            if (swept) c else null
        }.firstOrNull { it != null } ?: return true

        // 3) 5M fresh break of structure after the sweep
        val m5 = closed(symbol, "5m", 300)
        if (m5.size < 20) return true
        val last = m5.last()
        if (last.time < (slot - 1) * 300) return false
        val sweepEnd = sweep.time + 900
        if (last.time < sweepEnd) return true
        val prev = m5.dropLast(1).takeLast(12)
        val level = if (long) prev.maxOf { it.high } else prev.minOf { it.low }
        val before = prev.last().close
        val bos = if (long) last.close > level && before <= level
                  else last.close < level && before >= level
        if (!bos) return true
        val broken = m5.filter { it.time >= sweepEnd }.any {
            if (long) it.low < sweep.low else it.high > sweep.high
        }
        if (broken) return true

        // 4) stop, targets and size
        val atr = m5.takeLast(14).map { it.high - it.low }.average()
        val stop = if (long) sweep.low - 0.1 * atr else sweep.high + 0.1 * atr
        val risk = abs(last.close - stop)
        if (risk <= 0 || risk > 4 * atr) return true // too late / stop too far
        val dir = if (long) 1 else -1
        if (alerted.add("$symbol $dir ${sweep.time}")) {
            val side = if (long) "LONG" else "SHORT"
            alert(symbol, "$side watch: $symbol",
                "Entry ${f(last.close)}\nStop ${f(stop)}\n" +
                "T1 ${f(last.close + dir * 2 * risk)}\nT2 ${f(last.close + dir * 3 * risk)}\n" +
                "Size ${f(RISK_USD / risk)} coin units (before fees)\n" +
                OrderFlow.report(symbol, m5, m15, long, last.close, last.close + dir * 2 * risk))
        }
        return true
    }

    private fun f(v: Double) = String.format(Locale.US, "%.6f", v)

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("status", "Scanner status", NotificationManager.IMPORTANCE_LOW))
        val loud = NotificationChannel("signals", "Trade signals", NotificationManager.IMPORTANCE_HIGH)
        loud.setSound(
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
        loud.enableVibration(true)
        loud.vibrationPattern = longArrayOf(0, 800, 300, 800, 300, 800)
        nm.createNotificationChannel(loud)
    }

    private fun openApp(symbol: String = "") = PendingIntent.getActivity(
        this, symbol.hashCode(),
        Intent(this, FlowActivity::class.java).putExtra("symbol", symbol),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun status(text: String) = Notification.Builder(this, "status")
        .setSmallIcon(android.R.drawable.ic_popup_sync)
        .setContentTitle("Delta Radar is scanning")
        .setContentText(text)
        .setContentIntent(openApp())
        .setOngoing(true)
        .build()

    private fun update(text: String) =
        getSystemService(NotificationManager::class.java).notify(1, status(text))

    private fun alert(symbol: String, title: String, text: String) {
        val n = Notification.Builder(this, "signals")
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(text.replace("\n", "  "))
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openApp(symbol))
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(symbol.hashCode(), n)
    }

    override fun onDestroy() {
        running = false
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}
