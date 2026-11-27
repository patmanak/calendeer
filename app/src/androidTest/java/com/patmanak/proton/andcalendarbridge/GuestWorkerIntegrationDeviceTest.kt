// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge

import android.accounts.Account
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.patmanak.proton.andcalendarbridge.data.calendar.CalendarProjection
import com.patmanak.proton.andcalendarbridge.data.calendar.EnsuredCalendar
import com.patmanak.proton.andcalendarbridge.data.calendar.OwnedEventWitness
import com.patmanak.proton.andcalendarbridge.data.calendar.OwnedLocalEditSnapshot
import com.patmanak.proton.andcalendarbridge.data.importing.ImportCoordinator
import com.patmanak.proton.andcalendarbridge.data.importing.ImportScheduler
import com.patmanak.proton.andcalendarbridge.data.importing.ImportStore
import com.patmanak.proton.andcalendarbridge.data.importing.GuestAcknowledgementReceipt
import com.patmanak.proton.andcalendarbridge.data.importing.LocalEditCaptureResult
import com.patmanak.proton.andcalendarbridge.data.outgoing.AndroidTitleRecoveryCursorStore
import com.patmanak.proton.andcalendarbridge.data.outgoing.GuestJournalRecord
import com.patmanak.proton.andcalendarbridge.data.outgoing.SystemTitleRecoveryProgress
import com.patmanak.proton.andcalendarbridge.data.outgoing.SystemUpdateController
import com.patmanak.proton.andcalendarbridge.data.outgoing.TitleUpdateAttemptStore
import com.patmanak.proton.andcalendarbridge.sync.*
import com.patmanak.proton.andcalendarbridge.sync.catalog.CalendarSummary
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** The production capture and worker controllers share isolated databases and controlled I/O ports. */
@RunWith(AndroidJUnit4::class)
class GuestWorkerIntegrationDeviceTest {
    @Test fun offlineCaptureAndReopenedCalendarInspectionNeverRepeatEitherSend() = journey(false)
    @Test fun supersededUnsentInvitationArchivesOldDraftAndSendsOnlyTheReplacement() = journey(true)
    @Test fun interruptedClosureUsesTheImportReceiptAfterAStillNewerRevision() = journey(false, interruptedAck = true)
    @Test fun fullReversionClosesTheUnsentRequestEvenAfterJournalRetirement() = journey(false, revertDraft = true)

    private fun journey(replaceDraft: Boolean, interruptedAck: Boolean = false, revertDraft: Boolean = false) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val token = UUID.randomUUID().toString()
        val importDB = "guest-worker-import-$token.db"
        val journalDB = "guest-worker-attempts-$token.db"
        val changes = "guest-worker-changes-$token"
        val attempts = "guest-worker-inspection-$token"
        val target = CalendarScope(AccountId("guest-worker-$token"), CalendarId("fixture"), 0)
        val adapterFormat = AdapterFormat("guest-worker-fixture", 1)
        val start = Instant.parse("2030-10-12T10:00:00Z")
        val original = RemoteChange.Upsert(EventId("event"), Revision("before"),
            EventContent("Guest worker fixture", EventTime.Timed(start, start.plusSeconds(3600), ZoneOffset.UTC),
                details = EventDetails()), guestOrganizerEditorEligible = true)
        val guest = EventAttendee(EventPerson("guest@example.invalid"), AttendanceRole.REQUIRED, AttendanceStatus.NEEDS_ACTION)
        val firstDraft = original.content.copy(details = EventDetails(attendees = listOf(guest)))
        val destination = if (replaceDraft) guest.copy(person = EventPerson("replacement@example.invalid")) else guest
        val draft = original.content.copy(details = EventDetails(attendees = listOf(destination)))
        var nativeDraft = firstDraft
        val verified = original.copy(revision = Revision("after"), guestOrganizerEditorEligible = true,
            content = draft.copy(details = EventDetails(organizer = EventPerson("owner@example.invalid"), attendees = listOf(destination))))
        val proof = GuestCalendarEvidence(target, original.eventId, verified.revision, "synthetic-verified", verified)
        val capsule = GuestDeliveryCapsule("synthetic-context", "synthetic-mail", "synthetic-calendar")
        val deliveries = mutableListOf<GuestMailMethod>()
        val recipients = mutableListOf<String>()
        var calendarWrites = 0
        var nativeWrites = 0
        var clearedReversion = false
        var wakes = 0
        var signedReadbackAvailable = false
        var mailQualificationDown = true
        var calendarQualificationDown = true
        var savedSource: GuestDeliverySource? = null
        val store = ImportStore(context, importDB)
        var journalStore = TitleUpdateAttemptStore(context, journalDB)
        val jobs = SupervisorJob()
        val projection = object : CalendarProjection {
            override var admitOperation: () -> Boolean = { true }
            override fun hasPermissions() = true
            override fun accountFor(accountId: AccountId) = Account("fixture", "fixture")
            override suspend fun ensureCalendarState(scope: CalendarScope, summary: CalendarSummary): EnsuredCalendar =
                error("The fixture starts with an existing projection")
            override suspend fun apply(intent: ProjectionIntent, seriesUid: String?) = error("Guest ACK must use its exact Provider path")
            override suspend fun captureOwnedGuestEdit(scope: CalendarScope, base: RemoteChange.Upsert): OwnedLocalEditSnapshot? {
                assertTrue(admitOperation())
                assertEquals(target, scope)
                assertTrue(original.sameProjectionAs(base))
                return if (nativeWrites == 0 && nativeDraft != base.content) OwnedLocalEditSnapshot(7, 51, nativeDraft) else null
            }
            override suspend fun revertedGuestDraft(scope: CalendarScope, base: RemoteChange.Upsert, clearDirty: Boolean): Boolean {
                if (scope != target || base != original || nativeDraft != base.content) return false
                if (clearDirty) clearedReversion = true
                return true
            }
            override suspend fun acknowledgeOwnedGuestEdit(scope: CalendarScope, base: RemoteChange.Upsert,
                expected: EventContent, verified: RemoteChange.Upsert, nonce: String?): OwnedEventWitness {
                assertTrue(admitOperation())
                assertEquals(target, scope)
                assertTrue(original.sameProjectionAs(base))
                assertEquals(draft, expected)
                assertEquals(proof.change, verified)
                assertNotNull(nonce)
                nativeWrites++
                return OwnedEventWitness(7, 51, verified.revision)
            }
        }
        val remote = object : ReadOnlyCalendarRemote {
            override val format = adapterFormat
            override suspend fun currentAccount() = target.account
            override suspend fun fetch(request: PageRequest): RemotePage = error("No service download in this fixture")
            override suspend fun dispatch(mutation: Mutation): DispatchResult = error("No generic remote write in this fixture")
        }
        val ready = CompletableDeferred<Unit>()
        val scheduler = object : ImportScheduler {
            override fun cancel() = Unit
            override fun requestLocal() = Unit
            override fun requestNetwork() { ready.complete(Unit) }
            override fun continueWork(network: Boolean) = Unit
        }
        val imports = ImportCoordinator(context, store, remote, projection, CoroutineScope(jobs + Dispatchers.Default),
            scheduler, systemCreatesEnabled = { it == target })
        val port = object : CalendarGuestDeliveryPort {
            override suspend fun stage(source: GuestDeliverySource, active: () -> Boolean): GuestDeliveryCapsule {
                assertTrue(active())
                assertTrue(savedSource == null || replaceDraft && source.attempt != savedSource?.attempt)
                assertEquals(target, source.scope)
                assertEquals(original.eventId, source.event)
                assertEquals(original.revision, source.revision)
                assertEquals(nativeDraft.details?.attendees?.single()?.person?.email, source.recipient)
                assertEquals(GuestMailMethod.REQUEST, source.method)
                savedSource = source
                return capsule
            }
            override suspend fun restoreSource(owner: PersonalUpdateAttemptIdentity, capsule: GuestDeliveryCapsule,
                active: () -> Boolean): GuestDeliverySource? =
                savedSource?.takeIf { active() && owner.id == it.attempt && owner.localIntentId == it.local &&
                    owner.scope == it.scope && owner.eventId == it.event && owner.baseRevision == it.revision }

            override suspend fun qualify(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, active: () -> Boolean) =
                active() && source == savedSource

            override suspend fun sendMail(source: GuestDeliverySource, capsule: GuestDeliveryCapsule,
                active: () -> Boolean, claim: suspend () -> Boolean): Long? {
                assertTrue(active())
                if (mailQualificationDown) throw java.io.IOException("Synthetic Mail qualification failure")
                if (!claim()) return null
                assertFalse(claim())
                assertEquals(GuestDeliveryPhase.MAIL_UNKNOWN,
                    journalStore.guestJournal.read(target, source.attempt) { true }?.progress?.phase)
                deliveries += source.method
                recipients += source.recipient
                return 1234L
            }
            override suspend fun sendCalendar(source: GuestDeliverySource, capsule: GuestDeliveryCapsule,
                active: () -> Boolean, claim: suspend () -> Boolean): GuestCalendarSubmission {
                assertTrue(active())
                if (calendarQualificationDown) throw java.io.IOException("Synthetic Calendar qualification failure")
                if (!claim()) return GuestCalendarSubmission.INSPECT
                assertFalse(claim())
                val progress = requireNotNull(journalStore.guestJournal.read(target, source.attempt) { true }).progress
                assertEquals(GuestDeliveryPhase.CALENDAR_UNKNOWN, progress.phase)
                assertEquals(1234L, progress.deliveryTime)
                calendarWrites++
                return GuestCalendarSubmission.INSPECT
            }
            override suspend fun inspectCalendar(source: GuestDeliverySource, capsule: GuestDeliveryCapsule,
                retainedProof: String?, active: () -> Boolean): GuestCalendarEvidence? =
                proof.takeIf { active() && source == savedSource && signedReadbackAvailable }

            override suspend fun restoreEvidence(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, protectedProof: String,
                expected: EventContent, active: () -> Boolean): GuestCalendarEvidence? =
                proof.takeIf { active() && source == savedSource && protectedProof == proof.protectedProof && expected == draft }
        }
        fun controller() = SystemUpdateController(AndroidTitleRecoveryCursorStore(context, changes),
            AndroidTitleRecoveryCursorStore(context, attempts), imports.guestOperations(journalStore.guestJournal, port),
            { scope -> assertEquals(target, scope); wakes++ })
        suspend fun cycle(controller: SystemUpdateController, network: Boolean): SystemTitleRecoveryProgress {
            val admit = imports.systemGuestRunAdmission(target)
            return controller.run(target, network) { admit(target) }
        }
        try {
            store.remember(target.account, listOf(CalendarSummary(target.calendar, "Guest worker fixture")))
            store.setEnabled(target, true)
            store.transaction(target) {
                putRemote(original)
                putProjection(ProjectionIntent(target, original))
                checkpoint = PageCheckpoint(target, adapterFormat, traversalComplete = true)
            }
            assertEquals(1, store.acknowledge(ProjectionIntent(target, original)))
            imports.authenticationChanged(true)
            withTimeout(10_000) {
                ready.await()
                while (imports.state.value.selections.none { it.scope == target && it.enabled && it.available }) delay(10)
            }

            assertEquals(LocalEditCaptureResult.RETAINED, imports.captureSystemLocalEdit(target, original.eventId))
            store.admitTransaction = { it == target }
            val retained = requireNotNull(store.localEdit(target, original.eventId))
            assertEquals(LocalEditState.PAUSED, retained.state)
            assertEquals(GuestRecipientChange.Request(guest), retained.guestChange)
            var attempt = MutationId("guest/" + retained.id.value)
            val worker = controller()
            assertEquals(SystemTitleRecoveryProgress(), cycle(worker, network = false))
            assertTrue(deliveries.isEmpty())
            assertEquals(0, calendarWrites)
            assertNull(journalStore.guestJournal.read(target, attempt) { true })

            assertTrue(cycle(worker, network = true).failed)
            assertEquals(GuestDeliveryPhase.MAIL_READY, journalStore.guestJournal.read(target, attempt) { true }?.progress?.phase)
            assertTrue(deliveries.isEmpty())
            if (revertDraft) {
                val old = requireNotNull(journalStore.guestJournal.read(target, attempt) { true })
                assertTrue(journalStore.guestJournal.retireUnsent(old) { true })
                nativeDraft = original.content
                mailQualificationDown = false
                assertTrue(cycle(controller(), network = true).more)
                assertTrue(clearedReversion)
                store.admitTransaction = { it == target }
                assertNull(store.localEdit(target, original.eventId))
                assertEquals(original, store.projectedBaseline(target, original.eventId))
                assertTrue(deliveries.isEmpty())
                assertEquals(0, calendarWrites)
                return@runBlocking
            }
            if (replaceDraft) {
                val old = requireNotNull(journalStore.guestJournal.read(target, attempt) { true })
                nativeDraft = draft
                assertTrue(cycle(worker, network = true).more)
                assertTrue(journalStore.guestJournal.unsentRetired(old) { true })
                assertFalse(journalStore.guestJournal.claimMail(old) { true })
                assertTrue(deliveries.isEmpty())
                store.admitTransaction = { it == target }
                val updated = requireNotNull(store.localEdit(target, original.eventId))
                assertNotEquals(retained.id, updated.id)
                assertEquals(draft, updated.content)
                val history = store.conflictArchives(ConflictArchiveQuery(target, 5))
                val archived = requireNotNull(store.conflictArchive(history.entries.single()))
                assertEquals(retained.id, archived.ref.mutationId)
                assertEquals(firstDraft, archived.local)
                attempt = MutationId("guest/" + updated.id.value)
            }
            mailQualificationDown = false
            assertTrue(cycle(worker, network = true).failed)
            assertEquals(GuestDeliveryPhase.CALENDAR_READY, journalStore.guestJournal.read(target, attempt) { true }?.progress?.phase)
            assertEquals(listOf(GuestMailMethod.REQUEST), deliveries)
            assertEquals(listOf(destination.person.email), recipients)
            assertEquals(0, calendarWrites)
            calendarQualificationDown = false
            assertTrue(cycle(worker, network = true).failed)
            assertEquals(listOf(GuestMailMethod.REQUEST), deliveries)
            assertEquals(1, calendarWrites)
            assertEquals(0, nativeWrites)
            assertEquals(GuestDeliveryPhase.CALENDAR_UNKNOWN, journalStore.guestJournal.read(target, attempt) { true }?.progress?.phase)

            val finalBaseline = if (interruptedAck) {
                val journal = journalStore.guestJournal
                val unknown = requireNotNull(journal.read(target, attempt) { true })
                assertTrue(journal.calendarVerified(unknown, proof.protectedProof) { true })
                store.admitTransaction = { it == target }
                val receipt = GuestAcknowledgementReceipt(target, original.eventId, retained.id, original.revision,
                    verified.revision, GuestJournalRecord.hash(proof.protectedProof))
                nativeWrites++ // Represents the native CAS before the import-DB transaction of the interrupted run.
                assertTrue(store.restoreGuestAcknowledgement(retained, verified, nativeAcknowledged = true, receipt = receipt))
                val newer = verified.copy(revision = Revision("newer"), content = verified.content.copy(title = "New remote title"))
                store.transaction(target) {
                    putRemote(newer)
                    putProjection(ProjectionIntent(target, newer))
                }
                assertEquals(1, store.acknowledge(ProjectionIntent(target, newer)))
                newer
            } else verified
            journalStore.close()
            journalStore = TitleUpdateAttemptStore(context, journalDB)
            signedReadbackAvailable = !interruptedAck
            val reopened = controller()
            assertEquals(SystemTitleRecoveryProgress(more = true), cycle(reopened, network = true))
            store.admitTransaction = { it == target }
            assertNull(store.localEdit(target, original.eventId))
            assertTrue(finalBaseline.sameProjectionAs(requireNotNull(store.projectedBaseline(target, original.eventId))))
            assertEquals(GuestDeliveryPhase.BOTH_PROVEN, journalStore.guestJournal.read(target, attempt) { true }?.progress?.phase)
            assertTrue(requireNotNull(journalStore.guestJournal.page(PersonalUpdateWorkQuery(target, 5)) { true }).entries.isEmpty())
            assertEquals(SystemTitleRecoveryProgress(), cycle(reopened, network = true))
            assertEquals(listOf(GuestMailMethod.REQUEST), deliveries)
            assertEquals(1, calendarWrites)
            assertEquals(1, nativeWrites)
            assertEquals(if (replaceDraft) 2 else 1, wakes)
        } finally {
            imports.authenticationChanged(false)
            jobs.cancelAndJoin()
            store.close()
            journalStore.close()
            context.deleteDatabase(importDB)
            context.deleteDatabase(journalDB)
            context.deleteSharedPreferences(changes)
            context.deleteSharedPreferences(attempts)
        }
    }
}
