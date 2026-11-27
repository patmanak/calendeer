package com.patmanak.proton.andcalendarbridge.data.outgoing

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.patmanak.proton.andcalendarbridge.data.calendar.CalendarProjection
import com.patmanak.proton.andcalendarbridge.data.importing.GuestAcknowledgementReceipt
import com.patmanak.proton.andcalendarbridge.sync.*

/** A second request inside the existing update owner, sharing its connection, transactions and uniqueness constraints. */
internal class GuestDeliveryJournal(
    private val database: AttemptJournalDatabase,
    private val canOwn: (SQLiteDatabase, CalendarScope, EventId, MutationId, MutationId, () -> Unit) -> Boolean,
) {
    suspend fun remember(record: GuestJournalRecord, admit: (CalendarScope) -> Boolean) =
        transaction(record.owner.scope, admit, false) { db, check ->
            val owner = record.owner
            if (record.progress.phase != GuestDeliveryPhase.MAIL_READY || record.protectedProof != null ||
                !canOwn(db, owner.scope, owner.eventId, owner.id, owner.localIntentId, check)) return@transaction false
            val sql = GuestAttemptSql(db, check)
            val previous = sql.read(owner.scope, owner.id)
            val updates = PersonalUpdateAttemptSql(db, check)
            if (previous != null) return@transaction previous.second.same(record) &&
                updates.hasExclusiveOwner(owner.scope, owner.eventId, owner.id, previous.first)
            if (updates.hasOwner(owner.scope, owner.eventId, owner.id)) return@transaction false
            db.insertOrThrow("personal_update_attempts", null, ContentValues().apply {
                put("account", owner.scope.account.value); put("calendar", owner.scope.calendar.value)
                put("generation", owner.scope.generation); put("mutation", owner.id.value); put("event", owner.eventId.value)
                put("state", "PREPARED"); put("guest", 1); put("capsule", record.encode())
            })
            true
        }

    suspend fun read(scope: CalendarScope, id: MutationId, admit: (CalendarScope) -> Boolean): GuestJournalRecord? =
        transaction(scope, admit, null) { db, check -> GuestAttemptSql(db, check).read(scope, id)?.second }

    suspend fun page(query: PersonalUpdateWorkQuery, admit: (CalendarScope) -> Boolean): PersonalUpdateWorkPage? =
        transaction(query.scope, admit, null) { db, check ->
            val refs = readAttemptWorkRefs(db, "personal_update_attempts", query.scope, query.cursor?.afterEvent,
                query.limit, check, guest = true) { id, event, state -> PersonalUpdateWorkRef(id, event, PersonalUpdateAttemptState.valueOf(state)) }
            PersonalUpdateWorkPage.fromOrderedMetadata(query, refs)
        }

    suspend fun claimMail(expected: GuestJournalRecord, admit: (CalendarScope) -> Boolean) =
        advance(expected, expected.advance(expected.progress.claimMail()), true, admit)

    /** Retire an exact request that never acquired a Mail claim and keep its identity fenced. */
    suspend fun retireUnsent(expected: GuestJournalRecord, admit: (CalendarScope) -> Boolean): Boolean {
        if (expected.progress.phase != GuestDeliveryPhase.MAIL_READY) return false
        val owner = expected.owner
        return transaction(owner.scope, admit, false) { db, check ->
            val sql = GuestAttemptSql(db, check)
            val (id, current) = sql.read(owner.scope, owner.id) ?: return@transaction false
            if (!current.same(expected)) return@transaction false
            if (sql.completed(id, current)) return@transaction true
            if (!PersonalUpdateAttemptSql(db, check).hasExclusiveOwner(owner.scope, owner.eventId, owner.id, id)) return@transaction false
            db.update("personal_update_attempts", ContentValues().apply { put("completion", sql.marker(current)) },
                "rowid=? AND guest=1 AND state='PREPARED' AND completion IS NULL", arrayOf(id.toString())) == 1
        }
    }

    suspend fun unsentRetired(expected: GuestJournalRecord, admit: (CalendarScope) -> Boolean) =
        transaction(expected.owner.scope, admit, false) { db, check ->
            val sql = GuestAttemptSql(db, check)
            val (id, row) = sql.read(expected.owner.scope, expected.owner.id) ?: return@transaction false
            row.progress.phase == GuestDeliveryPhase.MAIL_READY && row.same(expected) && sql.completed(id, row)
        }

    suspend fun mailAccepted(expected: GuestJournalRecord, time: Long, admit: (CalendarScope) -> Boolean) =
        advance(expected, expected.advance(expected.progress.mailAccepted(expected.binding, time)), false, admit)

    suspend fun claimCalendar(expected: GuestJournalRecord, admit: (CalendarScope) -> Boolean) =
        advance(expected, expected.advance(expected.progress.claimCalendar()), true, admit)

    suspend fun calendarRejected(expected: GuestJournalRecord, admit: (CalendarScope) -> Boolean) =
        advance(expected, expected.advance(expected.progress.calendarRejected(expected.binding)), false, admit)

    suspend fun calendarVerified(expected: GuestJournalRecord, protectedProof: String, admit: (CalendarScope) -> Boolean) =
        advance(expected, expected.advance(expected.progress.calendarVerified(expected.binding,
            GuestJournalRecord.hash(protectedProof)), protectedProof), false, admit)

    /** Release only this already verified owner after Android has projected the same signed revision cleanly. */
    suspend fun completeProjected(expected: GuestJournalRecord, evidence: GuestCalendarEvidence,
        projection: CalendarProjection, admit: (CalendarScope) -> Boolean): Boolean {
        val owner = expected.owner
        if (evidence.scope != owner.scope || evidence.event != owner.eventId || evidence.revision == owner.baseRevision ||
            expected.progress.phase != GuestDeliveryPhase.BOTH_PROVEN || expected.protectedProof != evidence.protectedProof ||
            !admit(owner.scope)) return false
        val native = projection.inspectOwnedEvent(owner.scope, owner.eventId, evidence.revision) ?: return false
        if (native.revision != evidence.revision) return false
        return markCompleted(expected, admit)
    }

    /** The coordinator holds its import lock and has committed the exact native ACK to the projection baseline. */
    suspend fun completeAcknowledged(expected: GuestJournalRecord, evidence: GuestCalendarEvidence,
        baseline: RemoteChange.Upsert, admit: (CalendarScope) -> Boolean): Boolean {
        val owner = expected.owner
        if (evidence.scope != owner.scope || evidence.event != owner.eventId || evidence.revision == owner.baseRevision ||
            evidence.change != baseline || baseline.eventId != owner.eventId || baseline.revision != evidence.revision ||
            expected.progress.phase != GuestDeliveryPhase.BOTH_PROVEN || expected.protectedProof != evidence.protectedProof)
            return false
        return markCompleted(expected, admit)
    }

    /** An immutable import-DB receipt survives projection of subsequent remote revisions. */
    suspend fun completeRecorded(expected: GuestJournalRecord, receipt: GuestAcknowledgementReceipt,
        admit: (CalendarScope) -> Boolean): Boolean {
        val owner = expected.owner
        val proof = expected.protectedProof ?: return false
        if (expected.progress.phase != GuestDeliveryPhase.BOTH_PROVEN || receipt.scope != owner.scope ||
            receipt.event != owner.eventId || receipt.local != owner.localIntentId || receipt.baseRevision != owner.baseRevision ||
            receipt.revision == owner.baseRevision || receipt.proofHash != GuestJournalRecord.hash(proof)) return false
        return markCompleted(expected, admit)
    }

    private suspend fun markCompleted(expected: GuestJournalRecord, admit: (CalendarScope) -> Boolean): Boolean {
        val owner = expected.owner
        return transaction(owner.scope, admit, false) { db, check ->
            val sql = GuestAttemptSql(db, check)
            val (id, current) = sql.read(owner.scope, owner.id) ?: return@transaction false
            if (!current.same(expected)) return@transaction false
            if (sql.completed(id, current)) return@transaction true
            if (!PersonalUpdateAttemptSql(db, check).hasExclusiveOwner(owner.scope, owner.eventId, owner.id, id)) return@transaction false
            db.update("personal_update_attempts", ContentValues().apply { put("completion", sql.marker(current)) },
                "rowid=? AND guest=1 AND completion IS NULL", arrayOf(id.toString())) == 1
        }
    }

    private suspend fun advance(expected: GuestJournalRecord, next: GuestJournalRecord?, claim: Boolean,
        admit: (CalendarScope) -> Boolean): Boolean {
        if (next == null) return false
        val owner = expected.owner
        return transaction(owner.scope, admit, false) { db, check ->
            val current = GuestAttemptSql(db, check).read(owner.scope, owner.id) ?: return@transaction false
            if (!current.second.same(expected)) return@transaction false
            if (claim && (!canOwn(db, owner.scope, owner.eventId, owner.id, owner.localIntentId, check) ||
                !PersonalUpdateAttemptSql(db, check).hasExclusiveOwner(owner.scope, owner.eventId, owner.id, current.first)))
                return@transaction false
            db.update("personal_update_attempts", ContentValues().apply {
                put("state", "OUTCOME_UNKNOWN"); put("capsule", next.encode())
            }, "rowid=? AND guest=1 AND completion IS NULL", arrayOf(current.first.toString())) == 1
        }
    }

    private suspend fun <T> transaction(scope: CalendarScope, admit: (CalendarScope) -> Boolean, denied: T,
        action: (SQLiteDatabase, () -> Unit) -> T): T =
        attemptJournalTransaction(database, scope, admit, denied, "Invalid guest update journal", action)
}

internal class GuestAttemptSql(private val db: SQLiteDatabase, private val check: () -> Unit) {
    private val blobs = BoundedAttemptBlobReader(db, "personal_update_attempts", check)

    fun isGuest(row: Long) = db.rawQuery("SELECT guest FROM personal_update_attempts WHERE rowid=?",
        arrayOf(row.toString())).use {
        require(it.moveToFirst() && it.getType(0) == Cursor.FIELD_TYPE_INTEGER)
        when (it.getLong(0)) { 0L -> false; 1L -> true; else -> error("Invalid update format") }
    }

    fun readRow(row: Long) = requireNotNull(read("rowid=? AND guest=1", arrayOf(row.toString()))).second

    fun marker(row: GuestJournalRecord) = when (row.progress.phase) {
        GuestDeliveryPhase.MAIL_READY -> "guest-unsent-v1/" + GuestJournalRecord.hash(row.protectedContext)
        GuestDeliveryPhase.BOTH_PROVEN -> "guest-projection-v1/" + GuestJournalRecord.hash(requireNotNull(row.protectedProof))
        else -> error("Unfinished guest delivery cannot be completed")
    }.encodeToByteArray()

    fun completed(id: Long, row: GuestJournalRecord): Boolean {
        val completion = blobs.proof(id, "completion") ?: return false
        require(completion.contentEquals(marker(row)))
        return true
    }

    fun read(scope: CalendarScope, id: MutationId) = read(
        "account=? AND calendar=? AND generation=? AND mutation=? AND guest=1",
        arrayOf(scope.account.value, scope.calendar.value, scope.generation.toString(), id.value))

    private fun read(where: String, args: Array<String>): Pair<Long, GuestJournalRecord>? {
        val meta = blobs.metadata(where, args, GuestJournalRecord.MAX_BYTES) ?: return null
        val record = GuestJournalRecord.decode(blobs.capsule(meta.rowId, meta.length))
        require(record.owner.scope == meta.scope && record.owner.id == meta.id && record.owner.eventId == meta.event)
        val expectedState = if (record.progress.phase == GuestDeliveryPhase.MAIL_READY) "PREPARED" else "OUTCOME_UNKNOWN"
        require(meta.state == expectedState && blobs.proof(meta.rowId, "result") == null)
        completed(meta.rowId, record)
        return meta.rowId to record
    }
}
