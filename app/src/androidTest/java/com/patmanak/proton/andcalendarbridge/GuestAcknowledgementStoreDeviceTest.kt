// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.patmanak.proton.andcalendarbridge.data.importing.GuestAcknowledgementReceipt
import com.patmanak.proton.andcalendarbridge.data.importing.ImportStore
import com.patmanak.proton.andcalendarbridge.sync.*
import com.patmanak.proton.andcalendarbridge.sync.catalog.CalendarSummary
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GuestAcknowledgementStoreDeviceTest {
    @Test fun exactIncomingEchoCanAcknowledgeTheCapturedDraft() = fixture { store, intent, sent ->
        store.transaction(intent.scope) { putRemote(sent) }
        val conflict = requireNotNull(store.localEdit(intent.scope, intent.base.eventId))
        assertEquals(LocalEditState.CONFLICT, conflict.state)
        assertFalse(store.qualifyGuestAcknowledgement(conflict))
        assertTrue(store.qualifyGuestAcknowledgement(conflict, sent))
        val receipt = receipt(intent, sent)
        assertFalse(store.restoreGuestAcknowledgement(conflict, sent, nativeAcknowledged = true,
            receipt = receipt.copy(revision = Revision("different"))))
        assertEquals(conflict, store.localEdit(intent.scope, sent.eventId))
        assertEquals(intent.base, store.projectedBaseline(intent.scope, sent.eventId))
        assertTrue(store.restoreGuestAcknowledgement(conflict, sent, nativeAcknowledged = true, receipt = receipt))
        assertNull(store.localEdit(intent.scope, intent.base.eventId))
        assertEquals(sent, store.projectedBaseline(intent.scope, sent.eventId))
    }

    @Test fun receiptFromUpgradedStoreSurvivesTheNextProjectedRevision() =
        fixture(upgradeFrom28 = true) { store, intent, sent ->
            val newer = sent.copy(revision = Revision("newer"), content = sent.content.copy(title = "Newer remote"))
            store.transaction(intent.scope) { putRemote(newer) }
            val conflict = requireNotNull(store.localEdit(intent.scope, intent.base.eventId))
            assertFalse(store.qualifyGuestAcknowledgement(conflict, sent))
            assertTrue(store.qualifyGuestAcknowledgement(conflict, sent, nativeAcknowledged = true))
            val receipt = receipt(intent, sent)
            val differentProof = "b".repeat(64)
            val owner = PersonalUpdateAttemptIdentity(intent.scope, MutationId("attempt"), intent.id, sent.eventId,
                intent.base.revision, AdapterFormat("guest-delivery", 1), AdapterFormat("guest-preparation", 1),
                "c".repeat(64), "d".repeat(64))
            assertEquals(29, store.readableDatabase.version)
            assertNull(store.guestAcknowledgement(owner, receipt.proofHash))
            assertTrue(store.restoreGuestAcknowledgement(conflict, sent, nativeAcknowledged = true, receipt = receipt))
            assertEquals(sent, store.projectedBaseline(intent.scope, sent.eventId))
            assertEquals(newer, store.transaction(intent.scope) { remote(sent.eventId) })
            assertEquals(1, store.acknowledge(ProjectionIntent(intent.scope, newer)))
            assertEquals(newer, store.projectedBaseline(intent.scope, sent.eventId))
            assertEquals(receipt, store.guestAcknowledgement(owner, receipt.proofHash))
            assertNull(store.guestAcknowledgement(owner, differentProof))
            assertNull(store.guestAcknowledgement(owner.copy(baseRevision = newer.revision), receipt.proofHash))
            assertFalse(store.restoreGuestAcknowledgement(conflict, sent, nativeAcknowledged = true,
                receipt = receipt.copy(proofHash = differentProof)))
            assertTrue(store.restoreGuestAcknowledgement(conflict, sent, nativeAcknowledged = true, receipt = receipt))
            assertEquals(newer, store.projectedBaseline(intent.scope, sent.eventId))
        }

    private fun receipt(intent: LocalEditIntent, sent: RemoteChange.Upsert) =
        GuestAcknowledgementReceipt(intent.scope, sent.eventId, intent.id, intent.base.revision, sent.revision, "a".repeat(64))

    private fun fixture(upgradeFrom28: Boolean = false,
        block: suspend (ImportStore, LocalEditIntent, RemoteChange.Upsert) -> Unit) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = "guest-ack-" + UUID.randomUUID() + ".db"
        val scope = CalendarScope(AccountId("owner"), CalendarId("fixture"), 0)
        val format = AdapterFormat("fixture-calendar", 1)
        val start = Instant.parse("2030-10-12T10:00:00Z")
        val time = EventTime.Timed(start, start.plusSeconds(3600), ZoneOffset.UTC)
        val base = RemoteChange.Upsert(EventId("event"), Revision("old"), EventContent("Fixture", time, details = EventDetails()),
            guestOrganizerEditorEligible = true)
        val guest = EventAttendee(EventPerson("guest@example.invalid"), AttendanceRole.REQUIRED, AttendanceStatus.NEEDS_ACTION)
        val edited = base.content.copy(details = EventDetails(attendees = listOf(guest)))
        val intent = LocalEditIntent(MutationId("local-edit"), scope, format, base, edited)
        val sent = base.copy(revision = Revision("sent"), guestOrganizerEditorEligible = true,
            content = edited.copy(details = EventDetails(organizer = EventPerson("owner@example.invalid"), attendees = listOf(guest))))
        try {
            ImportStore(context, db).use { store ->
                store.remember(scope.account, listOf(CalendarSummary(scope.calendar, "Guest fixture")))
                store.setEnabled(scope, true)
                store.transaction(scope) {
                    putRemote(base)
                    putProjection(ProjectionIntent(scope, base))
                    checkpoint = PageCheckpoint(scope, format)
                }
                assertEquals(1, store.acknowledge(ProjectionIntent(scope, base)))
                assertEquals(intent, store.captureLocalEdit(intent))
            }
            if (upgradeFrom28) context.openOrCreateDatabase(db, Context.MODE_PRIVATE, null).use { raw ->
                raw.execSQL("DROP TABLE guest_acknowledgement_receipts")
                raw.version = 28
            }
            ImportStore(context, db).use { store -> block(store, intent, sent) }
        } finally {
            context.deleteDatabase(db)
        }
    }
}
