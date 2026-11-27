// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.data.outgoing

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.patmanak.proton.andcalendarbridge.sync.*
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Volatile permission to retain one preparation, bound to the helper and its durable epoch. */
class LocalCreateSubmissionPermit internal constructor(private val owner: Any,
    private val reservation: LocalCreateSubmissionReservation, private val preparationEpoch: Long) {
    private val consumed = AtomicBoolean()
    internal fun consume(owner: Any, reservation: LocalCreateSubmissionReservation): Long {
        check(this.owner === owner && this.reservation == reservation) { "Foreign local submission permit" }
        check(consumed.compareAndSet(false, true)) { "Local submission permit is consumed" }
        return preparationEpoch
    }
    override fun toString() = "LocalCreateSubmissionPermit(REDACTED)"
}

/** Backup-excluded local capture journal, separate from remote dispatch and the import database.
 * The initial capture reservation consumes the right to attempt a Provider stamp. Retrying
 * submission preparation requires the original intent and a durable link with no sealed payload.
 */
class LocalCreateStore(context: Context, name: String = "calendar-local-create-v1.db") :
    SQLiteOpenHelper(context, name, null, 5) {
    private val lock = Mutex()
    private val submissionPermitOwner = Any()
    @Volatile var admitCapture: (CalendarScope) -> Boolean = { true }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        db.execSQL("PRAGMA synchronous=FULL")
    }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE local_creates (
                account TEXT NOT NULL, calendar TEXT NOT NULL,
                generation INTEGER NOT NULL CHECK(generation >= 0),
                local_event TEXT NOT NULL, mutation TEXT NOT NULL,
                adapter TEXT NOT NULL, version INTEGER NOT NULL CHECK(version > 0),
                created_at TEXT NOT NULL, marker_protocol INTEGER NOT NULL CHECK(marker_protocol=1),
                content TEXT, occurrence_capture TEXT, occurrence_slot TEXT,
                prep_adapter TEXT, prep_version INTEGER, prep_payload TEXT,
                PRIMARY KEY(account, calendar, generation, local_event),
                UNIQUE(account, calendar, generation, mutation),
                CHECK ((prep_adapter IS NULL AND prep_version IS NULL AND prep_payload IS NULL)
                    OR (prep_adapter IS NOT NULL AND prep_version IS NOT NULL AND prep_payload IS NOT NULL AND prep_version > 0))
            )
        """.trimIndent())
        createSubmissions(db)
        occurrenceIndex(db)
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion in 1..4 && newVersion == 5) { "Explicit local create journal migration required" }
        if (oldVersion == 1) {
            db.execSQL("ALTER TABLE local_creates ADD COLUMN prep_adapter TEXT")
            db.execSQL("ALTER TABLE local_creates ADD COLUMN prep_version INTEGER")
            db.execSQL("""ALTER TABLE local_creates ADD COLUMN prep_payload TEXT CHECK (
                (prep_adapter IS NULL AND prep_version IS NULL AND prep_payload IS NULL)
                OR (prep_adapter IS NOT NULL AND prep_version IS NOT NULL AND prep_payload IS NOT NULL AND prep_version > 0))""".trimIndent())
        }
        if (oldVersion < 3) createSubmissions(db)
        else db.execSQL("ALTER TABLE local_create_submissions ADD COLUMN $PREPARATION_EPOCH_COLUMN")
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE local_creates ADD COLUMN occurrence_capture TEXT")
            db.execSQL("ALTER TABLE local_creates ADD COLUMN occurrence_slot TEXT")
            occurrenceIndex(db)
        }
    }
    private fun occurrenceIndex(db: SQLiteDatabase) = db.execSQL("CREATE UNIQUE INDEX local_occurrence_slot ON local_creates(account,calendar,generation,occurrence_slot)")
    private fun createSubmissions(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE local_create_submissions (
                account TEXT NOT NULL, calendar TEXT NOT NULL,
                generation INTEGER NOT NULL CHECK(generation >= 0), local_event TEXT NOT NULL,
                attempt TEXT NOT NULL, adapter TEXT NOT NULL, version INTEGER NOT NULL CHECK(version > 0),
                captured_content TEXT NOT NULL, payload TEXT CHECK(payload IS NULL OR length(trim(payload)) > 0),
                $PREPARATION_EPOCH_COLUMN,
                PRIMARY KEY(account, calendar, generation, local_event),
                UNIQUE(account, calendar, generation, attempt),
                FOREIGN KEY(account, calendar, generation, local_event)
                    REFERENCES local_creates(account, calendar, generation, local_event)
            )
        """.trimIndent())
    }

    /** Returns true only for the first durable reservation. A lost return can never reopen it. */
    suspend fun reserve(reservation: LocalCreateReservation): Boolean = mutation(reservation.scope) { db -> reserve(db, reservation) }
    private fun reserve(db: SQLiteDatabase, reservation: LocalCreateReservation): Boolean {
        val existing = read(db, reservation.scope, reservation.localId)
        return if (existing != null) {
            check(existing.reservation == reservation) { "Local create reservation is immutable" }
            false
        } else {
            check(!submissionAttemptExists(db, reservation.scope, reservation.id.value) &&
                !submissionAttemptExists(db, reservation.scope, reservation.localId.value)) { "Local identity conflicts with a submission" }
            db.insertOrThrow("local_creates", null, ContentValues().apply {
                put("account", reservation.scope.account.value); put("calendar", reservation.scope.calendar.value)
                put("generation", reservation.scope.generation); put("local_event", reservation.localId.value)
                put("mutation", reservation.id.value); put("adapter", reservation.format.id); put("version", reservation.format.version)
                put("created_at", reservation.timestamp.toString()); put("marker_protocol", reservation.markerProtocol)
                putNull("content")
            })
            true
        }
    }

    /** Reserve before adapter IO. Only the first insertion grants a preparation permit here. */
    suspend fun reserveSubmission(value: LocalCreateSubmissionReservation): LocalCreateSubmissionPermit? =
        mutation(value.intent.reservation.scope) { db ->
            val intent = value.intent
            val reservation = intent.reservation
            val captured = checkNotNull(read(db, reservation.scope, reservation.localId)) { "Submission requires captured work" }
            check(captured.reservation == reservation && captured.content != null &&
                LocalCreateContentCodec.decodeIntent(captured.content, reservation) == intent) { "Submission requires exact captured content" }
            val existing = readSubmissionRow(db, reservation.scope, reservation.localId)
            if (existing != null) {
                check(existing.reservation == value) { "Local submission reservation is immutable" }
                null
            } else {
                db.query("local_creates", arrayOf("local_event"),
                    "account=? AND calendar=? AND generation=? AND (mutation=? OR local_event=?)",
                    arrayOf(reservation.scope.account.value, reservation.scope.calendar.value, reservation.scope.generation.toString(),
                        value.attempt.value, value.attempt.value), null, null, null).use {
                    check(it.count == 0) { "Submission attempt conflicts with captured identity" }
                }
                db.insertOrThrow("local_create_submissions", null, ContentValues().apply {
                    put("account", reservation.scope.account.value); put("calendar", reservation.scope.calendar.value)
                    put("generation", reservation.scope.generation); put("local_event", reservation.localId.value)
                    put("attempt", value.attempt.value); put("adapter", value.format.id); put("version", value.format.version)
                    put("captured_content", captured.content); putNull("payload")
                })
                LocalCreateSubmissionPermit(submissionPermitOwner, value, 0)
            }
        }

    /** Advance the preparation epoch of the exact link while it still has no sealed payload. */
    internal suspend fun resumeSubmissionPreparation(value: LocalCreateSubmissionReservation): LocalCreateSubmissionPermit? =
        mutation(value.intent.reservation.scope) { db ->
            val capture = value.intent.reservation
            val row = readSubmissionRow(db, capture.scope, capture.localId) ?: return@mutation null
            check(row.reservation == value) { "Local submission reservation is immutable" }
            if (row.payload != null) return@mutation null
            val nextEpoch = Math.incrementExact(row.preparationEpoch)
            val change = ContentValues().apply { put("preparation_epoch", nextEpoch) }
            check(updateSubmissionPreparation(db, row, row.preparationEpoch, change) == 1) { "Submission preparation changed" }
            LocalCreateSubmissionPermit(submissionPermitOwner, value, nextEpoch)
        }

    suspend fun readSubmissionReservation(scope: CalendarScope, localId: LocalEventId): LocalCreateSubmissionReservation? =
        guardedRead(scope) { db -> readSubmissionRow(db, scope, localId)?.reservation }

    suspend fun readSubmission(scope: CalendarScope, localId: LocalEventId): LocalCreateSubmission? =
        guardedRead(scope) { db -> readSubmissionRow(db, scope, localId)?.let { row ->
            row.payload?.let { LocalCreateSubmission(row.reservation, it) }
        } }

    /** The permit is consumed even if the transaction fails or is cancelled. */
    suspend fun retainSubmission(permit: LocalCreateSubmissionPermit, value: LocalCreateSubmission): LocalCreateSubmission {
        val preparationEpoch = permit.consume(submissionPermitOwner, value.reservation)
        return mutation(value.reservation.intent.reservation.scope) { db ->
            val capture = value.reservation.intent.reservation
            val row = checkNotNull(readSubmissionRow(db, capture.scope, capture.localId)) { "Submission reservation missing" }
            check(row.reservation == value.reservation) { "Submission reservation is immutable" }
            val change = ContentValues().apply { put("payload", value.protectedPayload) }
            check(updateSubmissionPreparation(db, row, preparationEpoch, change) == 1) { "Submission preparation changed" }
            value
        }
    }

    private fun updateSubmissionPreparation(db: SQLiteDatabase, row: LocalSubmissionRow, epoch: Long, change: ContentValues): Int {
        val reservation = row.reservation
        val capture = reservation.intent.reservation
        return db.update("local_create_submissions", change,
            "$IDENTITY AND attempt=? AND adapter=? AND version=? AND captured_content=? AND preparation_epoch=? AND payload IS NULL",
            identity(capture.scope, capture.localId) + arrayOf(reservation.attempt.value, reservation.format.id,
                reservation.format.version.toString(), row.capturedContent, epoch.toString()))
    }

    private data class LocalSubmissionRow(val reservation: LocalCreateSubmissionReservation, val capturedContent: String,
        val preparationEpoch: Long, val payload: String?) {
        override fun toString() = "LocalSubmissionRow(REDACTED)"
    }
    private fun readSubmissionRow(db: SQLiteDatabase, scope: CalendarScope, localId: LocalEventId): LocalSubmissionRow? =
        db.query("local_create_submissions", null, IDENTITY, identity(scope, localId), null, null, null).use { cursor ->
            check(cursor.count <= 1) { "Ambiguous local submission" }
            if (!cursor.moveToFirst()) null else {
                fun string(name: String) = cursor.getString(cursor.getColumnIndexOrThrow(name))
                val captured = checkNotNull(read(db, scope, localId)) { "Submission capture missing" }
                check(captured.content != null && captured.content == string("captured_content")) { "Submission snapshot differs" }
                val intent = LocalCreateContentCodec.decodeIntent(captured.content, captured.reservation)
                val attempt = MutationId(string("attempt"))
                val format = AdapterFormat(string("adapter"), cursor.getInt(cursor.getColumnIndexOrThrow("version")))
                val reservation = if (intent.occurrence == null) LocalCreateSubmissionReservation(intent, attempt, format)
                    else LocalCreateSubmissionReservation.forOccurrence(intent, attempt, format)
                val payloadIndex = cursor.getColumnIndexOrThrow("payload")
                val payload = if (cursor.isNull(payloadIndex)) null else string("payload").also { check(it.isNotBlank()) }
                val epochIndex = cursor.getColumnIndexOrThrow("preparation_epoch")
                check(cursor.getType(epochIndex) == Cursor.FIELD_TYPE_INTEGER)
                val epoch = cursor.getLong(epochIndex).also { check(it >= 0) }
                LocalSubmissionRow(reservation, captured.content, epoch, payload)
            }
        }
    private fun submissionAttemptExists(db: SQLiteDatabase, scope: CalendarScope, attempt: String) =
        db.query("local_create_submissions", arrayOf("attempt"), "account=? AND calendar=? AND generation=? AND attempt=?",
            arrayOf(scope.account.value, scope.calendar.value, scope.generation.toString(), attempt), null, null, null).use { it.count != 0 }
    /** Indexed metadata-only traversal. Restart from null after the last page; no frozen snapshot. */
    suspend fun historicalLocalIds(scope: CalendarScope, after: String?, limit: Int = 25): List<LocalEventId> =
        guardedRead(scope) { db ->
            require(limit in 1..50 && (after == null || after.length in 1..4096))
            val selection = "account=? AND calendar=? AND generation=?" + if (after != null) " AND local_event>?" else ""
            val args = arrayOf(scope.account.value, scope.calendar.value, scope.generation.toString()) +
                (after?.let { arrayOf(it) } ?: emptyArray())
            db.query("local_creates", arrayOf("local_event"), selection, args, null, null,
                "local_event COLLATE BINARY ASC", limit.toString()).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        check(cursor.getType(0) == Cursor.FIELD_TYPE_STRING)
                        val id = cursor.getString(0)
                        check(id.length in 1..4096 && id.none(Char::isISOControl))
                        add(LocalEventId(id))
                    }
                }
            }
        }

    suspend fun readReservation(scope: CalendarScope, localId: LocalEventId): LocalCreateReservation? =
        guardedRead(scope) { db -> read(db, scope, localId)?.reservation }
    suspend fun readIntent(scope: CalendarScope, localId: LocalEventId): LocalCreateIntent? =
        guardedRead(scope) { db -> read(db, scope, localId)?.let { (reservation, payload) ->
            payload?.let { LocalCreateContentCodec.decodeIntent(it, reservation) }
        } }
    suspend fun reserveOccurrence(intent: LocalCreateIntent): Boolean = mutation(intent.reservation.scope) { db ->
        require(intent.occurrence != null)
        val first = reserve(db, intent.reservation)
        if (first) db.update("local_creates", ContentValues().apply {
            put("occurrence_capture", LocalCreateContentCodec.encodeContent(intent)); put("occurrence_slot", OccurrenceCaptureCodec.slotKey(intent))
        }, IDENTITY, identity(intent.reservation.scope, intent.reservation.localId)).also { check(it == 1) }
        else check(occurrenceContext(db, intent.reservation.scope, intent.reservation.localId) == intent) { "Occurrence capture context is immutable" }
        first
    }
    suspend fun readOccurrenceContext(scope: CalendarScope, localId: LocalEventId): LocalCreateIntent? =
        guardedRead(scope) { occurrenceContext(it, scope, localId) }
    private fun occurrenceContext(db: SQLiteDatabase, scope: CalendarScope, localId: LocalEventId): LocalCreateIntent? {
        val reservation = read(db, scope, localId)?.reservation ?: return null
        return db.query("local_creates", arrayOf("occurrence_capture", "occurrence_slot"), IDENTITY, identity(scope, localId), null, null, null).use {
            check(it.moveToFirst())
            if (it.isNull(0)) { check(it.isNull(1)); null }
            else LocalCreateContentCodec.decodeIntent(it.getString(0), reservation).also { captured ->
                check(captured.occurrence != null && it.getString(1) == OccurrenceCaptureCodec.slotKey(captured))
            }
        }
    }

    /** Retain only after qualified stamp/inspection. The first exact content is immutable. */
    suspend fun retain(intent: LocalCreateIntent): LocalCreateIntent = mutation(intent.reservation.scope) { db ->
        val reservation = intent.reservation
        val row = read(db, reservation.scope, reservation.localId)
        check(row != null && row.reservation == reservation) { "Local create requires its exact reservation" }
        val context = occurrenceContext(db, reservation.scope, reservation.localId)
        if (context != null || intent.occurrence != null) check(context == intent) { "Occurrence capture requires its original context" }
        val payload = row.content
        if (payload != null) {
            val existing = LocalCreateContentCodec.decodeIntent(payload, reservation)
            check(existing == intent) { "Local create intent is immutable" }
            existing
        } else {
            check(db.update("local_creates", ContentValues().apply { put("content", LocalCreateContentCodec.encodeContent(intent)) },
                "$IDENTITY AND mutation=? AND adapter=? AND version=? AND created_at=? AND marker_protocol=? AND content IS NULL",
                identity(reservation.scope, reservation.localId) + arrayOf(reservation.id.value, reservation.format.id,
                    reservation.format.version.toString(), reservation.timestamp.toString(), reservation.markerProtocol.toString())) == 1) {
                "Local create reservation changed during capture"
            }
            intent
        }
    }

    /** A preparation remains sealed, immutable and non-dispatchable, bound to the first captured intent. */
    suspend fun readPreparation(scope: CalendarScope, localId: LocalEventId): LocalCreatePreparation? =
        guardedRead(scope) { db -> read(db, scope, localId)?.let(::preparation) }
    suspend fun retainPreparation(value: LocalCreatePreparation): LocalCreatePreparation = mutation(value.intent.reservation.scope) { db ->
        val intent = value.intent
        val reservation = intent.reservation
        val row = read(db, reservation.scope, reservation.localId)
        check(row != null && row.reservation == reservation && row.content != null) { "Preparation requires its exact captured intent" }
        check(LocalCreateContentCodec.decodeIntent(row.content, reservation) == intent) { "Preparation requires immutable captured content" }
        val existing = preparation(row)
        if (existing != null) {
            check(existing == value) { "Local create preparation is immutable" }
            existing
        } else {
            check(db.update("local_creates", ContentValues().apply {
                put("prep_adapter", value.format.id); put("prep_version", value.format.version); put("prep_payload", value.protectedPayload)
            }, "$IDENTITY AND mutation=? AND adapter=? AND version=? AND created_at=? AND marker_protocol=? AND content=? " +
                "AND prep_adapter IS NULL AND prep_version IS NULL AND prep_payload IS NULL",
                identity(reservation.scope, reservation.localId) + arrayOf(reservation.id.value, reservation.format.id,
                    reservation.format.version.toString(), reservation.timestamp.toString(), reservation.markerProtocol.toString(), row.content)) == 1) {
                "Local create intent changed during preparation"
            }
            value
        }
    }
    private data class LocalCreateRow(val reservation: LocalCreateReservation, val content: String?,
        val preparationFormat: AdapterFormat?, val protectedPayload: String?) {
        override fun toString() = "LocalCreateRow(REDACTED)"
    }
    private fun preparation(row: LocalCreateRow): LocalCreatePreparation? {
        val format = row.preparationFormat ?: return null
        check(row.content != null && row.protectedPayload != null) { "Incomplete local create preparation" }
        return LocalCreatePreparation(LocalCreateContentCodec.decodeIntent(row.content, row.reservation), format, row.protectedPayload)
    }
    private fun readPreparationColumns(cursor: Cursor): Pair<AdapterFormat?, String?> {
        val adapter = cursor.getColumnIndexOrThrow("prep_adapter")
        val version = cursor.getColumnIndexOrThrow("prep_version")
        val payload = cursor.getColumnIndexOrThrow("prep_payload")
        val fields = listOf(adapter, version, payload)
        check(fields.all(cursor::isNull) || fields.none(cursor::isNull)) { "Incomplete local create preparation" }
        if (cursor.isNull(adapter)) return null to null
        check(!cursor.isNull(cursor.getColumnIndexOrThrow("content"))) { "Preparation requires captured content" }
        val protectedPayload = cursor.getString(payload)
        require(protectedPayload.isNotBlank()) { "Empty local create preparation" }
        return AdapterFormat(cursor.getString(adapter), cursor.getInt(version)) to protectedPayload
    }
    private fun read(db: SQLiteDatabase, scope: CalendarScope, localId: LocalEventId): LocalCreateRow? =
        db.query("local_creates", null, IDENTITY, identity(scope, localId), null, null, null).use { cursor ->
            check(cursor.count <= 1) { "Ambiguous local create identity" }
            if (!cursor.moveToFirst()) null else {
                fun string(name: String) = cursor.getString(cursor.getColumnIndexOrThrow(name))
                val storedScope = CalendarScope(AccountId(string("account")), CalendarId(string("calendar")),
                    cursor.getLong(cursor.getColumnIndexOrThrow("generation")))
                val reservation = LocalCreateReservation(MutationId(string("mutation")), LocalEventId(string("local_event")),
                    storedScope, AdapterFormat(string("adapter"), cursor.getInt(cursor.getColumnIndexOrThrow("version"))),
                    Instant.parse(string("created_at")), cursor.getInt(cursor.getColumnIndexOrThrow("marker_protocol")))
                check(reservation.scope == scope && reservation.localId == localId) { "Foreign local create identity" }
                val index = cursor.getColumnIndexOrThrow("content")
                val (format, payload) = readPreparationColumns(cursor)
                LocalCreateRow(reservation, if (cursor.isNull(index)) null else cursor.getString(index), format, payload)
            }
        }

    private fun identity(scope: CalendarScope, localId: LocalEventId) =
        arrayOf(scope.account.value, scope.calendar.value, scope.generation.toString(), localId.value)

    private suspend fun <T> guardedRead(scope: CalendarScope, action: (SQLiteDatabase) -> T): T {
        val coroutine = currentCoroutineContext()
        return access { db ->
            coroutine.ensureActive(); check(admitCapture(scope)) { "Inactive local create lease" }
            val result = action(db)
            check(admitCapture(scope)) { "Inactive local create lease" }; coroutine.ensureActive()
            result
        }
    }
    private suspend fun <T> mutation(scope: CalendarScope, action: (SQLiteDatabase) -> T): T {
        val coroutine = currentCoroutineContext()
        return access { db ->
            coroutine.ensureActive(); check(admitCapture(scope)) { "Inactive local create lease" }
            db.beginTransaction()
            try {
                val result = action(db)
                check(admitCapture(scope)) { "Inactive local create lease" }; coroutine.ensureActive()
                db.setTransactionSuccessful()
                result
            } finally { db.endTransaction() }
        }
    }
    private suspend fun <T> access(action: (SQLiteDatabase) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock { action(writableDatabase) }
    }
    private companion object {
        const val IDENTITY = "account=? AND calendar=? AND generation=? AND local_event=?"
        const val PREPARATION_EPOCH_COLUMN = "preparation_epoch INTEGER NOT NULL DEFAULT 0 CHECK(preparation_epoch >= 0)"
    }
}

/** Versioned captured content only; historical schema 1 remains the known-empty encoding. */
internal object LocalCreateContentCodec {
    fun encodeContent(intent: LocalCreateIntent): String = if (intent.occurrence != null) OccurrenceCaptureCodec.encode(intent) else JSONObject().apply {
        val knownEmpty = intent.content.details == EventDetails() && intent.content.colorRgb == null
        val series = intent.series
        put("schema", if (series != null) 3 else if (knownEmpty) 1 else 2); put("reservation", encodeReservation(intent.reservation))
        if (series != null) put("seriesRule", series.rule)
        if (knownEmpty && series == null) put("knownEmptyDetails", true) else {
            put("reminders", org.json.JSONArray().apply { intent.content.details!!.reminders.forEach { put(it.minutesBefore) } })
            put("colorRgb", intent.content.colorRgb ?: JSONObject.NULL)
        }
        put("title", intent.content.title); put("description", intent.content.description); put("location", intent.content.location)
        when (val time = intent.content.time) {
            is EventTime.AllDay -> { put("allDay", true); put("start", time.start.toString()); put("end", time.endExclusive.toString()) }
            is EventTime.Timed -> { put("allDay", false); put("start", time.start.toString()); put("end", time.end.toString()); put("zone", time.zone.id) }
        }
    }.toString()
    private fun encodeReservation(reservation: LocalCreateReservation) = JSONObject().apply {
        put("id", reservation.id.value); put("localId", reservation.localId.value)
        put("account", reservation.scope.account.value); put("calendar", reservation.scope.calendar.value); put("generation", reservation.scope.generation)
        put("adapter", reservation.format.id); put("version", reservation.format.version)
        put("timestamp", reservation.timestamp.toString()); put("markerProtocol", reservation.markerProtocol)
    }
    /** Old consumers cannot accidentally strip a newly captured rule. */
    fun decodeContent(payload: String, reservation: LocalCreateReservation): EventContent = decodeIntent(payload, reservation).let {
        require(it.series == null && it.occurrence == null) { "Recurring capture requires a complete snapshot reader" }
        it.content
    }
    fun decodeIntent(payload: String, reservation: LocalCreateReservation): LocalCreateIntent = JSONObject(payload).let { json ->
        if (json.optInt("schema") in 4..5) { require(payload.length <= 1_048_576); OccurrenceCaptureCodec.decode(json, reservation) }
        else decodeHistorical(json, reservation)
    }
    private fun decodeHistorical(json: JSONObject, reservation: LocalCreateReservation): LocalCreateIntent = json.let { json ->
        val schema = json.getInt("schema")
        require(schema == 1 && json.getBoolean("knownEmptyDetails") || schema in 2..3) { "Unsupported local create content" }
        val fields = setOf("schema", "reservation", "title", "description", "location", "allDay", "start", "end") +
            (if (schema == 1) setOf("knownEmptyDetails") else setOf("reminders", "colorRgb")) +
            (if (schema == 3) setOf("seriesRule") else emptySet()) +
            if (json.getBoolean("allDay")) emptySet() else setOf("zone")
        require(json.keys().asSequence().toSet() == fields) { "Unsupported local create fields" }
        val stored = json.getJSONObject("reservation")
        require(stored.keys().asSequence().toSet() == setOf("id", "localId", "account", "calendar", "generation",
            "adapter", "version", "timestamp", "markerProtocol")) { "Unsupported local create identity fields" }
        val storedReservation = LocalCreateReservation(MutationId(stored.getString("id")), LocalEventId(stored.getString("localId")),
            CalendarScope(AccountId(stored.getString("account")), CalendarId(stored.getString("calendar")), stored.getLong("generation")),
            AdapterFormat(stored.getString("adapter"), stored.getInt("version")), Instant.parse(stored.getString("timestamp")),
            stored.getInt("markerProtocol"))
        check(storedReservation == reservation) { "Foreign local create content" }
        val time = if (json.getBoolean("allDay")) EventTime.AllDay(LocalDate.parse(json.getString("start")), LocalDate.parse(json.getString("end")))
            else EventTime.Timed(Instant.parse(json.getString("start")), Instant.parse(json.getString("end")), ZoneId.of(json.getString("zone")))
        val reminders = if (schema == 1) emptyList() else json.getJSONArray("reminders").let { array ->
            require(array.length() <= 5)
            List(array.length()) { index ->
                val value = array.get(index)
                require(value is Int || value is Long)
                val minutes = (value as Number).toLong()
                require(minutes in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong())
                EventReminder(minutes.toInt())
            }
        }
        val color = if (schema == 1 || json.isNull("colorRgb")) null else {
            val value = json.get("colorRgb")
            require(value is Int || value is Long)
            val rgb = (value as Number).toLong()
            require(rgb in 0..0xffffff)
            rgb.toInt()
        }
        require(schema != 2 || reminders.isNotEmpty() || color != null) { "Schema 2 requires rich personal content" }
        val series = if (schema == 3) {
            require(json.get("schema") is Int && json.get("seriesRule") is String)
            val source = json.getString("seriesRule")
            CreateSeriesRule.parse(source).also { require(it.rule == source) { "Noncanonical series snapshot" } }
        } else null
        LocalCreateIntent(reservation, EventContent(json.getString("title"), time, json.getString("description"),
            json.getString("location"), colorRgb = color, details = EventDetails(reminders)), series)
    }
}
