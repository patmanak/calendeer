// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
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
        assertTrue(store.restoreGuestAcknowledgement(conflict, sent, nativeAcknowledged = true))
        assertNull(store.localEdit(intent.scope, intent.base.eventId))
        assertEquals(sent, store.projectedBaseline(intent.scope, sent.eventId))
    }

    @Test fun historicalNativeReceiptPreservesTheDistinctNewerRemoteObservation() = fixture { store, intent, sent ->
        val newer = sent.copy(revision = Revision("newer"), content = sent.content.copy(title = "Newer remote"))
        store.transaction(intent.scope) { putRemote(newer) }
        val conflict = requireNotNull(store.localEdit(intent.scope, intent.base.eventId))
        assertFalse(store.qualifyGuestAcknowledgement(conflict, sent))
        assertTrue(store.qualifyGuestAcknowledgement(conflict, sent, nativeAcknowledged = true))
        assertTrue(store.restoreGuestAcknowledgement(conflict, sent, nativeAcknowledged = true))
        assertEquals(sent, store.projectedBaseline(intent.scope, sent.eventId))
        assertEquals(newer, store.transaction(intent.scope) { remote(sent.eventId) })
    }

    private fun fixture(block: suspend (ImportStore, LocalEditIntent, RemoteChange.Upsert) -> Unit) = runBlocking {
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
                block(store, intent, sent)
            }
        } finally {
            context.deleteDatabase(db)
        }
    }
}
