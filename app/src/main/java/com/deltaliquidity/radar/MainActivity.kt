package com.deltaliquidity.radar

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private val bg = Color(0xFF080D18)
private val panel = Color(0xFF111B2B)
private val muted = Color(0xFF91A0B8)
private val green = Color(0xFF26D7A0)
private val red = Color(0xFFFF647C)
private val blue = Color(0xFF63A9FF)

data class Contract(
    val symbol: String, val price: Double, val change: Double,
    val volumeUsd: Double, val oi: Double, val funding: Double
)
data class Candle(val time: Long, val open: Double, val high: Double,
                  val low: Double, val close: Double, val volume: Double)
data class Analysis(
    val trend: String, val structure: String, val atr: Double,
    val bsl: Double, val ssl: Double, val delta: Double,
    val absorption: String, val entry: String, val stop: Double,
    val target1: Double, val target2: Double
)

class DeltaApi {
    private val client = OkHttpClient.Builder()
        .callTimeout(12, TimeUnit.SECONDS).build()
    private val base = "https://api.india.delta.exchange"

    private fun get(path: String): JSONObject {
        val request = Request.Builder().url(base + path).header("Accept", "application/json").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("Delta API HTTP ${response.code}")
            return JSONObject(response.body?.string() ?: "{}")
        }
    }
    private fun num(o: JSONObject, vararg keys: String): Double {
        for (k in keys) {
            val v = o.opt(k)
            val d = when (v) {
                is Number -> v.toDouble()
                is String -> v.toDoubleOrNull()
                else -> null
            }
            if (d != null && d.isFinite()) return d
        }
        return 0.0
    }
    fun tickers(): List<Contract> {
        val root = get("/v2/tickers?contract_types=perpetual_futures")
        val arr = root.optJSONArray("result") ?: JSONArray()
        val out = mutableListOf<Contract>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val symbol = o.optString("symbol")
            if (symbol.isBlank()) continue
            val price = num(o, "close", "last_price", "mark_price")
            val volume = num(o, "turnover_24h", "volume_usd_24h", "turnover", "volume")
            val change = num(o, "price_change_percent_24h", "change_percentage_24h")
            val oi = num(o, "oi", "open_interest")
            val funding = num(o, "funding_rate")
            out.add(Contract(symbol, price, change, volume, oi, funding))
        }
        return out.sortedByDescending { it.volumeUsd }
    }
    fun candles(symbol: String, resolution: String): List<Candle> {
        val end = System.currentTimeMillis() / 1000
        val span = when (resolution) { "1h" -> 60*60*100; "15m" -> 15*60*100; else -> 5*60*100 }
        val root = get("/v2/history/candles?resolution=$resolution&symbol=$symbol&start=${end-span}&end=$end")
        val arr = root.optJSONArray("result") ?: JSONArray()
        val out = mutableListOf<Candle>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(Candle(
                num(o, "time", "timestamp").toLong(),
                num(o, "open"), num(o, "high"), num(o, "low"),
                num(o, "close"), num(o, "volume")
            ))
        }
        return out.sortedBy { it.time }
    }
    fun orderbook(symbol: String): JSONObject = get("/v2/l2orderbook/$symbol?depth=20")
    fun trades(symbol: String): JSONArray {
        val root = get("/v2/trades/$symbol")
        return root.optJSONArray("result") ?: root.optJSONObject("result")?.optJSONArray("trades") ?: JSONArray()
    }
}

private fun analyse(candles: List<Candle>, trades: JSONArray): Analysis {
    if (candles.size < 10) return Analysis("Loading", "Insufficient candles", 0.0, 0.0, 0.0, 0.0, "Unavailable", "Wait", 0.0, 0.0, 0.0)
    val last = candles.last()
    val recent = candles.takeLast(20)
    val prior = candles.dropLast(5).takeLast(15)
    val ema = candles.takeLast(20).map { it.close }.average()
    val trend = if (last.close >= ema) "BULLISH" else "BEARISH"
    val priorHigh = prior.maxOf { it.high }
    val priorLow = prior.minOf { it.low }
    val structure = when {
        last.close > priorHigh -> "Bullish BOS"
        last.close < priorLow -> "Bearish BOS"
        else -> "Range / wait for break"
    }
    val atr = recent.map { it.high - it.low }.average()
    val bsl = recent.maxOf { it.high }
    val ssl = recent.minOf { it.low }
    var buy = 0.0; var sell = 0.0
    for (i in 0 until trades.length()) {
        val t = trades.optJSONObject(i) ?: continue
        val size = t.opt("size").toString().toDoubleOrNull() ?: t.opt("quantity").toString().toDoubleOrNull() ?: 0.0
        val side = t.optString("side").lowercase()
        if (side == "buy") buy += size else if (side == "sell") sell += size
    }
    val delta = buy - sell
    val absorption = when {
        delta > 0 && last.close < last.open -> "Possible sell-side absorption"
        delta < 0 && last.close > last.open -> "Possible buy-side absorption"
        else -> "No clear absorption signal"
    }
    val entry = if (trend == "BULLISH" && structure == "Bullish BOS") "Long watch" else
        if (trend == "BEARISH" && structure == "Bearish BOS") "Short watch" else "No confirmed entry"
    val stop = if (trend == "BULLISH") last.close - atr else last.close + atr
    val risk = abs(last.close - stop)
    val t1 = if (trend == "BULLISH") last.close + 2*risk else last.close - 2*risk
    val t2 = if (trend == "BULLISH") last.close + 3*risk else last.close - 3*risk
    return Analysis(trend, structure, atr, bsl, ssl, delta, absorption, entry, stop, t1, t2)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        }
        startForegroundService(android.content.Intent(this, ScannerService::class.java))
        setContent { RadarApp() }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RadarApp() {
    val api = remember { DeltaApi() }
    val scope = rememberCoroutineScope()
    var contracts by remember { mutableStateOf<List<Contract>>(emptyList()) }
    var selected by remember { mutableStateOf("") }
    var candles by remember { mutableStateOf<List<Candle>>(emptyList()) }
    var analysis by remember { mutableStateOf<Analysis?>(null) }
    var book by remember { mutableStateOf<JSONObject?>(null) }
    var error by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    var timeframe by remember { mutableStateOf("5m") }
    var lastUpdated by remember { mutableStateOf("Waiting for data") }

    fun refresh() {
        scope.launch {
            loading = true
            try {
                val fresh = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { api.tickers() }
                contracts = fresh
                if (selected.isBlank() || fresh.none { it.symbol == selected }) selected = fresh.firstOrNull()?.symbol ?: ""
                if (selected.isNotBlank()) {
                    val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        val c = api.candles(selected, timeframe)
                        val t = try { api.trades(selected) } catch (_: Exception) { JSONArray() }
                        val b = try { api.orderbook(selected) } catch (_: Exception) { null }
                        Triple(c, t, b)
                    }
                    candles = result.first
                    analysis = analyse(result.first, result.second)
                    book = result.third
                }
                lastUpdated = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
                error = ""
            } catch (e: Exception) { error = e.message ?: "Network/API error" }
            loading = false
        }
    }
    LaunchedEffect(Unit) {
        while (isActive) { refresh(); delay(30_000) }
    }
    LaunchedEffect(selected, timeframe) { if (selected.isNotBlank()) refresh() }

    MaterialTheme(colorScheme = darkColorScheme(
        background = bg, surface = panel, primary = blue, onBackground = Color.White,
        onSurface = Color.White
    )) {
        Scaffold(containerColor = bg, topBar = {
            TopAppBar(
                title = { Column { Text("DELTA LIQUIDITY RADAR", fontWeight = FontWeight.Bold, fontSize = 17.sp); Text("PUBLIC DATA • READ ONLY", color = muted, fontSize = 10.sp) } },
                actions = { IconButton(onClick = { refresh() }) { Icon(Icons.Default.Refresh, "Refresh", tint = blue) } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = bg)
            )
        }) { pad ->
            LazyColumn(Modifier.fillMaxSize().padding(pad).padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        StatCard("ACTIVE PERPS", contracts.size.toString(), Modifier.weight(1f))
                        StatCard("VOLUME FILTER", "$2M / 1H*", Modifier.weight(1f))
                        StatCard("UPDATED", lastUpdated, Modifier.weight(1f))
                    }
                    Text("*Scanner ranks contracts using available 24h ticker turnover; 1H volume filter is a planned refinement.", color = muted, fontSize = 10.sp, modifier = Modifier.padding(top = 4.dp))
                }
                item {
                    SectionTitle("TOP FUTURES BY VOLUME")
                    if (contracts.isEmpty()) Text("Loading public Delta market data…", color = muted)
                    contracts.take(20).forEachIndexed { index, c ->
                        ContractRow(index + 1, c, selected == c.symbol) { selected = c.symbol }
                    }
                }
                item {
                    SectionTitle("SELECTED CONTRACT")
                    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = !expanded }) {
                        OutlinedTextField(
                            value = selected.ifBlank { "Select contract" }, onValueChange = {},
                            readOnly = true, label = { Text("Top 20 perpetual futures") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                            modifier = Modifier.fillMaxWidth().menuAnchor()
                        )
                        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                            contracts.take(20).forEach { c ->
                                DropdownMenuItem(text = { Text(c.symbol) }, onClick = { selected = c.symbol; expanded = false })
                            }
                        }
                    }
                }
                item {
                    SectionTitle("MULTI-TIMEFRAME ANALYSIS")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("5m", "15m", "1h").forEach { tf ->
                            FilterChip(selected = timeframe == tf, onClick = { timeframe = tf }, label = { Text(tf) })
                        }
                    }
                    analysis?.let { a ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            StatCard("DIRECTION", a.trend, Modifier.weight(1f), if (a.trend == "BULLISH") green else red)
                            StatCard("STRUCTURE", a.structure, Modifier.weight(1f), blue)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            StatCard("BSL", fmt(a.bsl), Modifier.weight(1f))
                            StatCard("SSL", fmt(a.ssl), Modifier.weight(1f))
                        }
                        StatCard("SETUP STATUS", a.entry, Modifier.fillMaxWidth(), if (a.entry.contains("watch")) green else muted)
                        PriceChart(candles)
                    } ?: Text("Waiting for candle data…", color = muted)
                }
                item {
                    SectionTitle("RISK & TARGET PLANNER")
                    analysis?.let { a ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            StatCard("STOP LOSS", fmt(a.stop), Modifier.weight(1f), red)
                            StatCard("TARGET 1 (2R)", fmt(a.target1), Modifier.weight(1f), green)
                            StatCard("TARGET 2 (3R)", fmt(a.target2), Modifier.weight(1f), green)
                        }
                    }
                    Text("Illustrative levels from ATR and trend; confirm structure and position size before trading.", color = muted, fontSize = 11.sp)
                }
                item {
                    SectionTitle("ORDER FLOW & LIQUIDITY")
                    analysis?.let { a ->
                        StatCard("TRADE DELTA", String.format("%.4f", a.delta), Modifier.fillMaxWidth(), if (a.delta >= 0) green else red)
                        StatCard("ABSORPTION", a.absorption, Modifier.fillMaxWidth(), blue)
                    }
                    val bids = book?.optJSONObject("result")?.optJSONArray("buy")
                    val asks = book?.optJSONObject("result")?.optJSONArray("sell")
                    Text("L2 order book: ${bids?.length() ?: 0} bid levels • ${asks?.length() ?: 0} ask levels", color = muted, fontSize = 12.sp)
                    Text("Heatmap is represented by live depth levels; historical liquidity heatmap requires stored order-book snapshots.", color = muted, fontSize = 11.sp)
                }
                item {
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (error.isNotBlank()) Text("Data error: $error", color = red, fontSize = 12.sp)
                    Text("Alerts and background push notifications are not enabled in this starter build. No orders are sent.", color = muted, fontSize = 11.sp)
                    Spacer(Modifier.height(20.dp))
                }
            }
        }
    }
}

@Composable
fun SectionTitle(s: String) {
    Text(s, color = blue, fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp, bottom = 5.dp))
}
@Composable
fun StatCard(label: String, value: String, modifier: Modifier = Modifier, valueColor: Color = Color.White) {
    Column(modifier.background(panel, RoundedCornerShape(12.dp)).padding(10.dp)) {
        Text(label, color = muted, fontSize = 9.sp, fontWeight = FontWeight.SemiBold)
        Text(value, color = valueColor, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 2)
    }
}
@Composable
fun ContractRow(rank: Int, c: Contract, selected: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).background(if (selected) Color(0xFF1A3150) else panel, RoundedCornerShape(10.dp)).clickable { onClick() }.padding(10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("$rank", color = muted, modifier = Modifier.width(24.dp))
        Column(Modifier.weight(1f)) {
            Text(c.symbol, fontWeight = FontWeight.Bold, fontSize = 13.sp)
            Text("24h turnover ${fmt(c.volumeUsd)} • OI ${fmt(c.oi)}", color = muted, fontSize = 10.sp)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(fmt(c.price), fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
            Text("${"%.2f".format(c.change)}%", color = if (c.change >= 0) green else red, fontSize = 11.sp)
        }
    }
}
@Composable
fun PriceChart(data: List<Candle>) {
    Column(Modifier.fillMaxWidth().background(panel, RoundedCornerShape(12.dp)).padding(10.dp)) {
        Text("OHLC PRICE ACTION", color = muted, fontSize = 10.sp)
        Canvas(Modifier.fillMaxWidth().height(150.dp)) {
            if (data.size < 2) return@Canvas
            val items = data.takeLast(60)
            val lo = items.minOf { it.low }; val hi = items.maxOf { it.high }
            val range = max(hi - lo, 1e-9)
            val step = size.width / items.size
            items.forEachIndexed { i, c ->
                val x = i * step + step/2
                val yHigh = size.height - ((c.high-lo)/range*size.height).toFloat()
                val yLow = size.height - ((c.low-lo)/range*size.height).toFloat()
                val yOpen = size.height - ((c.open-lo)/range*size.height).toFloat()
                val yClose = size.height - ((c.close-lo)/range*size.height).toFloat()
                val color = if (c.close >= c.open) green else red
                drawLine(color, Offset(x, yHigh), Offset(x, yLow), strokeWidth = 2f)
                drawLine(color, Offset(x, yOpen), Offset(x, yClose), strokeWidth = max(3f, step*0.55f))
            }
        }
    }
}
private fun fmt(v: Double): String = if (!v.isFinite()) "—" else String.format("%,.4f", v)
