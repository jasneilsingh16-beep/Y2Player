package com.schulzcode.y2player.gurbani

import android.database.sqlite.SQLiteDatabase
import com.schulzcode.y2player.core.state.ShabadIndex
import java.io.File
import java.util.Locale

/** Reads what [ShabadIndex] needs from the Gurbani file on the card; null when there is none. */
object ShabadIndexLoader {
    fun load(file: File): ShabadIndex? {
        if (!file.isFile) return null
        return runCatching {
            SQLiteDatabase.openDatabase(
                file.absolutePath, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            ).use { db ->
                val overrides = runCatching {
                    GurbaniText.parseOverrides(File(file.parentFile, "overrides.tsv").readText(Charsets.UTF_8))
                }.getOrDefault(emptyMap())
                val shabads = HashMap<String, Int>()
                val banis = HashSet<String>()
                db.rawQuery("SELECT t.path, t.kind, l.shabad FROM tracks t LEFT JOIN lines l ON l.seq = t.focus_seq", null).use {
                    while (it.moveToNext()) {
                        val path = it.getString(0).orEmpty().trimStart('/').lowercase(Locale.ROOT)
                        when (it.getString(1)) {
                            "bani" -> banis += path
                            // A listener's "no shabad" or "another shabad" outranks the guess.
                            "shabad" -> if (!it.isNull(2) && overrides[path].let { o -> o == null || o == GurbaniText.BACK_TO_GUESS }) {
                                shabads[path] = it.getInt(2)
                            }
                        }
                    }
                }
                // Banis written out as sung (Asa Di Vaar with its chhants, Rehras, Jaap): not a shabad to compare.
                runCatching {
                    db.rawQuery("SELECT path FROM track_banis", null).use {
                        while (it.moveToNext()) it.getString(0).orEmpty().trimStart('/').lowercase(Locale.ROOT).let { path ->
                            banis += path
                            shabads.remove(path)
                        }
                    }
                }
                overrides.forEach { (path, lineId) ->
                    if (lineId.length > 1) db.rawQuery("SELECT shabad FROM lines WHERE id = ?", arrayOf(lineId)).use {
                        if (it.moveToFirst() && !it.isNull(0)) shabads[path] = it.getInt(0)
                    }
                }
                val wanted = shabads.values.toHashSet()
                val letters = HashMap<Int, StringBuilder>()
                db.rawQuery("SELECT shabad, gurmukhi FROM lines WHERE kind IN ('T', 'R')", null).use {
                    while (it.moveToNext()) {
                        val shabad = it.getInt(0)
                        if (shabad in wanted) letters.getOrPut(shabad) { StringBuilder("|") }
                            .append(ShabadIndex.lineLetters(it.getString(1).orEmpty())).append('|')
                    }
                }
                ShabadIndex(shabads, letters.mapValues { it.value.toString() }, banis)
            }
        }.getOrNull()
    }
}
