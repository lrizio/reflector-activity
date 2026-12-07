package com.lrizio.reflectoractivity

import org.json.JSONArray
import org.json.JSONObject

// The JSON the page asks for (port of the /api routes in server.mjs).
class Api(private val c: Collector) {
    private val db get() = c.db
    private val modes = linkedMapOf(
        "dstar" to ("D-STAR" to "XLX reflectors"),
        "ysf" to ("YSF" to "Ranked by connected users (YSF reflectors don't publish talk activity)"),
        "dmr" to ("DMR" to "TGIF network talkgroups only (BrandMeister is not reachable)"),
        "p25" to ("P25" to "Reflectors with a public web dashboard"),
        "nxdn" to ("NXDN" to "Reflectors with a public web dashboard"),
        "m17" to ("M17" to "Reflectors with a public web dashboard"),
    )

    fun modes(): String {
        val o = JSONObject()
        for ((k, v) in modes) o.put(k, JSONObject().put("label", v.first).put("available", true).put("note", v.second))
        return o.toString()
    }

    private fun r1(x: Double) = Math.round(x * 10) / 10.0
    private fun arr(l: List<Number>) = JSONArray().also { a -> l.forEach { a.put(it) } }

    private class Acc(nb: Int) {
        var tx = 0; val calls = HashSet<String>(); val mods = HashMap<String, Pair<IntArray, HashSet<String>>>()
        val spark = IntArray(nb); var last = 0L
    }

    private fun item(name: String, country: String, comment: String, dashboard: String, nodes: Int?, a: Acc?, windowMin: Int, now: Long, nb: Int): JSONObject {
        val mods = a?.mods?.filter { it.key.isNotEmpty() }?.map { Triple(it.key, it.value.first[0], it.value.second.size) }?.sortedByDescending { it.second } ?: emptyList()
        return JSONObject()
            .put("name", name).put("country", country).put("dashboard", dashboard).put("comment", comment)
            .put("nodes", nodes ?: JSONObject.NULL)
            .put("tx", a?.tx ?: 0).put("stations", a?.calls?.size ?: 0)
            .put("perHalfHour", r1((a?.tx ?: 0) * 30.0 / windowMin))
            .put("lastHeardMsAgo", if (a != null && a.last > 0) now - a.last else JSONObject.NULL)
            .put("topModule", mods.firstOrNull()?.first ?: JSONObject.NULL)
            .put("modules", JSONArray().also { m -> mods.forEach { m.put(JSONObject().put("module", it.first).put("tx", it.second).put("stations", it.third)) } })
            .put("spark", arr((a?.spark ?: IntArray(nb)).toList()))
            .put("active", (a?.tx ?: 0) > 0)
    }

    private fun ranking(mode: String, windowMin: Int): List<JSONObject> {
        if (mode == "ysf") return ysfItems(windowMin)
        val now = System.currentTimeMillis(); val since = now - windowMin * 60_000L; val bucket = 5 * 60_000L; val nb = 12
        val acc = HashMap<String, Acc>()
        db.query("SELECT ts, ref, module, call FROM events WHERE mode = ? AND ts >= ?", mode, now - nb * bucket) {
            val ts = it.getLong(0); val ref = it.getString(1); val module = it.getString(2); val call = it.getString(3)
            val a = acc.getOrPut(ref) { Acc(nb) }
            val bi = nb - 1 - ((now - ts) / bucket).toInt()
            if (bi in 0 until nb) a.spark[bi]++
            if (ts > a.last) a.last = ts
            if (ts >= since) {
                a.tx++; a.calls.add(call)
                val m = a.mods.getOrPut(module) { intArrayOf(0) to HashSet() }
                m.first[0]++; m.second.add(call)
            }
        }
        if (mode == "dmr") {
            val names = HashMap<Long, String>()
            db.query("SELECT tg, name FROM tg_names") { names[it.getLong(0)] = it.getString(1) }
            return acc.map { (ref, a) ->
                val tg = ref.drop(2).toLongOrNull() ?: 0
                item(ref, "", names[tg] ?: "", "https://tgif.network/tgprofile.php?id=$tg", null, a, windowMin, now, nb)
            }
        }
        val items = ArrayList<JSONObject>()
        if (mode in WEB_MODES) {
            for (r in c.web?.state?.get(mode)?.refs?.values ?: emptyList()) if (r.lastOk > 0)
                items.add(item(webName(mode, r.id), if (mode == "m17") "" else "TG " + r.id, r.host, "http://${r.host}/", null, acc[webName(mode, r.id)], windowMin, now, nb))
        } else {
            for (r in c.xlx.values) if (r.lastReply > 0) items.add(item(r.name, r.country, r.comment, r.dashboard, r.nodes, acc[r.name], windowMin, now, nb) // XLX: only reflectors we can actually see
                .put("alias", "XRF${r.name.drop(3)} / DCS${r.name.drop(3)}")) // an XLX server also answers as XRF (DExtra) and DCS
            for (d in c.dplus.values) if (d.lastOk > 0) items.add(item(d.name, "DPlus", "DPlus reflector (DREFD ${d.version.ifEmpty { "?" }})", "http://${d.ip}/", d.nodes, acc[d.name], windowMin, now, nb))
        }
        return items
    }

    private fun ysfItems(windowMin: Int): List<JSONObject> {
        val now = System.currentTimeMillis(); val since = now - windowMin * 60_000L; val bucket = 5 * 60_000L; val nb = 12
        class Y { var sum = 0L; var n = 0; var peak = 0; val bs = DoubleArray(nb); val bn = IntArray(nb) }
        val acc = HashMap<String, Y>()
        db.query("SELECT ts, ref, users FROM ysf_samples WHERE ts >= ?", now - nb * bucket) {
            val ts = it.getLong(0); val users = it.getInt(2)
            val a = acc.getOrPut(it.getString(1)) { Y() }
            val bi = nb - 1 - ((now - ts) / bucket).toInt()
            if (bi in 0 until nb) { a.bs[bi] += users.toDouble(); a.bn[bi]++ }
            if (ts >= since) { a.sum += users; a.n++; if (users > a.peak) a.peak = users }
        }
        class H { var tx = 0; val calls = HashSet<String>(); var talkMs = 0L; var last = 0L }
        val heard = HashMap<String, H>() // listened reflectors: real transmissions in the window
        db.query("SELECT ref, call, dur, ts FROM events WHERE mode = 'ysf' AND ts >= ?", since) {
            val h = heard.getOrPut(it.getString(0)) { H() }
            h.tx++; h.calls.add(it.getString(1)); h.talkMs += it.getLong(2); if (it.getLong(3) > h.last) h.last = it.getLong(3)
        }
        val items = ArrayList<JSONObject>()
        for (r in c.ysfRefs.values) {
            if (r.lastReply == 0L) continue
            val a = acc[r.id]
            val watched = (c.listen[r.id]?.lastReply ?: 0L) > 0; val h = heard[r.id]
            val avg = if (a != null && a.n > 0) r1(a.sum.toDouble() / a.n) else r.users.toDouble()
            val peak = if (a != null && a.n > 0) a.peak else r.users
            val avgS = if (avg % 1.0 == 0.0) avg.toLong().toString() else avg.toString()
            items.add(JSONObject()
                .put("id", r.id).put("name", r.name).put("country", "#" + r.id).put("comment", r.desc).put("dashboard", "")
                .put("now", r.users).put("avg", avg).put("peak", peak).put("active", avg > 0)
                .put("lastHeardMsAgo", if (h != null) now - h.last else JSONObject.NULL)
                .put("topModule", JSONObject.NULL).put("modules", JSONArray()).put("tx", 0).put("nodes", JSONObject.NULL)
                .put("perHalfHour", if (watched) r1((h?.tx ?: 0) * 30.0 / windowMin) else JSONObject.NULL)
                .put("stations", if (watched) (h?.calls?.size ?: 0) else JSONObject.NULL)
                .put("spark", arr(if (a != null) a.bs.indices.map { if (a.bn[it] > 0) a.bs[it] / a.bn[it] else 0.0 } else List(nb) { 0 }))
                .put("detail", "${r.users} users now · avg $avgS, peak $peak over $windowMin min · ${r.host}:${r.port} · " +
                    if (watched) "listening: ${h?.tx ?: 0} transmissions, ${h?.calls?.size ?: 0} stations, ${Math.round((h?.talkMs ?: 0) / 6000.0) / 10.0} min of talk in $windowMin min"
                    else "not listened to (only the busiest reflectors are)"))
        }
        return items
    }

    fun reflectors(mode: String, windowArg: Int?): String {
        val windowMin = (windowArg ?: 30).coerceIn(5, 60)
        val since = db.getMeta(if (mode == "dstar") "collecting_since" else "collecting_since_$mode")?.toLongOrNull() ?: System.currentTimeMillis()
        val base = JSONObject().put("mode", mode).put("windowMin", windowMin).put("collectedMin", (System.currentTimeMillis() - since) / 60_000).put("now", System.currentTimeMillis())
        if (mode !in modes) return base.put("available", false).put("note", "Unknown mode").put("items", JSONArray()).toString()
        val items = ranking(mode, windowMin)
        val listening = c.listen.isNotEmpty()
        val summary = when {
            mode in WEB_MODES -> "Watching ${items.size} of ${c.web?.state?.get(mode)?.listed?.takeIf { it > 0 } ?: "…"} listed reflectors · only those with a readable public web dashboard"
            mode == "dmr" -> "${items.size} TGIF talkgroups heard in the last hour · TGIF only, not all of DMR"
            mode == "ysf" -> "${items.size} of ${c.ysfRefs.size} YSF reflectors responding · " +
                if (listening) "listening to the ${c.listen.values.count { it.lastReply > 0 }} busiest (by users) for real Tx counts; the rest show connected users only" else "ranked by connected users, not talk activity"
            else -> { val dp = c.dplus.values.count { it.lastOk > 0 }; "Watching ${items.size - dp} of ${c.xlx.size} XLX reflectors + $dp DPlus (REF) reflectors" }
        }
        fun col(key: String, label: String, hide: Boolean = false) = JSONObject().put("key", key).put("label", label).also { if (hide) it.put("hide", true) }
        val cols = when {
            mode == "ysf" -> if (listening) listOf(col("perHalfHour", "Tx/30m"), col("stations", "Stations"), col("avg", "Avg users"))
                else listOf(col("avg", "Avg users"), col("peak", "Peak"), col("now", "Now", true))
            else -> listOf(col("perHalfHour", "Tx/30m"), col("stations", "Stations")) + (if (mode in WEB_MODES) emptyList() else listOf(col("nodes", "Linked", true)))
        }
        if (mode != "ysf") items.forEach { it.put("active", it.optInt("tx") > 0) }
        return base.put("available", true).put("summary", summary).put("columns", JSONArray().also { a -> cols.forEach { a.put(it) } })
            .put("items", JSONArray().also { a -> items.forEach { a.put(it) } }).toString()
    }
}
