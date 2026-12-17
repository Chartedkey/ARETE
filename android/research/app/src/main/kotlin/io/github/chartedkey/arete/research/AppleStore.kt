package io.github.chartedkey.arete.research

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow

internal data class AppleReceipt(val digest: String, val summary: String, val parts: Map<AppleGroup, String>, val partial: Boolean)
internal fun ByteArray.b64(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(this)
internal fun sha256() = MessageDigest.getInstance("SHA-256")

/** Separate app-private database for one local Apple profile. No account names, routes or request bodies. */
internal class AppleStore(context: Context, name: String = "apple-v1.db") :
    SQLiteOpenHelper(context, name, null, 2) {
    val revision = MutableStateFlow(0L)
    init { setWriteAheadLoggingEnabled(true) }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE facts(slot TEXT, version TEXT, stable INTEGER, kind TEXT, metric TEXT,
            day TEXT, stamp TEXT, start TEXT, finish TEXT, origin TEXT, unit TEXT, qty REAL,
            detail TEXT, context TEXT, state INTEGER DEFAULT 1, PRIMARY KEY(slot,version))""")
        db.execSQL("CREATE INDEX by_day ON facts(day, metric, state)")
        db.execSQL("CREATE INDEX by_metric ON facts(metric, day)")
        db.execSQL("CREATE TABLE deliveries(kind TEXT PRIMARY KEY, message TEXT)")
        createJournal(db)
    }

    private fun createJournal(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE packets(feed TEXT, message TEXT)")
        db.execSQL("CREATE INDEX feed_history ON packets(feed)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion == 1 && newVersion == 2)
        createJournal(db)
    }

    fun packets(feed: AppleFeed) = readableDatabase.rawQuery(
        "SELECT message FROM packets WHERE feed=? ORDER BY rowid DESC LIMIT 8", arrayOf(feed.name)
    ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    private fun record(db: SQLiteDatabase, feed: AppleFeed, message: String) {
        db.execSQL("INSERT INTO packets VALUES(?,?)", arrayOf(feed.name, message))
        db.execSQL("""DELETE FROM packets WHERE feed=? AND rowid NOT IN
            (SELECT rowid FROM packets WHERE feed=? ORDER BY rowid DESC LIMIT 8)""", arrayOf(feed.name, feed.name))
    }

    fun events(day: String) = readableDatabase.rawQuery("""SELECT rowid,metric,start,finish,origin,detail,state
        FROM facts WHERE state<>0 AND day=? AND metric IN ('ecg','heartRateNotifications')
        ORDER BY start DESC LIMIT 100""", arrayOf(day)).use { c ->
        buildList {
            while (c.moveToNext()) add(HeartEvent(c.getLong(0), c.getString(1), c.getString(2),
                c.getString(3), c.getString(4), c.getString(5), c.getInt(6) == -1))
        }
    }

    fun details(event: HeartEvent): EventDetails = readableDatabase.rawQuery(
        "SELECT context FROM facts WHERE rowid=? AND metric=? AND state<>0",
        arrayOf(event.id.toString(), event.metric)
    ).use { c ->
        check(c.moveToFirst())
        cardiacDetails(event.metric, c.getString(0))
    }


    fun hasData() = readableDatabase.rawQuery("SELECT 1 FROM facts LIMIT 1", null).use { it.moveToFirst() }

    fun deliveries() = readableDatabase.rawQuery("SELECT message FROM deliveries ORDER BY kind", null).use {
        buildList { while (it.moveToNext()) add(it.getString(0)) }
    }

    /** A preview runs the exact same merge in a rolled-back transaction. Reopening the document
     * for confirmation also verifies its content digest before making any change visible. */
    fun ingest(input: InputStream, groups: Set<AppleGroup>, file: Boolean, expected: String? = null,
               route: AppleFeed? = null, valid: () -> Boolean = { true }): AppleReceipt =
        ingestWithProgress(input, groups, file, expected, route, {}, valid)

    @Synchronized
    fun ingestWithProgress(input: InputStream, groups: Set<AppleGroup>, file: Boolean,
                           expected: String? = null, route: AppleFeed? = null,
                           progress: (String) -> Unit, valid: () -> Boolean): AppleReceipt {
        val preview = file && expected == null
        val started = now()
        val db = writableDatabase
        val digest = sha256()
        db.beginTransactionNonExclusive()
        try {
            db.execSQL("CREATE TEMP TABLE incoming AS SELECT * FROM facts LIMIT 0")
            val parser: AppleExport
            var denied = 0
            var saved = 0
            var repeats = 0
            db.compileStatement("INSERT INTO incoming VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,1)").use { insert ->
                val hash = sha256()
                fun key(vararg parts: String): String =
                    hash.digest(parts.joinToString("\u0000").toByteArray()).b64()
                parser = AppleExport { group, name, unit, row ->
                    if (group !in groups) denied++ else {
                        val stable = row.id.isNotEmpty()
                        val slot = if (stable) key(name, row.source, row.id)
                            else if (name in cardiacMetrics) key(name, row.source, row.start, row.end, row.detail)
                            else key(name, row.source, row.start, row.end, row.detail, row.context)
                        val version = key(row.date, row.start, row.end, unit, row.amount.toString(), row.detail, row.context)
                        insert.bindAllArgsAsStrings(arrayOf(slot, version, if (stable) "1" else "0", group.name, name,
                            row.date.take(10), row.date, row.start, row.end, row.source, unit, row.amount.toString(),
                            row.detail, row.context))
                        insert.execute()
                    }
                }
                val stream = DigestInputStream(input, digest)
                parser.progress = { count ->
                    check(valid())
                    progress("Получение · прочитано $count записей")
                }
                try {
                    parser.read(stream, file)
                } catch (e: AppleInput) {
                    throw e
                } catch (e: android.database.sqlite.SQLiteException) {
                    throw e
                } catch (e: AppleStorageFailure) {
                    throw e
                } catch (e: java.net.SocketTimeoutException) {
                    throw e
                } catch (_: Exception) {
                    check(valid())
                    throw AppleInput("${parser.position} · проверьте формат и целостность")
                }
            }
            if (route != null && (route !in parser.feeds || parser.populated.any { it != route } || !route.accepts(groups))) {
                throw AppleInput("Тип или разрешение · ${route.title} · проверьте адрес и выбранные категории")
            }
            progress("Сверка с архивом · получено ${parser.count}")
            val signature = digest.digest().b64()
            if (expected != null && signature != expected) throw AppleInput("Файл изменился · повторите проверку")
            db.execSQL("CREATE INDEX temp.batch ON incoming(slot,version)")
            // Keep old revisions, including stale replays. Ambiguous anonymous changes are
            // retained but excluded from sums. Never infer deletion from a missing packet.
            db.execSQL("""CREATE TEMP TABLE additions AS
                SELECT min(i.rowid) AS rid,i.slot,i.version,i.stable,i.kind,1 AS state FROM incoming i
                WHERE NOT EXISTS (SELECT 1 FROM facts f WHERE f.slot=i.slot AND f.version=i.version)
                GROUP BY i.slot,i.version""")
            db.execSQL("CREATE INDEX temp.next_slot ON additions(slot)")
            db.execSQL("""UPDATE additions SET state=CASE
                WHEN EXISTS (SELECT 1 FROM incoming i WHERE i.slot=additions.slot LIMIT 1 OFFSET 1) AND
                    (stable=0 OR EXISTS (SELECT 1 FROM incoming i WHERE i.slot=additions.slot AND i.version<>additions.version)) THEN -1
                WHEN EXISTS (SELECT 1 FROM facts f WHERE f.slot=additions.slot)
                THEN CASE WHEN stable=1 THEN 2 ELSE -1 END ELSE 1 END""")
            val parts = mutableMapOf<AppleGroup, String>()
            val received = now()
            db.rawQuery("""SELECT kind,min(day),max(day),count(*),
                group_concat(DISTINCT unit),group_concat(DISTINCT origin),max(stamp) FROM incoming GROUP BY kind""", null).use { c ->
                while (c.moveToNext()) {
                    val group = AppleGroup.valueOf(c.getString(0))
                    val counts = db.rawQuery("""SELECT count(*),total(state=1),total(state=2),total(state=-1)
                        FROM additions WHERE kind=?""", arrayOf(group.name)).use {
                        it.moveToFirst()
                        saved += it.getInt(0)
                        repeats += c.getInt(3) - it.getInt(0)
                        "Новых ${it.getInt(1)} · исправлений ${it.getInt(2)} · повторов ${c.getInt(3)-it.getInt(0)} · спорных ${it.getInt(3)}"
                    }
                    val label = "${group.label} · ${c.getString(1)} — ${c.getString(2)}\n$counts"
                    parts[group] = "$label\n${c.getString(4).take(180)} · ${c.getString(5).take(240)}"
                    if (!preview) {
                        val mode = if (file) "Файл" else "REST"
                        val message = "$label\n$mode · приём $started · запись $received\nПоследняя метка пакета · ${c.getString(6)}"
                        db.execSQL("INSERT OR REPLACE INTO deliveries VALUES(?,?)", arrayOf(group.name, message))
                    }
                }
            }
            val info = listOf(
                "Получено ${parser.count} · " + (if (preview) "к записи " else "записано ") + "$saved · повторов $repeats",
                "Вне выбора $denied · пропущено ${parser.skipped}", parser.warnings
            ).filter { it.isNotEmpty() }.joinToString("\n")
            if (!preview) {
                check(valid())
                progress("Запись в архив · $saved")
                db.execSQL("""UPDATE facts SET state=0 WHERE state=1 AND slot IN
                    (SELECT slot FROM additions WHERE state=2)""")
                db.execSQL("""UPDATE facts SET state=-1 WHERE state=1 AND slot IN
                    (SELECT slot FROM additions WHERE state=-1)""")
                // Keep one payload copy in staging, including large ECG traces.
                db.execSQL("UPDATE incoming SET state=-1 WHERE rowid IN (SELECT rid FROM additions WHERE state=-1)")
                db.execSQL("INSERT INTO facts SELECT * FROM incoming WHERE rowid IN (SELECT rid FROM additions)")
                if (!file) for (feed in (route?.let { setOf(it) } ?: parser.feeds)) {
                    if (!feed.accepts(groups)) continue
                    val summary = parts.filterKeys { it in feed.groups }.values.joinToString("\n") {
                        it.lines().take(2).joinToString("\n")
                    }.ifEmpty { "Нет выбранных записей в пакете" }
                    record(db, feed, "$received · $summary\nВесь запрос · $info")
                }
            }
            db.execSQL("DROP TABLE additions")
            db.execSQL("DROP TABLE incoming")
            check(valid())
            if (!preview) db.setTransactionSuccessful()
            return AppleReceipt(signature, info, parts, parser.skipped > 0)
        } finally {
            db.endTransaction()
            if (!preview) revision.value++
        }
    }

    fun history(first: String, last: String, workouts: Boolean): List<String> {
        val sql = if (workouts)
            """SELECT day,detail,start,finish,qty,origin,context FROM facts
               WHERE state=1 AND metric='workout' AND day BETWEEN ? AND ? ORDER BY start DESC LIMIT 100"""
        else """SELECT metric,unit,origin,count(*),min(qty),max(qty),state FROM facts
               WHERE state<>0 AND metric NOT IN ('ecg','heartRateNotifications') AND day BETWEEN ? AND ? GROUP BY metric,unit,origin,state ORDER BY metric LIMIT 200"""
        return readableDatabase.rawQuery(sql, arrayOf(first, last)).use { c ->
            buildList {
                while (c.moveToNext()) {
                    fun s(i: Int) = c.getString(i)
                    if (workouts) add("${s(1)} · ${s(5)}\n${s(2)} → ${s(3)}\n${c.getLong(4)/60} мин · ${s(6)}")
                    else add("${s(0)} · ${s(2)} · ${s(3)} зап.\n${s(4)} … ${s(5)} ${s(1)}" +
                        if (c.getInt(6) == -1) " · спорные, исключены" else "")
                }
            }
        }
    }

    private fun now() = LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd.MM HH:mm:ss"))
}
