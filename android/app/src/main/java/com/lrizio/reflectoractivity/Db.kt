package com.lrizio.reflectoractivity

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class Db(ctx: Context) : SQLiteOpenHelper(ctx, "activity.db", null, 1) {
    override fun onCreate(d: SQLiteDatabase) {
        d.execSQL("CREATE TABLE events (ts INTEGER NOT NULL, ref TEXT NOT NULL, module TEXT NOT NULL, call TEXT NOT NULL, mode TEXT NOT NULL DEFAULT 'dstar', dur INTEGER NOT NULL DEFAULT 0)")
        d.execSQL("CREATE INDEX events_ts ON events(ts)")
        d.execSQL("CREATE INDEX events_mode_ts ON events(mode, ts)")
        d.execSQL("CREATE TABLE meta (k TEXT PRIMARY KEY, v TEXT)")
        d.execSQL("CREATE TABLE tg_names (tg INTEGER PRIMARY KEY, name TEXT)")
        d.execSQL("CREATE TABLE ysf_samples (ts INTEGER NOT NULL, ref TEXT NOT NULL, users INTEGER NOT NULL)")
        d.execSQL("CREATE INDEX ysf_ts ON ysf_samples(ts)")
    }
    override fun onUpgrade(d: SQLiteDatabase, o: Int, n: Int) {}

    fun event(ts: Long, ref: String, module: String, call: String, mode: String, dur: Long = 0) {
        try { writableDatabase.execSQL("INSERT INTO events (ts, ref, module, call, mode, dur) VALUES (?,?,?,?,?,?)", arrayOf<Any>(ts, ref, module, call, mode, dur)) }
        catch (e: Exception) { android.util.Log.w("db", "insert failed: ${e.message}") }
    }
    fun getMeta(k: String): String? = readableDatabase.rawQuery("SELECT v FROM meta WHERE k=?", arrayOf(k)).use { if (it.moveToFirst()) it.getString(0) else null }
    fun setMeta(k: String, v: Any) = writableDatabase.execSQL("INSERT OR REPLACE INTO meta (k, v) VALUES (?,?)", arrayOf<Any>(k, v.toString()))
    fun setTgName(tg: Long, name: String) = writableDatabase.execSQL("INSERT OR REPLACE INTO tg_names (tg, name) VALUES (?,?)", arrayOf<Any>(tg, name))
    fun ysfSamples(rows: List<Triple<Long, String, Int>>) {
        val d = writableDatabase
        d.beginTransaction()
        try { for (r in rows) d.execSQL("INSERT INTO ysf_samples (ts, ref, users) VALUES (?,?,?)", arrayOf<Any>(r.first, r.second, r.third)); d.setTransactionSuccessful() }
        catch (e: Exception) { android.util.Log.w("db", "ysf insert failed: ${e.message}") }
        finally { d.endTransaction() }
    }
    fun prune(keepMs: Long) {
        val cut = System.currentTimeMillis() - keepMs
        writableDatabase.execSQL("DELETE FROM events WHERE ts < ?", arrayOf<Any>(cut))
        writableDatabase.execSQL("DELETE FROM ysf_samples WHERE ts < ?", arrayOf<Any>(cut))
    }
    fun query(sql: String, vararg args: Any, row: (Cursor) -> Unit) {
        readableDatabase.rawQuery(sql, args.map { it.toString() }.toTypedArray()).use { while (it.moveToNext()) row(it) }
    }
}
