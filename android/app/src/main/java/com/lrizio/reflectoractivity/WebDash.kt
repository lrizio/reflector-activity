package com.lrizio.reflectoractivity

import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentLinkedQueue

// P25, NXDN and M17 activity, read from reflectors' own public web dashboards.
// Passive only: plain HTTP page requests. Nothing joins a reflector and no callsign is sent.
// (Port of webdash.mjs; keep the two in step.)

val WEB_MODES = listOf("p25", "nxdn", "m17")
private const val LIST_URL = "https://www.pistar.uk/downloads/%s_Hosts.txt" // data provided by DVRef (https://dvref.com/aup/)
private val I = RegexOption.IGNORE_CASE

private val rxTag = Regex("<[^>]+>")
private val rxEnt = Regex("&#?\\w+;")
private val rxWs = Regex("\\s+")
private fun clean(s: String) = s.replace(rxTag, " ").replace("&nbsp;", " ").replace("&amp;", "&").replace(rxEnt, "").replace(rxWs, " ").trim()

private val rxComment = Regex("<!--[\\s\\S]*?-->")
private val rxBlocks = Regex("<(script|style|svg|form)\\b[\\s\\S]*?</\\1>", I)
private val rxDetails = Regex("<details\\b[\\s\\S]*?<summary[^>]*>([\\s\\S]*?)</summary>[\\s\\S]*?</details>", I)
private fun strip(h: String) = h.replace(rxComment, "").replace(rxBlocks, "").replace(rxDetails, "\$1")

private val CALL_HEAD = Regex("^(call\\s*-?\\s*sign(\\s*/.*)?|call|source)$", I)
private val TIME_HEAD = Regex("(time|last\\s*heard|date)", I)
private val NOT_TIME = Regex("(tx.?time|dur|uptime|connect|link)", I)
private val NOT_ACTIVITY = Regex("(reporting|last\\s*seen|connected|linked since|uptime|protocol)", I)
private val TRAFFIC_HEAD = Regex("^(target|talk\\s*group|dest(ination)?|dur(ation)?(\\s*\\(s\\))?|tx.?time(\\s*\\(s\\))?|last\\s*heard)$", I)
private val MODULE_HEAD = Regex("^module$", I)
private val TARGET_HEAD = Regex("^(target|talk\\s*group|dest(ination)?)$", I)
private val MODE_HEAD = Regex("^mode$", I)
private val STAMP = Regex("(\\d{4}[-/.]\\d\\d[-/.]\\d\\d|\\d\\d[-/.]\\d\\d[-/.]\\d{2,4}|\\b\\d{1,2}\\s+[A-Z][a-z]{2}\\b|\\b[A-Z][a-z]{2}\\s+\\d{1,2}\\b).{0,12}?\\d{1,2}:\\d\\d(:\\d\\d)?")
private val rxTableEnd = Regex("</table>", I)
private val rxTr = Regex("<tr\\b", I)
private val rxCell = Regex("<(t[hd])\\b[^>]*>([\\s\\S]*?)(?=</t[hd]>|<t[hd]\\b|</tr>|$)", I)
private val rxSplitCall = Regex("[\\s/,(-]+")
private val rxStation = Regex("^(?=.*\\d)[A-Z0-9]{3,10}$")
private val rxStamp1 = Regex("(\\d{4})[-/.](\\d\\d)[-/.](\\d\\d)\\D+(\\d{1,2}):(\\d\\d)(?::(\\d\\d))?")
private val rxStamp2 = Regex("(\\d\\d)\\.(\\d\\d)\\.(\\d{4})\\D+(\\d{1,2}):(\\d\\d)(?::(\\d\\d))?")
private val rxRadio = Regex("DMR|YSF|D-?STAR|P25|NXDN|M17", I)
private val rxTg = Regex("(?:TG\\s*)?\\b(\\d{1,7})\\b")

data class Row(val call: String, val time: String, val module: String, val target: String, val mode: String)

class WebRef(var id: String, var host: String, var shared: Boolean, var mode: String) {
    var seen: LinkedHashSet<String>? = null
    var newest: Long? = null
    @Volatile var lastOk = 0L
}

private fun ymdhms(y: String, mo: String, d: String, h: String, mi: String, s: String): Long? = try {
    LocalDateTime.of(y.toInt(), mo.toInt(), d.toInt(), h.toInt(), mi.toInt(), if (s.isEmpty()) 0 else s.toInt()).toInstant(ZoneOffset.UTC).toEpochMilli()
} catch (e: Exception) { null }

/** A page's own clock as a number, for comparing rows from the same page. null if the format is ambiguous. */
fun stampMs(t: String): Long? {
    rxStamp1.find(t)?.let { val g = it.groupValues; return ymdhms(g[1], g[2], g[3], g[4], g[5], g[6]) }
    rxStamp2.find(t)?.let { val g = it.groupValues; return ymdhms(g[3], g[2], g[1], g[4], g[5], g[6]) } // dd.mm.yyyy (mrefd)
    return null
}

private const val LATE_MS = 10 * 60_000L // a row may be listed a little after newer ones, never much later
private const val BURST = 20             // more new rows than this in one poll is a page reloading history

/** Which of this poll's rows are genuinely new transmissions? Updates ref.seen / ref.newest. */
fun takeNew(ref: WebRef, rows: List<Row>): List<Row> {
    val key = { r: Row -> "${r.call}|${r.time}" }
    var fresh = ref.seen?.let { s -> rows.filter { key(it) !in s } } ?: emptyList() // first snapshot is only a baseline
    fresh = fresh.filter { r -> val t = stampMs(r.time); val n = ref.newest; t == null || n == null || t >= n - LATE_MS }
    if (fresh.size > BURST) fresh = emptyList()
    for (r in rows) { val t = stampMs(r.time); val n = ref.newest; if (t != null && (n == null || t > n)) ref.newest = t }
    val all = LinkedHashSet<String>(ref.seen ?: emptySet()); rows.forEach { all.add(key(it)) }
    val cap = maxOf(600, rows.size * 2)
    ref.seen = LinkedHashSet(all.toList().takeLast(cap))
    return fresh
}

private class Cols(val n: Int, val call: Int, val time: Int, val module: Int, val target: Int, val mode: Int)

/** found = a readable activity table exists */
fun parseActivity(html: String): Pair<Boolean, List<Row>> {
    val out = LinkedHashMap<String, Row>()
    var found = false
    for (table in rxTableEnd.split(strip(html))) {
        var cols: Cols? = null
        for (tr in rxTr.split(table).drop(1)) {
            val text = rxCell.findAll(tr).map { clean(it.groupValues[2]) }.toList()
            if (text.isEmpty()) continue
            val call = text.indexOfFirst { CALL_HEAD.containsMatchIn(it) }
            if (call >= 0) { // header row
                val time = text.indexOfFirst { TIME_HEAD.containsMatchIn(it) && !NOT_TIME.containsMatchIn(it) }
                // A bare "Time | Callsign" table is usually the connected-repeater list (times refresh on every
                // keep-alive). Only accept tables with a column that shows real traffic.
                cols = if (time >= 0 && text.none { NOT_ACTIVITY.containsMatchIn(it) } && text.any { TRAFFIC_HEAD.containsMatchIn(it) })
                    Cols(text.size, call, time, text.indexOfFirst { MODULE_HEAD.containsMatchIn(it) },
                        text.indexOfFirst { TARGET_HEAD.containsMatchIn(it) }, text.indexOfFirst { MODE_HEAD.containsMatchIn(it) })
                else null
                if (cols != null) found = true
                continue
            }
            if (cols == null || text.size < cols.n - 1) continue
            val time = text.getOrNull(cols.time)?.let { STAMP.find(it)?.value } // absolute stamps only: "2 min ago" would re-count forever
            val station = (text.getOrNull(cols.call) ?: "").uppercase().split(rxSplitCall).first()
            if (time == null || !rxStation.matches(station)) continue
            out["$station|$time"] = Row(
                station, time,
                if (cols.module >= 0) (text.getOrNull(cols.module) ?: "").take(1).uppercase() else "",
                if (cols.target >= 0) text.getOrNull(cols.target) ?: "" else "",
                if (cols.mode >= 0) text.getOrNull(cols.mode) ?: "" else "",
            )
        }
    }
    return found to out.values.toList()
}

/** Many hosts run several services; only accept a page that really is this mode's dashboard. */
private fun isModeDashboard(mode: String, html: String): Boolean {
    val title = Regex("<title[^>]*>[\\s\\S]*?</title>", I).find(html)?.value ?: ""
    val heads = Regex("<h[1-3][^>]*>[\\s\\S]*?</h[1-3]>", I).findAll(html).take(4).joinToString(" ") { it.value }
    val head = clean("$title $heads")
    if (Regex("xlx|urfd|\\bURF\\w{3}\\b", I).containsMatchIn(head)) return false // multi-protocol pages mix every mode
    if (mode == "m17") return Regex("mrefd|m17", I).containsMatchIn(head) || Regex("mrefd", I).containsMatchIn(html)
    if (Regex("mrefd", I).containsMatchIn(html)) return false
    return if (mode == "p25") Regex("p25|project\\s*25", I).containsMatchIn(head) else Regex("nxdn", I).containsMatchIn(head)
}

/** Rows that belong to one reflector: right mode, and (P25/NXDN) the right talkgroup. */
private fun rowsFor(ref: WebRef, rows: List<Row>, shared: Boolean): List<Row> = rows.filter { r ->
    // a "Mode" column only filters when it names a radio mode (mrefd uses it for Stream/Packet)
    if (rxRadio.containsMatchIn(r.mode) && !r.mode.uppercase().contains(ref.mode.uppercase())) return@filter false
    if (ref.mode == "m17") return@filter !shared
    val tg = rxTg.find(r.target)?.groupValues?.get(1)
    if (tg != null) tg == ref.id else !shared // no talkgroup shown: only safe when the host has a single reflector
}

private fun getPage(host: String, ms: Int) = Http.get("http://${if (host.contains(":")) "[$host]" else host}/", ms)

suspend fun <T> pool(items: List<T>, size: Int, fn: suspend (T) -> Unit) = coroutineScope {
    val q = ConcurrentLinkedQueue(items)
    repeat(size) { launch { while (true) { fn(q.poll() ?: break) } } }
}

class WebState { @Volatile var listed = 0; @Volatile var refs: Map<String, WebRef> = emptyMap() }

class WebDash(private val dir: File, private val optOutIps: () -> Set<String>, private val onTx: (WebRef, Row) -> Unit) {
    val state = WEB_MODES.associateWith { WebState() }
    private val cacheFile = File(dir, "web_dashboards.json")
    @Volatile private var busy = false

    private fun loadHosts(mode: String): List<Triple<String, String, Int>> {
        val rows = Http.get(LIST_URL.format(mode.uppercase()), 30_000).lines().filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.trim().split(Regex("\\s+")) }.filter { it.size >= 3 && (it[2].toIntOrNull() ?: 0) != 0 }
            .map { Triple(it[0], it[1], it[2].toInt()) }
        if (rows.size < 20) throw Exception("unexpected host list content")
        return rows
    }

    private fun apply(mode: String, listed: Int, found: List<Triple<String, String, Boolean>>) {
        val s = state.getValue(mode)
        s.refs = found.associate { (id, host, shared) ->
            id to (s.refs[id]?.also { it.host = host; it.shared = shared; it.mode = mode } ?: WebRef(id, host, shared, mode))
        }
        s.listed = listed
        android.util.Log.i("web", "[$mode] ${found.size} readable dashboards of $listed listed reflectors")
    }

    private suspend fun discover() {
        val cache = JSONObject()
        for (mode in WEB_MODES) {
            try {
                val rows = loadHosts(mode)
                val found = java.util.Collections.synchronizedList(ArrayList<Triple<String, String, Boolean>>())
                pool(rows.groupBy { it.second }.toList(), 20) { (host, refs) ->
                    try {
                        if (host in optOutIps()) return@pool
                        val html = getPage(host, 8000)
                        if (!isModeDashboard(mode, html) || !parseActivity(html).first) return@pool
                        for (r in refs) found.add(Triple(r.first, host, refs.size > 1))
                    } catch (e: Exception) { /* no web page */ }
                }
                if (found.isEmpty()) throw Exception("no readable dashboards found, keeping the old list")
                val arr = JSONArray()
                found.forEach { arr.put(JSONObject().put("id", it.first).put("host", it.second).put("shared", it.third)) }
                cache.put(mode, JSONObject().put("listed", rows.size).put("found", arr))
                apply(mode, rows.size, found.toList())
            } catch (e: Exception) { android.util.Log.w("web", "[$mode] discovery failed: ${e.message}") }
        }
        if (cache.length() == WEB_MODES.size) cacheFile.writeText(JSONObject().put("ts", System.currentTimeMillis()).put("modes", cache).toString())
    }

    private suspend fun poll() {
        if (busy) return
        busy = true
        try {
            val refs = WEB_MODES.flatMap { state.getValue(it).refs.values }
            pool(refs.groupBy { "${it.mode}|${it.host}" }.values.toList(), 10) { group ->
                try {
                    val page = parseActivity(getPage(group[0].host, 10_000))
                    if (!page.first) return@pool
                    for (ref in group) {
                        ref.lastOk = System.currentTimeMillis()
                        for (r in takeNew(ref, rowsFor(ref, page.second, ref.shared))) onTx(ref, r)
                    }
                } catch (e: Exception) { /* unreachable this round */ }
            }
        } finally { busy = false }
    }

    suspend fun run() = coroutineScope {
        var age = Long.MAX_VALUE
        try {
            val c = JSONObject(cacheFile.readText())
            for (m in WEB_MODES) {
                val e = c.getJSONObject("modes").getJSONObject(m); val a = e.getJSONArray("found")
                apply(m, e.getInt("listed"), (0 until a.length()).map { a.getJSONObject(it) }.map { Triple(it.getString("id"), it.getString("host"), it.getBoolean("shared")) })
            }
            age = System.currentTimeMillis() - c.getLong("ts")
        } catch (e: Exception) { /* no cache yet */ }
        launch { if (age > 7 * 86400_000L) discover(); while (true) { delay(7 * 86400_000L); discover() } }
        while (true) { poll(); delay(60_000) }
    }
}
