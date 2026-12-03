package com.lrizio.reflectoractivity

import android.content.Context
import io.socket.client.IO
import io.socket.client.Socket
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

// Collector: everything server.mjs does, on the phone. Runs only while the app is open.

class XlxRef(val name: String, val ip: String) {
    val addr: InetAddress = InetAddress.getByName(ip) // literal address, no DNS
    @Volatile var lastReply = 0L
    var sent = 0
    var seen: Set<String>? = null
    @Volatile var nodes = 0
    var country = ""; var dashboard = ""; var comment = ""
    var lastTx = 0L
    var nextPoll = 0L
}

class DplusRef(val name: String, val ip: String, var version: String) {
    var seen: Set<String>? = null
    @Volatile var nodes: Int? = null
    @Volatile var lastOk = 0L
}

class YsfRef(val id: String) {
    var name = id; var desc = ""; var host = ""; var port = 0
    lateinit var addr: InetAddress
    @Volatile var users = 0
    @Volatile var lastReply = 0L
    var sent = 0
    var nextPoll = 0L
}

class Stream(val start: Long, var last: Long, val src: String)
class YsfListen(val ref: YsfRef) {
    @Volatile var lastReply = 0L
    val streams = HashMap<String, Stream>() // guarded by synchronized(this)
}

class Collector(private val ctx: Context, val db: Db) {
    companion object {
        const val KEEP_MS = 24 * 3600_000L
        const val POLL_MS = 30_000L
        const val POLL_ACTIVE_MS = 60_000L
        const val POLL_IDLE_MS = 300_000L
        const val XLX_LIST_URL = "http://xlxapi.rlx.lu/api.php?do=GetReflectorList"
        const val YSF_URL = "https://www.pistar.uk/downloads/YSF_Hosts.txt" // data provided by DVRef (https://dvref.com/aup/)
        const val DPLUS_LIST_URL = "https://www.pistar.uk/downloads/DPlus_Hosts.txt"
    }

    val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val files: File = ctx.filesDir

    // Reflectors that must never be contacted. XLX020's operator asked not to be polled; more can be added in Settings.
    private val optOut = HashSet<String>()
    val optOutIps: MutableSet<String> = ConcurrentHashMap.newKeySet()
    var listenCall = ""; var listenTop = 50

    val xlx = ConcurrentHashMap<String, XlxRef>()
    private val xlxByIp = ConcurrentHashMap<String, XlxRef>()
    val dplus = ConcurrentHashMap<String, DplusRef>()
    val ysfRefs = ConcurrentHashMap<String, YsfRef>()
    private val ysfByAddr = ConcurrentHashMap<String, YsfRef>()
    val listen = ConcurrentHashMap<String, YsfListen>()
    @Volatile var web: WebDash? = null

    private var scope: CoroutineScope? = null
    private val sockets = ArrayList<DatagramSocket>()
    private var tgif: Socket? = null
    @Volatile private var tgifLast = 0L
    private val ysfBuf = java.util.concurrent.ConcurrentLinkedQueue<Triple<Long, String, Int>>()
    private val seenStreams = ConcurrentHashMap<String, Long>()
    private val tgNames = ConcurrentHashMap<Long, String>()
    private lateinit var listenSock: DatagramSocket

    private fun loadConfig() {
        listenCall = (prefs.getString("callsign", "") ?: "").uppercase().replace(Regex("[^A-Z0-9]"), "").take(10)
        listenTop = (prefs.getInt("listenTop", 50)).coerceIn(0, 200)
        optOut.clear(); optOut.addAll(listOf("XLX020", "REF020", "XRF020", "DCS020"))
        (prefs.getString("skip", "") ?: "").split(Regex("[\\s,;]+")).filter { it.isNotBlank() }.forEach { optOut.add(it.uppercase()) }
    }

    @Synchronized fun start() {
        if (scope != null) return
        loadConfig()
        val now = System.currentTimeMillis()
        // Collection only runs while the app is open, so after a gap the "collected so far" clock starts over.
        val away = now - (db.getMeta("last_alive")?.toLongOrNull() ?: 0L) > 2 * 60_000L
        for (k in listOf("collecting_since", "collecting_since_dmr", "collecting_since_ysf", "collecting_since_p25", "collecting_since_nxdn", "collecting_since_m17"))
            if (away || db.getMeta(k) == null) db.setMeta(k, now)
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        s.launch { try { runXlx() } catch (e: CancellationException) { throw e } catch (e: Exception) { log("xlx", e) } }
        s.launch { try { runTgif() } catch (e: CancellationException) { throw e } catch (e: Exception) { log("tgif", e) } }
        s.launch { try { runYsf() } catch (e: CancellationException) { throw e } catch (e: Exception) { log("ysf", e) } }
        s.launch {
            while (true) { db.setMeta("last_alive", System.currentTimeMillis()); delay(30_000) }
        }
        s.launch { while (true) { delay(3600_000); db.prune(KEEP_MS) } }
    }

    @Synchronized fun stop() {
        val s = scope ?: return
        scope = null
        try { unlinkAll() } catch (e: Exception) { /* best effort */ }
        s.cancel()
        tgif?.let { it.off(); it.disconnect(); it.close() }; tgif = null
        for (k in sockets) try { k.close() } catch (e: Exception) { }
        sockets.clear()
        listen.clear()
        db.setMeta("last_alive", System.currentTimeMillis())
    }

    private fun log(tag: String, e: Exception) = android.util.Log.w("collector", "[$tag] ${e.message}")
    private fun newSocket(): DatagramSocket = DatagramSocket().also { synchronized(sockets) { sockets.add(it) } }
    private fun receiveLoop(sock: DatagramSocket, onPacket: (DatagramPacket, ByteArray) -> Unit) = thread(isDaemon = true) {
        val buf = ByteArray(65535)
        while (!sock.isClosed) {
            try {
                val p = DatagramPacket(buf, buf.size)
                sock.receive(p)
                onPacket(p, p.data.copyOf(p.length))
            } catch (e: Exception) { if (sock.isClosed) break }
        }
    }

    // ---- D-STAR XLX: UDP JSON monitor on port 10001 -----------------------------------------
    private fun tag(s: String, t: String) = Regex("<$t>([\\s\\S]*?)</$t>").find(s)?.groupValues?.get(1)?.trim() ?: ""
    private fun unesc(s: String) = s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace(Regex("&#0?39;"), "'")

    private fun loadXlxList() {
        try {
            val xml = Http.get(XLX_LIST_URL, 20_000)
            var n = 0
            for (block in xml.split("<reflector>").drop(1)) {
                val name = tag(block, "name"); val ip = tag(block, "lastip")
                if (!Regex("^XLX\\d+$").matches(name) || ip.isEmpty()) continue
                val num = name.substring(3)
                if (name in optOut || "XRF$num" in optOut || "DCS$num" in optOut || "REF$num" in optOut) { optOutIps.add(ip); continue }
                val r = xlx.getOrPut(name) { XlxRef(name, ip) }
                r.country = unesc(tag(block, "country")); r.dashboard = tag(block, "dashboardurl"); r.comment = unesc(tag(block, "comment"))
                xlxByIp[ip] = r; n++
            }
            android.util.Log.i("collector", "[list] $n reflectors")
        } catch (e: Exception) { log("list", e) }
    }

    private fun handleStations(r: XlxRef, stations: org.json.JSONArray) {
        val now = System.currentTimeMillis()
        val cur = HashSet<String>(); val fresh = ArrayList<JSONObject>()
        for (i in 0 until stations.length()) {
            val s = stations.optJSONObject(i) ?: continue
            val key = "${s.optString("callsign")}|${s.optString("node")}|${s.optString("module")}|${s.optString("time")}"
            cur.add(key)
            if (r.seen != null && key !in r.seen!!) fresh.add(s)
        }
        r.seen = cur // first snapshot is only a baseline
        if (fresh.isNotEmpty()) r.lastTx = now
        for (s in fresh) db.event(now, r.name, s.optString("module", "?").ifEmpty { "?" }, s.optString("callsign", "?").trim().ifEmpty { "?" }, "dstar")
    }

    private suspend fun runXlx() = coroutineScope {
        val sock = newSocket()
        receiveLoop(sock) { p, data ->
            val r = xlxByIp[p.address.hostAddress ?: ""]
            if (r != null) try {
                val j = JSONObject(String(data))
                r.lastReply = System.currentTimeMillis()
                j.optJSONArray("nodes")?.let { r.nodes = it.length() }
                j.optJSONArray("stations")?.let { handleStations(r, it) }
            } catch (e: Exception) { /* not JSON */ }
        }
        loadXlxList()
        launch { try { runDplus() } catch (e: CancellationException) { throw e } catch (e: Exception) { log("dplus", e) } }
        val dash = WebDash(files, { optOutIps }) { ref, row -> db.event(System.currentTimeMillis(), webName(ref.mode, ref.id), row.module, row.call, ref.mode) }
        web = dash
        launch { try { dash.run() } catch (e: CancellationException) { throw e } catch (e: Exception) { log("web", e) } }
        var cycle = 0; var listAt = System.currentTimeMillis()
        val hello = "hello".toByteArray()
        while (true) {
            cycle++
            val now = System.currentTimeMillis()
            // Each reflector is asked only when due: every minute while it has traffic, every 5 minutes when idle.
            val list = xlx.values.filter { (it.lastReply > 0 || it.sent < 5 || cycle % 20 == 0) && now >= it.nextPoll } // retry silent ones rarely
            for (chunk in list.chunked(50)) {
                for (r in chunk) {
                    r.sent++
                    try { sock.send(DatagramPacket(hello, hello.size, r.addr, 10001)) } catch (e: Exception) { }
                    r.nextPoll = now + (if (now - r.lastTx < 15 * 60_000) POLL_ACTIVE_MS else POLL_IDLE_MS) - 5_000 + (Math.random() * 3_000).toLong()
                }
                delay(150)
            }
            delay(POLL_MS)
            if (System.currentTimeMillis() - listAt > 6 * 3600_000L) { loadXlxList(); listAt = System.currentTimeMillis() }
        }
    }

    // ---- DMR: TGIF live last-heard (anonymous socket, same as their public web page) -----------
    private fun JSONObject.str(k: String): String { val v = opt(k); return if (v == null || v == JSONObject.NULL) "" else v.toString() }

    private fun onTgif(d: JSONObject) {
        val tg = d.str("talkgroup")
        if (tg.isEmpty() || tg == "0") return
        val now = System.currentTimeMillis()
        tgifLast = now
        val sid = d.str("streamid").ifEmpty { "$tg|${d.str("timestamp")}|${d.str("radio_id")}" }
        if (seenStreams.putIfAbsent(sid, now) != null) return
        val call = d.str("callsign").trim().ifEmpty { if (d.str("radio_id").isNotEmpty()) "ID" + d.str("radio_id") else d.str("station_key").ifEmpty { "?" } }
        db.event(now, "TG$tg", "", call, "dmr")
        val name = d.str("talkgroup_name").trim()
        val tgn = tg.toLongOrNull()
        if (name.isNotEmpty() && tgn != null && tgNames[tgn] != name) { tgNames[tgn] = name; db.setTgName(tgn, name) }
    }

    private suspend fun runTgif() = coroutineScope {
        tgifLast = System.currentTimeMillis()
        val s = IO.socket("https://tgif.network", IO.Options().apply { transports = arrayOf("websocket"); reconnection = true })
        tgif = s
        s.on(Socket.EVENT_CONNECT) { android.util.Log.i("collector", "[tgif] connected"); s.emit("handshake", "") }
        s.on("lastheard") { a -> (a.firstOrNull() as? JSONObject)?.let { try { onTgif(it) } catch (e: Exception) { log("tgif", e) } } }
        s.on(Socket.EVENT_CONNECT_ERROR) { a -> android.util.Log.w("collector", "[tgif] ${a.firstOrNull()}") }
        s.connect()
        while (true) { // watchdog: reconnect if the feed goes quiet
            delay(60_000)
            val cut = System.currentTimeMillis() - 15 * 60_000
            seenStreams.entries.removeIf { it.value < cut }
            if (System.currentTimeMillis() - tgifLast > 180_000) { android.util.Log.w("collector", "[tgif] feed quiet, reconnecting"); tgifLast = System.currentTimeMillis(); s.disconnect(); s.connect() }
        }
    }

    // ---- YSF: host list (Pi-Star mirror of DVRef data) + UDP status polling ----------------------
    // YSF reflectors answer a "YSFS" status query with their connected-user count. They don't publish who is
    // talking, so we track users over time instead.
    private suspend fun loadYsf() {
        val cache = File(files, "YSFHosts.txt")
        var text: String
        try {
            text = Http.get(YSF_URL, 30_000)
            if (!Regex("^\\d+;", RegexOption.MULTILINE).containsMatchIn(text)) throw Exception("unexpected content")
            cache.writeText(text)
        } catch (e: Exception) {
            android.util.Log.w("collector", "[ysf] list download failed: ${e.message} - using cached copy if any")
            text = try { cache.readText() } catch (e2: Exception) { return }
        }
        class Row(val id: String, val name: String, val desc: String, val host: String, val port: Int)
        val rows = text.lines().filter { it.isNotEmpty() && !it.startsWith("#") }.mapNotNull { l ->
            val p = l.split(";")
            val port = p.getOrNull(4)?.trim()?.toIntOrNull() ?: 0
            if (p.size > 3 && p[0].isNotEmpty() && p[3].isNotBlank() && port != 0) Row(p[0], p[1].trim().ifEmpty { p[0] }, p.getOrElse(2) { "" }.trim(), p[3].trim(), port) else null
        }
        val ips = ConcurrentHashMap<String, InetAddress>()
        pool(rows.map { it.host }.distinct(), 40) { h ->
            try { ips[h] = InetAddress.getAllByName(h).first { it is Inet4Address } } catch (e: Exception) { /* unresolvable: skip */ }
        }
        ysfByAddr.clear()
        for (row in rows) {
            val addr = ips[row.host] ?: ysfRefs[row.id]?.addr ?: continue
            val r = ysfRefs.getOrPut(row.id) { YsfRef(row.id) }
            r.name = row.name; r.desc = row.desc; r.host = row.host; r.port = row.port; r.addr = addr
            ysfByAddr["${addr.hostAddress}:${row.port}"] = r
        }
        android.util.Log.i("collector", "[ysf] ${ysfRefs.size} reflectors")
    }

    private val pad10 = { s: String -> s.padEnd(10, ' ').take(10).toByteArray(Charsets.ISO_8859_1) }
    private fun sendTag(t: String, L: YsfListen) {
        val b = t.toByteArray(Charsets.ISO_8859_1) + pad10(listenCall)
        try { listenSock.send(DatagramPacket(b, b.size, L.ref.addr, L.ref.port)) } catch (e: Exception) { }
    }
    private fun unlinkAll() { if (::listenSock.isInitialized && listenCall.isNotEmpty()) for (L in listen.values) sendTag("YSFU", L) }

    private fun finishStream(L: YsfListen, key: String) {
        val s = L.streams.remove(key) ?: return
        val dur = s.last - s.start + 90 // a frame is ~90 ms
        if (dur < 300) return // ignore stray single frames
        db.event(s.start, L.ref.id, "", s.src, "ysf", dur)
    }

    private fun onListenPacket(p: DatagramPacket, b: ByteArray) {
        val ref = ysfByAddr["${p.address.hostAddress}:${p.port}"]; val L = ref?.let { listen[it.id] }
        if (L == null || b.size < 4) return
        val t = String(b, 0, 4, Charsets.ISO_8859_1)
        if (t == "YSFP") { L.lastReply = System.currentTimeMillis(); return }
        if (t != "YSFD" || b.size < 35) return
        L.lastReply = System.currentTimeMillis()
        val clean = { x: Int -> String(b, x, 10, Charsets.ISO_8859_1).filter { it.code in 0x21..0x7e }.trim().ifEmpty { "?" } }
        val gw = clean(4); val src = clean(14); val end = b[34].toInt() and 1; val key = "$gw|$src"; val now = System.currentTimeMillis()
        synchronized(L) {
            var s = L.streams[key]
            if (s != null && now - s.last > 3000) { finishStream(L, key); s = null }
            if (s == null) { s = Stream(now, now, src); L.streams[key] = s }
            s.last = now
            if (end != 0) finishStream(L, key)
        }
    }

    private fun selectListeners() {
        if (listenCall.isEmpty() || listenTop == 0) return
        val rows = ArrayList<Pair<String, Double>>()
        db.query("SELECT ref, AVG(users) a FROM ysf_samples WHERE ts >= ? GROUP BY ref ORDER BY a DESC LIMIT ?", System.currentTimeMillis() - 30 * 60_000, listenTop * 2) { rows.add(it.getString(0) to it.getDouble(1)) }
        val want = rows.filter { it.second >= 1 && ysfRefs.containsKey(it.first) }.take(listenTop).map { it.first }.toSet()
        for ((id, L) in listen) if (id !in want) { sendTag("YSFU", L); listen.remove(id) }
        for (id in want) if (!listen.containsKey(id)) listen[id] = YsfListen(ysfRefs.getValue(id))
        android.util.Log.i("collector", "[ysf listen] watching ${listen.size} reflectors as $listenCall")
    }

    private suspend fun runYsf() = coroutineScope {
        val sock = newSocket()
        receiveLoop(sock) { p, b ->
            val r = ysfByAddr["${p.address.hostAddress}:${p.port}"]
            if (r != null && b.size >= 14 && String(b, 0, 4, Charsets.ISO_8859_1) == "YSFS") {
                val n = String(b, b.size - 3, 3, Charsets.ISO_8859_1).trim().toIntOrNull() // reply ends with a 3-digit user count
                if (n != null) { r.users = n; r.lastReply = System.currentTimeMillis(); ysfBuf.add(Triple(r.lastReply, r.id, n)) }
            }
        }
        listenSock = newSocket()
        receiveLoop(listenSock, ::onListenPacket)
        loadYsf()
        launch { while (true) { delay(24 * 3600_000L); loadYsf() } }
        launch { while (true) { delay(5_000); val rows = ArrayList<Triple<Long, String, Int>>(); while (true) rows.add(ysfBuf.poll() ?: break); if (rows.isNotEmpty()) db.ysfSamples(rows) } }
        if (listenCall.isNotEmpty() && listenTop > 0) {
            launch { delay(90_000); while (true) { selectListeners(); delay(15 * 60_000L) } } // wait for a couple of status polls to know who is busy
            launch {
                while (true) {
                    delay(5_000)
                    val now = System.currentTimeMillis()
                    for (L in listen.values) { if (L.lastReply != 0L && now - L.lastReply > 30_000) L.lastReply = 0; sendTag("YSFP", L) }
                }
            }
            launch { while (true) { delay(1_000); val now = System.currentTimeMillis(); for (L in listen.values) synchronized(L) { for ((k, s) in L.streams.toList()) if (now - s.last > 2000) finishStream(L, k) } } }
        } else android.util.Log.i("collector", "[ysf listen] disabled (set a callsign in Settings to enable)")
        val q = "YSFS".toByteArray(Charsets.ISO_8859_1)
        var cycle = 0
        while (true) { // Reflectors with users (or that we listen to) are checked every minute; empty ones every 5 minutes.
            cycle++
            val now = System.currentTimeMillis()
            val list = ysfRefs.values.filter { (it.lastReply > 0 || it.sent < 5 || cycle % 20 == 0) && now >= it.nextPoll }
            for (chunk in list.chunked(50)) {
                for (r in chunk) {
                    r.sent++
                    try { sock.send(DatagramPacket(q, q.size, r.addr, r.port)) } catch (e: Exception) { }
                    r.nextPoll = now + (if (r.users > 0 || listen.containsKey(r.id)) 60_000 else 300_000) - 5_000
                }
                delay(150)
            }
            delay(60_000)
        }
    }

    // ---- D-STAR DPlus (REF) reflectors, via their public DREFD web dashboards -------------------
    // REF reflectors have no status protocol we can query, but ~70 of the numbered ones publish a
    // "DPLUS Dashboard" with a Last Heard table. We fetch each once a minute and count new rows.
    private val rxDplusRow = Regex("<td[^>]*>\\s*<span[^>]*>([^<]*)</span>\\s*</td>\\s*<td[^>]*>\\s*<span[^>]*>[^<]*</span>\\s*</td>\\s*<td[^>]*>\\s*<span[^>]*>\\s*([A-Z])\\s*</span>\\s*</td>\\s*<td[^>]*>\\s*<span[^>]*>\\s*(\\d{4}/\\d\\d/\\d\\d \\d\\d:\\d\\d:\\d\\d)\\s*</span>")
    private class DpRow(val call: String, val module: String, val time: String)

    private fun parseDplus(html: String): Triple<List<DpRow>, Int?, Int?> {
        val i = Regex("Last Heard", RegexOption.IGNORE_CASE).find(html)?.range?.first ?: -1
        val part = if (i >= 0) html.substring(i) else ""
        val rows = rxDplusRow.findAll(part).map { DpRow(it.groupValues[1].replace("&nbsp;", " ").trim(), it.groupValues[2], it.groupValues[3]) }.toList()
        val n = Regex("(\\d+)\\s+remote users?\\s*-\\s*(\\d+)\\s+gateways?", RegexOption.IGNORE_CASE).find(html)
        return Triple(rows, n?.groupValues?.get(1)?.toInt(), n?.groupValues?.get(2)?.toInt())
    }

    private fun applyDplus(found: List<Triple<String, String, String>>) {
        for ((name, ip, version) in found) if (name !in optOut && ip !in optOutIps) dplus.getOrPut(name) { DplusRef(name, ip, version) }.version = version
        android.util.Log.i("collector", "[dplus] ${dplus.size} dashboards")
    }

    private suspend fun discoverDplus() {
        try {
            val text = Http.get(DPLUS_LIST_URL, 30_000)
            val xlxIps = xlxByIp.keys + optOutIps // XLX hosts already covered, plus hosts that opted out
            val cands = text.lines().mapNotNull { l ->
                val p = l.trim().split(Regex("\\s+"))
                if (p.size >= 2 && Regex("^REF\\d{3}$").matches(p[0]) && Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(p[1]) && p[1] !in xlxIps) p[0] to p[1] else null
            }
            val found = java.util.Collections.synchronizedList(ArrayList<Triple<String, String, String>>())
            pool(cands, 20) { (name, ip) ->
                try {
                    val html = Http.get("http://$ip/", 6000)
                    if (Regex("DPLUS Dashboard|DREFD").containsMatchIn(html) && Regex("Last Heard", RegexOption.IGNORE_CASE).containsMatchIn(html) && parseDplus(html).first.isNotEmpty())
                        found.add(Triple(name, ip, Regex("DREFD version ([\\d.]+)").find(html)?.groupValues?.get(1) ?: ""))
                } catch (e: Exception) { /* no web server: not a dashboard host */ }
            }
            if (found.size < 10) throw Exception("only ${found.size} dashboards found, keeping the old list")
            val arr = org.json.JSONArray()
            found.forEach { arr.put(JSONObject().put("name", it.first).put("ip", it.second).put("version", it.third)) }
            File(files, "dplus_dashboards.json").writeText(JSONObject().put("ts", System.currentTimeMillis()).put("found", arr).toString())
            applyDplus(found.toList())
        } catch (e: Exception) { log("dplus", e) }
    }

    private fun handleDplus(d: DplusRef, rows: List<DpRow>) {
        if (rows.isEmpty()) return // empty/odd page: keep the previous snapshot so we don't re-count everything later
        val now = System.currentTimeMillis(); val cur = HashSet<String>(); val fresh = ArrayList<DpRow>()
        for (e in rows) { val key = "${e.call}|${e.module}|${e.time}"; cur.add(key); if (d.seen != null && key !in d.seen!!) fresh.add(e) } // first snapshot is only a baseline
        d.seen = cur
        for (e in fresh) db.event(now, d.name, e.module, e.call.ifEmpty { "?" }, "dstar")
    }

    private suspend fun pollDplus() {
        pool(dplus.values.toList(), 10) { d ->
            try {
                val p = parseDplus(Http.get("http://${d.ip}/", 8000))
                d.lastOk = System.currentTimeMillis()
                if (p.second != null) d.nodes = p.second!! + (p.third ?: 0)
                handleDplus(d, p.first)
            } catch (e: Exception) { /* unreachable this round */ }
        }
    }

    private suspend fun runDplus() = coroutineScope {
        var age = Long.MAX_VALUE
        try {
            val c = JSONObject(File(files, "dplus_dashboards.json").readText()); val a = c.getJSONArray("found")
            applyDplus((0 until a.length()).map { a.getJSONObject(it) }.map { Triple(it.getString("name"), it.getString("ip"), it.optString("version")) })
            age = System.currentTimeMillis() - c.getLong("ts")
        } catch (e: Exception) { /* no cache yet */ }
        launch { if (age > 7 * 86400_000L) discoverDplus(); while (true) { delay(7 * 86400_000L); discoverDplus() } }
        while (true) { pollDplus(); delay(60_000) }
    }
}

fun webName(mode: String, id: String) = if (mode == "m17") (if (id.startsWith("M17-")) id else "M17-$id") else "${mode.uppercase()} $id"
