package com.patmanak.proton.andcalendarbridge.data.outgoing

import com.patmanak.proton.andcalendarbridge.sync.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Preparation must recheck the live source, account and destination and open the frozen request, without submission. */
internal interface GuestDeliveryTransport {
    suspend fun prepareMail(row: GuestJournalRecord): GuestMailTransmission?
    suspend fun prepareCalendar(row: GuestJournalRecord): GuestCalendarTransmission?
    /** Returns protected evidence only after exact authenticated readback of the frozen guest change. */
    suspend fun inspectCalendar(row: GuestJournalRecord): String?
}

internal fun interface GuestMailTransmission {
    suspend fun send(active: () -> Boolean): Long?
}

internal fun interface GuestCalendarTransmission {
    suspend fun send(active: () -> Boolean): GuestCalendarSubmission
}

/** Executes at most one leg. A lost Mail response blocks Calendar, a lost Calendar response permits only inspection. */
internal class GuestDeliveryWorker(private val journal: GuestDeliveryJournal, private val transport: GuestDeliveryTransport) {
    private companion object {
        // Shared by workers after database reopen. Fixed size bounds memory across account generations.
        val scopeLocks = Array(32) { Mutex() }
        val pendingRefusals = java.util.concurrent.ConcurrentHashMap.newKeySet<PersonalUpdateAttemptIdentity>()
    }
    suspend fun step(scope: CalendarScope, id: MutationId, admitWrite: (CalendarScope) -> Boolean,
        admitEvidence: (CalendarScope) -> Boolean, currentDraft: suspend () -> Boolean = { true }) {
        val lock = scopeLocks[Math.floorMod(scope.hashCode(), scopeLocks.size)]
        lock.withLock { stepLocked(scope, id, admitWrite, admitEvidence, currentDraft) }
    }

    private suspend fun stepLocked(scope: CalendarScope, id: MutationId, admitWrite: (CalendarScope) -> Boolean,
        admitEvidence: (CalendarScope) -> Boolean, currentDraft: suspend () -> Boolean) {
        val operation = currentCoroutineContext()
        operation.ensureActive()
        val row = journal.read(scope, id, admitEvidence) ?: return
        if (row.owner in pendingRefusals) {
            if (row.progress.phase == GuestDeliveryPhase.CALENDAR_REJECTED ||
                journal.calendarRejected(row, admitEvidence)) pendingRefusals.remove(row.owner)
            return
        }
        val revoked = AtomicBoolean(false)
        fun active(): Boolean {
            if (!operation.isActive || !admitWrite(scope)) revoked.set(true)
            return !revoked.get()
        }
        val writeLease = { requested: CalendarScope -> requested == scope && active() }
        when (row.progress.phase) {
            GuestDeliveryPhase.MAIL_READY -> {
                if (!active()) return
                val mail = observe { transport.prepareMail(row) } ?: return
                if (!currentDraft() || !journal.claimMail(row, writeLease)) return
                operation.ensureActive()
                if (!active() || !currentDraft()) return
                val time = observe { mail.send(::active) } ?: return
                operation.ensureActive()
                val unknown = row.advance(row.progress.claimMail()) ?: return
                journal.mailAccepted(unknown, time, admitEvidence)
            }
            GuestDeliveryPhase.CALENDAR_READY -> {
                if (!active()) return
                val calendar = observe { transport.prepareCalendar(row) } ?: return
                if (!journal.claimCalendar(row, writeLease)) return
                operation.ensureActive()
                if (active() && observe { calendar.send(::active) } == GuestCalendarSubmission.REJECTED) {
                    val unknown = row.advance(row.progress.claimCalendar()) ?: return
                    pendingRefusals.add(row.owner)
                    withContext(NonCancellable) {
                        if (journal.calendarRejected(unknown, admitEvidence)) pendingRefusals.remove(row.owner)
                    }
                    operation.ensureActive()
                }
            }
            GuestDeliveryPhase.CALENDAR_UNKNOWN -> {
                if (!admitEvidence(scope)) return
                val proof = observe { transport.inspectCalendar(row) } ?: return
                operation.ensureActive()
                journal.calendarVerified(row, proof, admitEvidence)
            }
            GuestDeliveryPhase.MAIL_UNKNOWN, GuestDeliveryPhase.BOTH_PROVEN, GuestDeliveryPhase.CALENDAR_REJECTED -> Unit
        }
    }

    private suspend fun <T> observe(block: suspend () -> T?): T? = try { block() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
}
