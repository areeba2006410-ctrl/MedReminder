package com.example.medreminder

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter

enum class Status { TAKEN, DUE, SKIPPED, MISSED }

val ALL_DAYS: Set<Int> = (1..7).toSet() // 1 = Monday ... 7 = Sunday
val DAY_NAMES = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
const val LOW_STOCK = 5

fun formatTime(hour: Int, minute: Int): String {
    val h12 = if (hour % 12 == 0) 12 else hour % 12
    val amPm = if (hour < 12) "AM" else "PM"
    return "%d:%02d %s".format(h12, minute, amPm)
}

/** "2026-12-05" -> "Sat, 5 Dec" (the year is added when it is not the current year) */
fun shortDate(date: String): String {
    val d = LocalDate.parse(date)
    val pattern = if (d.year == LocalDate.now().year) "EEE, d MMM" else "EEE, d MMM yyyy"
    return d.format(DateTimeFormatter.ofPattern(pattern))
}

data class Dose(
    val id: Int,
    val name: String,
    val hour: Int,
    val minute: Int,
    val days: Set<Int> = ALL_DAYS,
    val stock: Int = -1, // -1 = stock not tracked
    val status: Status = Status.DUE,
    val group: Int = 0, // doses of the same medicine share a group (shared stock)
    val startDate: String = "", // "yyyy-MM-dd", empty = no start limit
    val endDate: String = "", // "yyyy-MM-dd", empty = ongoing
    val note: String = ""
) {
    val timeText: String get() = formatTime(hour, minute)

    val daysText: String
        get() = if (days.size == 7) "Every day"
        else days.sorted().joinToString(", ") { DAY_NAMES[it - 1] }

    val isLowStock: Boolean get() = stock in 0..LOW_STOCK

    /** True when the weekday matches and the date is inside the course. */
    fun isScheduledOn(date: LocalDate): Boolean {
        val d = date.toString()
        return date.dayOfWeek.value in days &&
                (startDate.isEmpty() || d >= startDate) &&
                (endDate.isEmpty() || d <= endDate)
    }

    val isCourseFinished: Boolean
        get() = endDate.isNotEmpty() && endDate < LocalDate.now().toString()

    /** Minutes since the dose time (negative before it). */
    fun minutesPastDue(now: LocalTime = LocalTime.now()): Int =
        now.hour * 60 + now.minute - (hour * 60 + minute)

    /** "Taken" works only from the dose time until TAKEN_WINDOW_MIN minutes later. */
    val isTakenWindowOpen: Boolean
        get() = status == Status.DUE &&
                isScheduledOn(LocalDate.now()) &&
                minutesPastDue() in 0 until TAKEN_WINDOW_MIN

    /** The time when the Taken window closes, for example "8:30 AM". */
    val takenUntilText: String
        get() {
            val end = hour * 60 + minute + TAKEN_WINDOW_MIN
            return formatTime((end / 60) % 24, end % 60)
        }

    /** Short text about the course, or empty for an ongoing medicine. */
    val courseText: String
        get() {
            val today = LocalDate.now().toString()
            return when {
                isCourseFinished -> "Course finished"
                startDate.isNotEmpty() && startDate > today ->
                    "Starts ${shortDate(startDate)}" +
                            (if (endDate.isNotEmpty()) " · ends ${shortDate(endDate)}" else "")
                endDate.isNotEmpty() -> "Course ends ${shortDate(endDate)}"
                else -> ""
            }
        }
}

/** Everything the Add / Edit screen collects for one medicine. */
data class MedicineInput(
    val name: String,
    val times: List<Pair<Int, Int>>,
    val days: Set<Int>,
    val stock: Int,
    val startDate: String,
    val endDate: String,
    val note: String
)

data class HistoryEntry(
    val date: String,
    val doseId: Int,
    val name: String,
    val hour: Int,
    val minute: Int,
    val status: Status,
    val photo: String = "" // path of the photo taken when the dose was marked Taken
) {
    val timeText: String get() = formatTime(hour, minute)
}

/**
 * Data is stored in a SQLite database (medreminder.db):
 *   table doses   - one row per dose time
 *   table history - one row per dose per day (taken / skipped / missed, and an optional photo)
 * Small settings (name, snooze, privacy switch) stay in SharedPreferences.
 */
object DoseStore {
    private const val PREFS = "med_prefs"
    private const val KEY_DATE = "date"
    private const val KEY_NAME = "user_name"
    private const val KEY_SNOOZE = "snooze_minutes"

    // Old storage keys, only used once to move existing data into the database
    private const val OLD_DOSES = "doses"
    private const val OLD_HISTORY = "history"
    private const val OLD_NEXT_ID = "next_id"

    private fun prefs(c: Context) =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /* ------------------------------ database ------------------------------ */

    private class DbHelper(private val ctx: Context) :
        SQLiteOpenHelper(ctx, "medreminder.db", null, 3) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE doses (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    hour INTEGER NOT NULL,
                    minute INTEGER NOT NULL,
                    days TEXT NOT NULL,
                    stock INTEGER NOT NULL DEFAULT -1,
                    status TEXT NOT NULL,
                    grp INTEGER NOT NULL DEFAULT 0,
                    start_date TEXT NOT NULL DEFAULT '',
                    end_date TEXT NOT NULL DEFAULT '',
                    note TEXT NOT NULL DEFAULT ''
                )"""
            )
            db.execSQL(
                """CREATE TABLE history (
                    date TEXT NOT NULL,
                    dose_id INTEGER NOT NULL,
                    name TEXT NOT NULL,
                    hour INTEGER NOT NULL,
                    minute INTEGER NOT NULL,
                    status TEXT NOT NULL,
                    photo TEXT NOT NULL DEFAULT '',
                    PRIMARY KEY (date, dose_id)
                )"""
            )
            migrateFromPrefs(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                // Version 2: course dates and notes (old medicines stay "ongoing")
                db.execSQL("ALTER TABLE doses ADD COLUMN start_date TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE doses ADD COLUMN end_date TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE doses ADD COLUMN note TEXT NOT NULL DEFAULT ''")
            }
            if (oldVersion < 3) {
                // Version 3: photo taken when a dose is marked Taken
                db.execSQL("ALTER TABLE history ADD COLUMN photo TEXT NOT NULL DEFAULT ''")
            }
        }

        /** Moves data saved by the earliest versions of the app into the database. */
        private fun migrateFromPrefs(db: SQLiteDatabase) {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            try {
                var maxId = 0

                p.getString(OLD_DOSES, null)?.let { json ->
                    val arr = JSONArray(json)
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val id = o.getInt("id")
                        val days = o.optJSONArray("days")
                            ?.let { a -> (0 until a.length()).map { a.getInt(it) }.toSet() }
                            ?: ALL_DAYS
                        val d = Dose(
                            id = id,
                            name = o.getString("name"),
                            hour = o.getInt("hour"),
                            minute = o.getInt("minute"),
                            days = days,
                            stock = o.optInt("stock", -1),
                            status = Status.valueOf(o.getString("status")),
                            group = o.optInt("group", id)
                        )
                        val v = doseValues(d)
                        v.put("id", id)
                        db.insert("doses", null, v)
                        if (id > maxId) maxId = id
                    }
                }

                p.getString(OLD_HISTORY, null)?.let { json ->
                    val arr = JSONArray(json)
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        insertHistory(
                            db,
                            HistoryEntry(
                                o.getString("date"), o.getInt("doseId"), o.getString("name"),
                                o.getInt("hour"), o.getInt("minute"),
                                Status.valueOf(o.getString("status"))
                            )
                        )
                    }
                }

                // Make sure ids of deleted medicines are never reused
                val nextId = p.getInt(OLD_NEXT_ID, 0)
                if (nextId > maxId) {
                    val v = doseValues(Dose(nextId, "x", 0, 0))
                    v.put("id", nextId)
                    db.insert("doses", null, v)
                    db.delete("doses", "id = ?", arrayOf(nextId.toString()))
                }

                p.edit().remove(OLD_DOSES).remove(OLD_HISTORY).remove(OLD_NEXT_ID).apply()
            } catch (e: Exception) {
                // If the old data cannot be read, start with an empty database
            }
        }
    }

    @Volatile
    private var helper: DbHelper? = null

    private fun db(c: Context): SQLiteDatabase {
        val h = helper ?: synchronized(this) {
            helper ?: DbHelper(c.applicationContext).also { helper = it }
        }
        return h.writableDatabase
    }

    private fun doseValues(d: Dose) = ContentValues().apply {
        put("name", d.name)
        put("hour", d.hour)
        put("minute", d.minute)
        put("days", d.days.sorted().joinToString(","))
        put("stock", d.stock)
        put("status", d.status.name)
        put("grp", d.group)
        put("start_date", d.startDate)
        put("end_date", d.endDate)
        put("note", d.note)
    }

    private fun insertHistory(db: SQLiteDatabase, e: HistoryEntry) {
        val v = ContentValues().apply {
            put("date", e.date)
            put("dose_id", e.doseId)
            put("name", e.name)
            put("hour", e.hour)
            put("minute", e.minute)
            put("status", e.status.name)
            put("photo", e.photo)
        }
        // One row per dose per day: a newer status replaces the older one
        db.insertWithOnConflict("history", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /** Deletes the photo files of the history rows that match the condition. */
    private fun deletePhotoFiles(db: SQLiteDatabase, where: String?, args: Array<String>?) {
        db.query("history", arrayOf("photo"), where, args, null, null, null).use { cur ->
            while (cur.moveToNext()) {
                val path = cur.getString(0)
                if (!path.isNullOrEmpty()) File(path).delete()
            }
        }
    }

    private fun trimHistory(db: SQLiteDatabase) {
        val cutoff = LocalDate.now().minusDays(60).toString() // keep 60 days
        deletePhotoFiles(db, "date < ?", arrayOf(cutoff))
        db.delete("history", "date < ?", arrayOf(cutoff))
    }

    private fun readDoses(db: SQLiteDatabase): List<Dose> {
        val out = mutableListOf<Dose>()
        db.query("doses", null, null, null, null, null, "id ASC").use { cur ->
            val iId = cur.getColumnIndexOrThrow("id")
            val iName = cur.getColumnIndexOrThrow("name")
            val iHour = cur.getColumnIndexOrThrow("hour")
            val iMinute = cur.getColumnIndexOrThrow("minute")
            val iDays = cur.getColumnIndexOrThrow("days")
            val iStock = cur.getColumnIndexOrThrow("stock")
            val iStatus = cur.getColumnIndexOrThrow("status")
            val iGroup = cur.getColumnIndexOrThrow("grp")
            val iStart = cur.getColumnIndexOrThrow("start_date")
            val iEnd = cur.getColumnIndexOrThrow("end_date")
            val iNote = cur.getColumnIndexOrThrow("note")
            while (cur.moveToNext()) {
                out += Dose(
                    id = cur.getInt(iId),
                    name = cur.getString(iName),
                    hour = cur.getInt(iHour),
                    minute = cur.getInt(iMinute),
                    days = cur.getString(iDays).split(",")
                        .filter { it.isNotBlank() }.map { it.toInt() }.toSet(),
                    stock = cur.getInt(iStock),
                    status = Status.valueOf(cur.getString(iStatus)),
                    group = cur.getInt(iGroup),
                    startDate = cur.getString(iStart),
                    endDate = cur.getString(iEnd),
                    note = cur.getString(iNote)
                )
            }
        }
        return out
    }

    /**
     * A dose whose Taken window has already closed today starts tomorrow instead,
     * so it is not counted as "missed" the moment it is added.
     */
    private fun effectiveStart(startDate: String, hour: Int, minute: Int): String {
        val today = LocalDate.now()
        val nowMinutes = LocalTime.now().let { it.hour * 60 + it.minute }
        val windowClosed = nowMinutes - (hour * 60 + minute) >= TAKEN_WINDOW_MIN
        val startsTodayOrEarlier = startDate.isEmpty() || startDate <= today.toString()
        return if (startsTodayOrEarlier && windowClosed) today.plusDays(1).toString()
        else startDate
    }

    /**
     * New day: doses still pending from yesterday are written to history as missed,
     * then every dose goes back to "due".
     */
    private fun ensureToday(c: Context) {
        val p = prefs(c)
        val today = LocalDate.now().toString()
        val saved = p.getString(KEY_DATE, null)

        if (saved == null) {
            p.edit().putString(KEY_DATE, today).apply()
            return
        }
        if (saved == today) return

        val savedDate = LocalDate.parse(saved)
        val db = db(c)
        val missed = readDoses(db)
            .filter { it.status == Status.DUE && it.isScheduledOn(savedDate) }

        db.beginTransaction()
        try {
            missed.forEach {
                insertHistory(
                    db, HistoryEntry(saved, it.id, it.name, it.hour, it.minute, Status.MISSED)
                )
            }
            db.execSQL("UPDATE doses SET status = 'DUE'")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        trimHistory(db)
        p.edit().putString(KEY_DATE, today).apply()

        // Tell the parent about the doses that were never taken yesterday
        missed.forEach { ParentReport.send(c, it, Status.MISSED, saved) }
    }

    /**
     * A dose that was not taken within TAKEN_WINDOW_MIN minutes becomes "missed".
     * The parent is told and a "Missed dose" notification is shown.
     */
    @Synchronized
    private fun expireMissedDoses(c: Context) {
        val db = db(c)
        val today = LocalDate.now()
        val nowMinutes = LocalTime.now().let { it.hour * 60 + it.minute }

        val late = readDoses(db).filter {
            it.status == Status.DUE &&
                    it.isScheduledOn(today) &&
                    nowMinutes - (it.hour * 60 + it.minute) >= TAKEN_WINDOW_MIN
        }
        if (late.isEmpty()) return

        db.beginTransaction()
        try {
            late.forEach {
                val v = ContentValues().apply { put("status", Status.MISSED.name) }
                db.update("doses", v, "id = ?", arrayOf(it.id.toString()))
                insertHistory(
                    db,
                    HistoryEntry(
                        today.toString(), it.id, it.name, it.hour, it.minute, Status.MISSED
                    )
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        late.forEach {
            ReminderScheduler.cancelFollowUps(c, it.id)
            val informed = ParentReport.send(c, it, Status.MISSED)
            Notifier.showMissed(c, it, informed)
        }
    }

    /* ------------------------------ doses ------------------------------ */

    fun load(c: Context): MutableList<Dose> {
        ensureToday(c)
        expireMissedDoses(c)
        return readDoses(db(c)).toMutableList()
    }

    fun find(c: Context, id: Int): Dose? = load(c).firstOrNull { it.id == id }

    /**
     * photo = path of a photo taken as proof (only used with Status.TAKEN).
     * Returns false when the answer is not allowed: the dose is no longer pending,
     * or "Taken" was pressed outside its 30 minute window.
     */
    fun setStatus(c: Context, id: Int, status: Status, photo: String = ""): Boolean {
        ensureToday(c)
        expireMissedDoses(c)
        val db = db(c)
        val dose = readDoses(db).firstOrNull { it.id == id } ?: return false

        if (dose.status != Status.DUE) return false
        if (status == Status.TAKEN && !dose.isTakenWindowOpen) return false

        // Taking a dose uses one tablet from the shared stock (only if stock is tracked)
        val usesTablet = status == Status.TAKEN && dose.stock > 0
        val newStock = if (usesTablet) dose.stock - 1 else dose.stock

        db.beginTransaction()
        try {
            val v = ContentValues().apply { put("status", status.name) }
            db.update("doses", v, "id = ?", arrayOf(id.toString()))

            if (usesTablet) {
                // Every dose of the same medicine shares one stock count
                db.execSQL(
                    "UPDATE doses SET stock = ? WHERE grp = ?",
                    arrayOf<Any>(newStock, dose.group)
                )
            }

            insertHistory(
                db,
                HistoryEntry(
                    LocalDate.now().toString(), id, dose.name, dose.hour, dose.minute,
                    status, photo
                )
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        trimHistory(db)

        // Tell the parent
        ParentReport.send(c, dose, status)

        if (usesTablet && newStock <= LOW_STOCK) {
            Notifier.showRefill(c, dose.copy(stock = newStock))
        }
        return true
    }

    fun add(c: Context, input: MedicineInput): List<Dose> {
        ensureToday(c)
        val db = db(c)
        val result = mutableListOf<Dose>()

        db.beginTransaction()
        try {
            var group = 0
            for ((h, m) in input.times) {
                val draft = Dose(
                    id = 0, name = input.name, hour = h, minute = m,
                    days = input.days, stock = input.stock, status = Status.DUE,
                    group = group,
                    startDate = effectiveStart(input.startDate, h, m),
                    endDate = input.endDate, note = input.note
                )
                val id = db.insertOrThrow("doses", null, doseValues(draft)).toInt()

                if (group == 0) {
                    // The first dose's id becomes the id of the whole medicine
                    group = id
                    db.execSQL(
                        "UPDATE doses SET grp = ? WHERE id = ?",
                        arrayOf<Any>(id, id)
                    )
                }
                result += draft.copy(id = id, group = group)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return result
    }

    /**
     * Changes a whole medicine (all its doses) at once.
     * Existing doses keep their id, status and history; extra doses are added or removed.
     * Returns the doses that now exist and the ids of doses that were removed.
     */
    fun updateGroup(
        c: Context,
        group: Int,
        input: MedicineInput
    ): Pair<List<Dose>, List<Int>> {
        ensureToday(c)
        val db = db(c)
        val existing = readDoses(db).filter { it.group == group }
            .sortedBy { it.hour * 60 + it.minute }
        if (existing.isEmpty()) return emptyList<Dose>() to emptyList()

        val sortedTimes = input.times.sortedBy { it.first * 60 + it.second }
        val result = mutableListOf<Dose>()
        val removed = existing.drop(sortedTimes.size).map { it.id }

        db.beginTransaction()
        try {
            sortedTimes.forEachIndexed { i, (h, m) ->
                if (i < existing.size) {
                    val old = existing[i]
                    // Only a dose that is still pending may be moved to tomorrow
                    val start =
                        if (old.status == Status.DUE) effectiveStart(input.startDate, h, m)
                        else input.startDate
                    val d = old.copy(
                        name = input.name, hour = h, minute = m, days = input.days,
                        stock = input.stock, startDate = start,
                        endDate = input.endDate, note = input.note
                    )
                    db.update("doses", doseValues(d), "id = ?", arrayOf(d.id.toString()))
                    result += d
                } else {
                    val draft = Dose(
                        id = 0, name = input.name, hour = h, minute = m,
                        days = input.days, stock = input.stock, status = Status.DUE,
                        group = group,
                        startDate = effectiveStart(input.startDate, h, m),
                        endDate = input.endDate, note = input.note
                    )
                    val id = db.insertOrThrow("doses", null, doseValues(draft)).toInt()
                    result += draft.copy(id = id)
                }
            }
            removed.forEach { db.delete("doses", "id = ?", arrayOf(it.toString())) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return result to removed
    }

    /** Deletes every dose of one medicine. Returns the deleted ids. */
    fun deleteGroup(c: Context, group: Int): List<Int> {
        ensureToday(c)
        val db = db(c)
        val ids = readDoses(db).filter { it.group == group }.map { it.id }
        db.delete("doses", "grp = ?", arrayOf(group.toString()))
        return ids
    }

    /* ----------------------------- history ----------------------------- */

    fun loadHistory(c: Context): List<HistoryEntry> {
        ensureToday(c)
        val out = mutableListOf<HistoryEntry>()
        db(c).query(
            "history", null, null, null, null, null,
            "date DESC, (hour * 60 + minute) ASC"
        ).use { cur ->
            val iDate = cur.getColumnIndexOrThrow("date")
            val iDose = cur.getColumnIndexOrThrow("dose_id")
            val iName = cur.getColumnIndexOrThrow("name")
            val iHour = cur.getColumnIndexOrThrow("hour")
            val iMinute = cur.getColumnIndexOrThrow("minute")
            val iStatus = cur.getColumnIndexOrThrow("status")
            val iPhoto = cur.getColumnIndexOrThrow("photo")
            while (cur.moveToNext()) {
                out += HistoryEntry(
                    date = cur.getString(iDate),
                    doseId = cur.getInt(iDose),
                    name = cur.getString(iName),
                    hour = cur.getInt(iHour),
                    minute = cur.getInt(iMinute),
                    status = Status.valueOf(cur.getString(iStatus)),
                    photo = cur.getString(iPhoto)
                )
            }
        }
        return out
    }

    /** Deletes all saved history and its photos. Medicines and stock are not touched. */
    fun clearHistory(c: Context) {
        val db = db(c)
        deletePhotoFiles(db, null, null)
        db.delete("history", null, null)
    }

    /* ----------------------------- settings ---------------------------- */

    fun getName(c: Context): String = prefs(c).getString(KEY_NAME, "") ?: ""
    fun setName(c: Context, name: String) {
        prefs(c).edit().putString(KEY_NAME, name).apply()
    }

    /** Snooze is never longer than 15 minutes, so it stays inside the Taken window. */
    fun getSnooze(c: Context): Int = prefs(c).getInt(KEY_SNOOZE, 10).coerceAtMost(15)
    fun setSnooze(c: Context, minutes: Int) {
        prefs(c).edit().putInt(KEY_SNOOZE, minutes).apply()
    }
}