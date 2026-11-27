// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge

import android.accounts.AccountManager
import android.content.ContentProvider
import android.content.ContentProviderOperation
import android.content.ContentProviderResult
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.database.Cursor
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection
import com.patmanak.proton.andcalendarbridge.data.calendar.CalendarProjectionException
import com.patmanak.proton.andcalendarbridge.data.calendar.OwnedEventWitness
import com.patmanak.proton.andcalendarbridge.data.calendar.syncUri
import com.patmanak.proton.andcalendarbridge.sync.AccountId
import com.patmanak.proton.andcalendarbridge.sync.AttendanceRole
import com.patmanak.proton.andcalendarbridge.sync.AttendanceStatus
import com.patmanak.proton.andcalendarbridge.sync.CalendarId
import com.patmanak.proton.andcalendarbridge.sync.CalendarScope
import com.patmanak.proton.andcalendarbridge.sync.EventAttendee
import com.patmanak.proton.andcalendarbridge.sync.EventContent
import com.patmanak.proton.andcalendarbridge.sync.EventDetails
import com.patmanak.proton.andcalendarbridge.sync.EventId
import com.patmanak.proton.andcalendarbridge.sync.EventPerson
import com.patmanak.proton.andcalendarbridge.sync.EventReminder
import com.patmanak.proton.andcalendarbridge.sync.EventTime
import com.patmanak.proton.andcalendarbridge.sync.ProjectionIntent
import com.patmanak.proton.andcalendarbridge.sync.RemoteChange
import com.patmanak.proton.andcalendarbridge.sync.Revision
import com.patmanak.proton.andcalendarbridge.sync.catalog.CalendarSummary
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GuestEditProviderDeviceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val projection = AndroidCalendarProjection(context)
    private val resolver = context.contentResolver
    private val guest = EventAttendee(EventPerson("recipient@example.invalid"), AttendanceRole.REQUIRED, AttendanceStatus.NEEDS_ACTION)
    private val organizer = EventPerson("organizer@example.invalid", "Fixture organizer")

    @Before fun permissions() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("providerFixture") == "true")
        assumeTrue("Calendar permissions must already be granted", projection.hasPermissions())
    }

    @Test fun requestAndCancelKeepTheSameOwnedEventAndItsReminder() = runBlocking {
        fixture { scope, calendar, row, base ->
            assertEquals("1", field(row, Events.HAS_ATTENDEE_DATA))
            assertEquals("1", field(row, Events.IS_ORGANIZER))
            assertEquals(projection.accountFor(scope.account).name, field(row, Events.ORGANIZER))
            val originalReminder = reminderRow(row)
            val placeholder = insertOrganizer(scope, row)
            // Etar stores a newly added address as its own label with status NONE.
            val guestRow = insertGuest(row)
            val draft = base.content.copy(details = base.content.details!!.copy(attendees = listOf(guest)))
            val captured = checkNotNull(projection.captureOwnedGuestEdit(scope, base))
            assertEquals(draft, captured.content)
            assertEquals(row, captured.eventRow)
            assertEquals("1", field(row, Events.DIRTY))

            val invited = base.copy(revision = Revision("guest-invited"),
                content = draft.copy(details = draft.details!!.copy(organizer = organizer)), guestOrganizerEditorEligible = true)
            val witness = OwnedEventWitness(calendar, row, invited.revision)
            assertEquals(witness, projection.acknowledgeOwnedGuestEdit(scope, base, draft, invited))
            assertEquals(witness, AndroidCalendarProjection(context).acknowledgeOwnedGuestEdit(scope, base, draft, invited))
            assertEquals("0", field(row, Events.DIRTY))
            assertEquals(originalReminder, reminderRow(row))
            resolver.query(guestRow, arrayOf(Attendees.ATTENDEE_NAME, Attendees.ATTENDEE_STATUS), null, null, null)!!.use {
                check(it.moveToFirst())
                assertEquals("", it.getString(0))
                assertEquals(Attendees.ATTENDEE_STATUS_INVITED, it.getInt(1))
            }

            assertEquals(1, resolver.delete(guestRow, null, null))
            assertEquals(1, resolver.delete(placeholder, null, null))
            val cancelled = invited.content.copy(details = invited.content.details!!.copy(attendees = emptyList()))
            assertEquals(cancelled, projection.captureOwnedGuestEdit(scope, invited)?.content)
            val verifiedCancel = invited.copy(revision = Revision("guest-cancelled"), content = cancelled,
                guestOrganizerEditorEligible = true)
            assertEquals(OwnedEventWitness(calendar, row, verifiedCancel.revision),
                projection.acknowledgeOwnedGuestEdit(scope, invited, cancelled, verifiedCancel))
            assertEquals(originalReminder, reminderRow(row))
            assertEquals("1", field(row, Events.HAS_ATTENDEE_DATA))
            resolver.query(placeholder, arrayOf(Attendees.ATTENDEE_EMAIL), null, null, null)!!.use {
                assertEquals(0, it.count)
            }
        }
    }

    @Test fun returningToTheExactBaseCanClearTheNativeDraftWithoutChangingRevision() = runBlocking {
        fixture { scope, _, row, base ->
            val revision = field(row, Events.SYNC_DATA2)
            val reminder = reminderRow(row)
            val placeholder = insertOrganizer(scope, row)
            val guestRow = insertGuest(row)
            assertFalse(projection.revertedGuestDraft(scope, base, clearDirty = true))
            assertEquals(1, resolver.delete(guestRow, null, null))
            assertEquals(1, resolver.delete(placeholder, null, null))
            val ownerStatus = field(row, Events.SELF_ATTENDEE_STATUS)
            assertTrue(projection.revertedGuestDraft(scope, base, clearDirty = false))
            assertEquals("1", field(row, Events.DIRTY))
            assertTrue(projection.revertedGuestDraft(scope, base, clearDirty = true))
            assertEquals("0", field(row, Events.DIRTY))
            assertEquals(revision, field(row, Events.SYNC_DATA2))
            assertEquals(ownerStatus, field(row, Events.SELF_ATTENDEE_STATUS))
            assertEquals(reminder, reminderRow(row))
            assertTrue(AndroidCalendarProjection(context).revertedGuestDraft(scope, base, clearDirty = true))
        }
    }

    @Test fun combinedOrNewerEditAndMismatchedEchoRemainUnacknowledged() = runBlocking {
        fixture { scope, _, row, base ->
            val guestRow = insertGuest(row)
            val draft = checkNotNull(projection.captureOwnedGuestEdit(scope, base)).content
            val verified = base.copy(revision = Revision("guest-invited"),
                content = draft.copy(details = draft.details!!.copy(organizer = organizer)), guestOrganizerEditorEligible = true)
            val wrong = verified.copy(content = verified.content.copy(title = "Wrong readback"), guestOrganizerEditorEligible = true)
            assertNull(projection.acknowledgeOwnedGuestEdit(scope, base, draft, wrong))
            val event = Uri.withAppendedPath(Events.CONTENT_URI, row.toString())
            assertEquals(1, resolver.update(event, ContentValues().apply { put(Events.TITLE, "Later edit") }, null, null))
            assertNull(projection.captureOwnedGuestEdit(scope, base))
            assertNull(projection.acknowledgeOwnedGuestEdit(scope, base, draft, verified))
            assertEquals("Later edit", field(row, Events.TITLE))
            assertEquals("1", field(row, Events.DIRTY))
            assertEquals(1, resolver.update(event, ContentValues().apply { put(Events.TITLE, base.content.title) }, null, null))
            checkNotNull(projection.acknowledgeOwnedGuestEdit(scope, base, draft, verified))
            assertEquals(1, resolver.update(projection.syncUri(guestRow, projection.accountFor(scope.account)),
                ContentValues().apply { put(Attendees.ATTENDEE_IDENTITY, "unknown fixture identity") }, null, null))
            assertNull(projection.acknowledgeOwnedGuestEdit(scope, base, draft, verified))
        }
    }

    @Test fun unknownAttendeeAndUnattestedBaseCannotEnterGuestCapture() = runBlocking {
        fixture { scope, _, row, base ->
            val guestRow = insertGuest(row, status = Attendees.ATTENDEE_STATUS_ACCEPTED)
            assertNull(projection.captureOwnedGuestEdit(scope, base))
            assertEquals(1, resolver.delete(guestRow, null, null))
            insertGuest(row)
            assertNull(projection.captureOwnedGuestEdit(scope, base.copy(guestOrganizerEditorEligible = false)))
            insertGuest(row)
            assertNull(projection.captureOwnedGuestEdit(scope, base))
            assertEquals("1", field(row, Events.DIRTY))
        }
    }

    @Test fun sameChildEditedBetweenReadAndBatchPreventsAcknowledgement() = runBlocking {
        fixture { scope, _, row, base ->
            val guestRow = insertGuest(row)
            val draft = checkNotNull(projection.captureOwnedGuestEdit(scope, base)).content
            val verified = base.copy(revision = Revision("guest-invited"),
                content = draft.copy(details = draft.details!!.copy(organizer = organizer)), guestOrganizerEditorEligible = true)
            var injected = false
            val provider = object : ContentProvider() {
                override fun onCreate() = true
                override fun getType(uri: Uri): String? = null
                override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Mutation must use the batch")
                override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int =
                    error("Mutation must use the batch")
                override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = error("Mutation must use the batch")
                override fun query(uri: Uri, columns: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? =
                    resolver.query(uri, columns, selection, args, order)
                override fun applyBatch(operations: ArrayList<ContentProviderOperation>): Array<ContentProviderResult> {
                    injected = true
                    val syncGuest = projection.syncUri(guestRow, projection.accountFor(scope.account))
                    assertEquals(1, resolver.update(syncGuest, ContentValues().apply {
                        put(Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_STATUS_ACCEPTED)
                    }, null, null))
                    return resolver.applyBatch(CalendarContract.AUTHORITY, operations)
                }
            }
            val wrappedResolver = ContentResolver.wrap(provider)
            val wrapped = object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this
                override fun getContentResolver() = wrappedResolver
            }
            val refused = try { AndroidCalendarProjection(wrapped).acknowledgeOwnedGuestEdit(scope, base, draft, verified) == null }
                catch (_: CalendarProjectionException) { true }
            assertTrue(injected)
            assertTrue(refused)
            assertEquals("1", field(row, Events.DIRTY))
            resolver.query(guestRow, arrayOf(Attendees.ATTENDEE_STATUS), null, null, null)!!.use {
                check(it.moveToFirst()); assertEquals(Attendees.ATTENDEE_STATUS_ACCEPTED, it.getInt(0))
            }
        }
    }

    @Test fun receiptSurvivesLaterDirtyEditAndTombstone() = runBlocking {
        fixture { scope, calendar, row, base ->
            insertGuest(row)
            val draft = checkNotNull(projection.captureOwnedGuestEdit(scope, base)).content
            val verified = base.copy(revision = Revision("guest-invited"),
                content = draft.copy(details = draft.details!!.copy(organizer = organizer)), guestOrganizerEditorEligible = true)
            val nonce = UUID.randomUUID().toString()
            val witness = OwnedEventWitness(calendar, row, verified.revision)
            assertEquals(witness, projection.acknowledgeOwnedGuestEdit(scope, base, draft, verified, nonce))
            val event = Uri.withAppendedPath(Events.CONTENT_URI, row.toString())
            assertEquals(1, resolver.update(event, ContentValues().apply { put(Events.TITLE, "Newer native title") }, null, null))
            val restarted = AndroidCalendarProjection(context)
            assertEquals(witness, restarted.inspectGuestAcknowledgement(scope, verified.eventId, verified.revision, nonce))
            assertNull(restarted.inspectGuestAcknowledgement(scope, verified.eventId, verified.revision, UUID.randomUUID().toString()))
            assertEquals("Newer native title", field(row, Events.TITLE))
            assertEquals("1", field(row, Events.DIRTY))
            assertNull(restarted.acknowledgeOwnedGuestEdit(scope, base, draft, verified, nonce))

            assertEquals(1, resolver.delete(event, null, null))
            assertEquals(witness, restarted.inspectGuestAcknowledgement(scope, verified.eventId, verified.revision, nonce))
            val retained = restarted.syncUri(event, restarted.accountFor(scope.account))
            resolver.query(retained, arrayOf(Events.DELETED, Events.DIRTY), null, null, null)!!.use {
                check(it.moveToFirst())
                assertEquals(1, it.getInt(0))
                assertEquals(1, it.getInt(1))
            }
        }
    }

    private fun insertOrganizer(scope: CalendarScope, row: Long): Uri =
        requireNotNull(resolver.insert(Attendees.CONTENT_URI, ContentValues().apply {
            put(Attendees.EVENT_ID, row)
            put(Attendees.ATTENDEE_EMAIL, projection.accountFor(scope.account).name)
            put(Attendees.ATTENDEE_RELATIONSHIP, Attendees.RELATIONSHIP_ORGANIZER)
            put(Attendees.ATTENDEE_TYPE, Attendees.TYPE_REQUIRED)
            put(Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_STATUS_ACCEPTED)
        }))

    private fun insertGuest(row: Long, status: Int = Attendees.ATTENDEE_STATUS_NONE): Uri =
        checkNotNull(resolver.insert(Attendees.CONTENT_URI, ContentValues().apply {
            put(Attendees.EVENT_ID, row)
            put(Attendees.ATTENDEE_EMAIL, guest.person.email)
            put(Attendees.ATTENDEE_NAME, guest.person.email)
            put(Attendees.ATTENDEE_RELATIONSHIP, Attendees.RELATIONSHIP_ATTENDEE)
            put(Attendees.ATTENDEE_TYPE, Attendees.TYPE_REQUIRED)
            put(Attendees.ATTENDEE_STATUS, status)
        }))

    private fun field(row: Long, column: String): String? = resolver.query(
        Uri.withAppendedPath(Events.CONTENT_URI, row.toString()), arrayOf(column), null, null, null)!!.use {
        check(it.moveToFirst()); it.getString(0)
    }

    private fun reminderRow(row: Long): Long = resolver.query(Reminders.CONTENT_URI, arrayOf(Reminders._ID),
        "${Reminders.EVENT_ID}=?", arrayOf(row.toString()), null)!!.use {
        check(it.count == 1 && it.moveToFirst()); it.getLong(0)
    }

    private suspend fun fixture(block: suspend (CalendarScope, Long, Long, RemoteChange.Upsert) -> Unit) {
        val scope = CalendarScope(AccountId("guest-provider-fixture-${UUID.randomUUID()}"), CalendarId("fixture"), 0)
        try {
            val calendar = projection.ensureCalendarState(scope, CalendarSummary(scope.calendar, "Guest fixture", null), true).id
            val base = RemoteChange.Upsert(EventId("guest-fixture"), Revision("guest-base"), EventContent("Guest fixture",
                EventTime.Timed(Instant.parse("2030-05-03T14:00:00Z"), Instant.parse("2030-05-03T15:00:00Z"), ZoneId.of("UTC")),
                details = EventDetails(reminders = listOf(EventReminder(15)))), guestOrganizerEditorEligible = true)
            projection.apply(ProjectionIntent(scope, base))
            val row = checkNotNull(projection.inspectOwnedEvent(scope, base.eventId, base.revision)).eventRow
            block(scope, calendar, row, base)
        } finally {
            projection.removeOwnedCalendar(scope)
            AccountManager.get(context).removeAccountExplicitly(projection.accountFor(scope.account))
        }
    }
}
