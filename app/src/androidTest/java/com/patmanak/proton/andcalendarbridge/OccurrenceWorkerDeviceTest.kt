// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge

import android.content.ContentValues
import android.provider.CalendarContract.Events
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.patmanak.proton.andcalendarbridge.data.importing.ImportRunResult
import com.patmanak.proton.andcalendarbridge.data.outgoing.SystemCreateWorkStatus
import com.patmanak.proton.andcalendarbridge.sync.*
import com.patmanak.proton.andcalendarbridge.sync.catalog.CalendarSummary
import java.time.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class OccurrenceWorkerDeviceTest {
    @Test fun verifiesTheFirstExceptionInTheSameWorkerPass() = journey(false)
    @Test fun recoversAnInitiallyInvisibleExceptionWithoutAnotherSend() = journey(true)

    @Test fun secondEditAcknowledgesOnlyTheVerifiedChildAndKeepsANewerPhoneEdit() = journey(false, true)

    @Test fun projectionAndLegacyRepairKeepTheTransferredPersonalChildEditable() = journey(false, checkEditor = true)

    private fun journey(delayReadback: Boolean, repeatEdit: Boolean = false, checkEditor: Boolean = false) = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("providerFixture") == "true")
        val f = SystemCreatePipelineDeviceTest.Fixture(ApplicationProvider.getApplicationContext())
        try {
            f.seed()
            val port = OccurrenceBindingDeviceTest.Port().apply { hiddenInspections = if (delayReadback) 1 else 0 }
            f.usePort(port)
            val start = Instant.parse("2030-04-01T09:00:00Z")
            val master = RemoteChange.Upsert(EventId("worker-master"), Revision("first"), EventContent("Worker series",
                EventTime.Timed(start, start.plusSeconds(3600), ZoneOffset.UTC), details = EventDetails(),
                recurrence = EventRecurrence("worker-series@calendeer.invalid", "FREQ=DAILY;COUNT=5")),
                personalSeriesEditorEligible = checkEditor)
            val projected = ProjectionIntent(f.target, master)
            f.projection.admitOperation = { true }
            f.projection.apply(projected)
            f.store.admitTransaction = { it == f.target }
            f.store.transaction(f.target) { putRemote(master); putProjection(projected) }
            assertEquals(1, f.store.acknowledge(projected))
            val parent = f.context.contentResolver.query(f.syncUri(Events.CONTENT_URI), arrayOf(Events._ID),
                "${Events.CALENDAR_ID}=? AND ${Events.RRULE} IS NOT NULL", arrayOf(f.calendar.toString()), null)!!.use {
                assertEquals(1, it.count); assertTrue(it.moveToFirst()); it.getLong(0)
            }
            f.mutate(ContentValues().apply {
                put(Events.ORIGINAL_ID, parent); put(Events.ORIGINAL_INSTANCE_TIME, start.plusSeconds(86400).toEpochMilli())
                put(Events.ORIGINAL_ALL_DAY, 0); put(Events.DTSTART, start.plusSeconds(86400 + 3600).toEpochMilli())
                put(Events.DTEND, start.plusSeconds(86400 + 7200).toEpochMilli()); put(Events.EVENT_TIMEZONE, "UTC")
                put(Events.EVENT_END_TIMEZONE, "UTC"); put(Events.DIRTY, 1)
            })
            assertEquals(ImportRunResult.COMPLETE, f.controller.run(network = false))
            val work = checkNotNull(f.work.read(f.target, f.row))
            assertEquals(SystemCreateWorkStatus.CAPTURED, work.status)
            assertEquals(0, port.sends)
            f.captures.admitCapture = { it == f.target }
            assertEquals(master, f.captures.readIntent(f.target, work.localId)?.occurrence?.master)
            var failures = 0
            assertEquals(ImportRunResult.COMPLETE, f.controller.run(network = true, onFailure = { failures++ }))
            assertEquals(if (delayReadback) 1 else 0, failures)
            assertEquals(if (delayReadback) SystemCreateWorkStatus.UNKNOWN else SystemCreateWorkStatus.COMPLETE,
                f.work.read(f.target, f.row)?.status)
            assertEquals(1, port.sends)
            assertEquals(ImportRunResult.COMPLETE, f.controller.run(network = true))
            assertEquals(SystemCreateWorkStatus.COMPLETE, f.work.read(f.target, f.row)?.status)
            assertEquals(1, port.sends)
            f.store.admitTransaction = { it == f.target }
            val role = checkNotNull(f.store.capturedHandoff(f.target, port.remoteId))
            assertEquals(CapturedCreateHandoffState.RELEASED, role.state)
            val hold = f.attempts.capturedProjectionHold(f.target, role.frame.format, f.store.capturedOccurrenceTransfers(f.target))
            assertTrue(hold.holds(master.eventId)); assertFalse(hold.scopeBlocked)
            assertFalse(hold.holds(EventId("unrelated")))
            if (checkEditor) checkEditorProjection(f, role.frame)
            if (repeatEdit) {
                // The worker closed its lease. The isolated test now owns the Provider assertions.
                f.projection.admitOperation = { true }
                val frame = role.frame
                val original = frame.base.content
                val desired = original.copy(title = "Edited again")
                f.mutate(ContentValues().apply { put(Events.TITLE, desired.title); put(Events.DIRTY, 1) })
                val sibling = frame.base.copy(eventId = EventId("other-child"), content = original.copy(
                    recurrence = EventRecurrence(master.content.recurrence!!.uid, original = RecurrencePoint.Timed(start))))
                val family = DetachedEditProfile(master, listOf(sibling))
                assertNull(f.projection.captureDetachedHandoffCurrent(frame, family))
                f.projection.apply(ProjectionIntent(f.target, sibling))
                assertNull(f.projection.captureDetachedHandoffCurrent(frame,
                    DetachedEditProfile(master, listOf(sibling.copy(revision = Revision("different"))))))
                assertNotNull(f.projection.captureDetachedHandoffCurrent(frame, family))
                val observed = f.projection.captureCapturedHandoffCurrent(frame) as CapturedHandoffCurrentObservation.Supported
                assertEquals(desired, observed.snapshot.content)
                val intent = LocalEditIntent(MutationId("second-edit"), f.target, frame.format, frame.base, desired,
                    detachedProfile = family)
                val prepared = PersonalEditPreparation.detached(intent, start, AdapterFormat("detached-preparation", 4), "protected")
                val format = AdapterFormat("detached-update", 4)
                val record = PersonalUpdateAttemptRecord(PersonalUpdateAttemptIdentity.requestId(prepared, format), prepared,
                    format, "protected-update", PersonalUpdateAttemptState.OUTCOME_UNKNOWN)
                val changed = frame.base.copy(revision = Revision("updated-child"), content = desired)
                val verified = PersonalUpdateVerifiedResult.of(record, PersonalUpdateSubmissionObservation.Verified(record, changed))
                val receipt = PersonalUpdateAcknowledgementReceipt.of(verified, java.util.UUID.randomUUID().toString(), frame)
                f.mutate(ContentValues().apply { put(Events.TITLE, "Newer phone edit") })
                assertNull(f.projection.resumePersonalUpdateAcknowledgement(receipt))
                f.mutate(ContentValues().apply { put(Events.TITLE, desired.title) })
                assertNotNull(f.projection.resumePersonalUpdateAcknowledgement(receipt))
                f.mutate(ContentValues().apply { put(Events.TITLE, "Third edit"); put(Events.DIRTY, 1) })
                assertNotNull(f.projection.inspectPersonalUpdateAcknowledgement(receipt))
                assertNotNull(f.projection.resumePersonalUpdateAcknowledgement(receipt))
                val next = CapturedCreateHandoffFrame(frame.receipt, changed, receipt.projection, master)
                val newer = f.projection.captureCapturedHandoffCurrent(next) as CapturedHandoffCurrentObservation.Supported
                assertEquals("Third edit", newer.snapshot.content.title)
                assertEquals(1, port.sends)
            }
        } finally { f.close() }
    }

    private suspend fun checkEditorProjection(f: SystemCreatePipelineDeviceTest.Fixture, frame: CapturedCreateHandoffFrame) {
        f.projection.admitOperation = { true }
        val calendar = CalendarSummary(f.target.calendar, "Controlled editor fixture")
        f.projection.ensureCalendarState(f.target, calendar, true)
        val change = frame.base.copy(revision = Revision("child-projection"), content = frame.base.content.copy(title = "Updated exception"))
        val receipt = ProjectionReceipt(f.target, frame.format, change, java.util.UUID.randomUUID().toString(), frame.base)
        assertNotNull(f.projection.applyCapturedHandoffProjection(CapturedHandoffProjection(frame, receipt)))
        val projected = frame.copy(base = change, lastProjection = receipt)
        val owner = f.projection.accountFor(f.target.account).name
        val expected = f.providerSnapshot()
        assertEquals(owner, expected[Events.ORGANIZER])
        assertEquals("1", expected[Events.IS_ORGANIZER])
        assertEquals("0", expected[Events.DIRTY])
        assertEquals("0", expected[Events.HAS_ATTENDEE_DATA])
        f.mutate(ContentValues().apply { put(Events.ORGANIZER, "guest@example.invalid"); put(Events.IS_ORGANIZER, 0) })
        assertFalse(f.projection.restoreDetachedEditor(projected))
        assertEquals("guest@example.invalid", f.field(Events.ORGANIZER))
        f.mutate(ContentValues().apply { putNull(Events.ORGANIZER) })
        val legacy = f.providerSnapshot()
        f.projection.ensureCalendarState(f.target, calendar, false)
        assertFalse(f.projection.restoreDetachedEditor(projected))
        assertEquals(legacy, f.providerSnapshot())
        f.projection.ensureCalendarState(f.target, calendar, true)
        assertFalse(f.projection.restoreDetachedEditor(frame))
        assertEquals(legacy, f.providerSnapshot())
        f.mutate(ContentValues().apply { put(Events.DIRTY, 1) })
        assertFalse(f.projection.restoreDetachedEditor(projected))
        assertNull(f.field(Events.ORGANIZER))
        f.mutate(ContentValues().apply { put(Events.DIRTY, 0) })
        assertTrue(f.projection.restoreDetachedEditor(projected))
        assertEquals(expected, f.providerSnapshot())
        assertTrue(f.projection.restoreDetachedEditor(projected))
        assertNotNull(f.projection.inspectCapturedHandoffBase(projected))
    }
}
