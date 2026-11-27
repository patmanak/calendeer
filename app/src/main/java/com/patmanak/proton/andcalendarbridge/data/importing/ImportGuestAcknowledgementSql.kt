// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.data.importing

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.patmanak.proton.andcalendarbridge.data.importing.ImportPayloadCodec.key
import com.patmanak.proton.andcalendarbridge.sync.CalendarScope
import com.patmanak.proton.andcalendarbridge.sync.EventId
import com.patmanak.proton.andcalendarbridge.sync.MutationId
import com.patmanak.proton.andcalendarbridge.sync.PersonalUpdateAttemptIdentity
import com.patmanak.proton.andcalendarbridge.sync.Revision

private val sha256 = Regex("[0-9a-f]{64}")

internal data class GuestAcknowledgementReceipt(val scope: CalendarScope, val event: EventId, val local: MutationId,
    val baseRevision: Revision, val revision: Revision, val proofHash: String) {
    init { require(baseRevision != revision && sha256.matches(proofHash)) }
    override fun toString() = "GuestAcknowledgementReceipt(redacted)"
}

/** Proof that the exact guest acknowledgement committed in the import database. */
internal object ImportGuestAcknowledgementSql {
    private const val TABLE = "guest_acknowledgement_receipts"

    fun createTable(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE $TABLE (
            scope TEXT NOT NULL, event TEXT NOT NULL, mutation TEXT NOT NULL,
            base_revision TEXT NOT NULL, revision TEXT NOT NULL CHECK(revision <> base_revision),
            proof_hash TEXT NOT NULL CHECK(length(proof_hash)=64 AND proof_hash NOT GLOB '*[^0-9a-f]*'),
            PRIMARY KEY(scope,mutation)
        )""".trimIndent())
    }

    fun present(db: SQLiteDatabase, receipt: GuestAcknowledgementReceipt): Boolean =
        read(db, receipt.scope, receipt.local) == receipt

    fun find(db: SQLiteDatabase, owner: PersonalUpdateAttemptIdentity, proofHash: String): GuestAcknowledgementReceipt? =
        read(db, owner.scope, owner.localIntentId)?.takeIf {
            it.event == owner.eventId && it.baseRevision == owner.baseRevision && it.proofHash == proofHash
        }

    fun read(db: SQLiteDatabase, scope: CalendarScope, local: MutationId): GuestAcknowledgementReceipt? =
        db.rawQuery("SELECT event, base_revision, revision, proof_hash FROM $TABLE WHERE scope=? AND mutation=?",
            arrayOf(key(scope), local.value)).use { row ->
            if (!row.moveToFirst()) null else GuestAcknowledgementReceipt(scope, EventId(row.getString(0)), local,
                Revision(row.getString(1)), Revision(row.getString(2)), row.getString(3))
        }

    fun insert(db: SQLiteDatabase, receipt: GuestAcknowledgementReceipt) {
        check(db.inTransaction())
        db.insertOrThrow(TABLE, null, ContentValues().apply {
            put("scope", key(receipt.scope))
            put("event", receipt.event.value)
            put("mutation", receipt.local.value)
            put("base_revision", receipt.baseRevision.value)
            put("revision", receipt.revision.value)
            put("proof_hash", receipt.proofHash)
        })
    }
}
