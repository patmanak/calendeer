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

/** Qualify the frozen request before requesting a one-shot durable claim. */
internal interface GuestDeliveryTransport {
    suspend fun sendMail(row: GuestJournalRecord, active: () -> Boolean, claim: suspend () -> Boolean): Long?
    suspend fun sendCalendar(row: GuestJournalRecord, active: () -> Boolean, claim: suspend () -> Boolean): GuestCalendarSubmission
    /** Returns protected evidence only after exact authenticated readback of the frozen guest change. */
    suspend fun inspectCalendar(row: GuestJournalRecord): String?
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
        var claimed = false
        when (row.progress.phase) {
            GuestDeliveryPhase.MAIL_READY -> {
                if (!active() || !currentDraft()) return
                val time = observe {
                    transport.sendMail(row, ::active) {
                        if (claimed || !active() || !currentDraft()) false
                        else journal.claimMail(row, writeLease).also { claimed = it }
                    }
                } ?: return
                operation.ensureActive()
                if (!claimed) return
                val unknown = row.advance(row.progress.claimMail()) ?: return
                journal.mailAccepted(unknown, time, admitEvidence)
            }
            GuestDeliveryPhase.CALENDAR_READY -> {
                if (!active()) return
                val outcome = observe {
                    transport.sendCalendar(row, ::active) {
                        if (claimed || !active()) false
                        else journal.claimCalendar(row, writeLease).also { claimed = it }
                    }
                }
                if (claimed && outcome == GuestCalendarSubmission.REJECTED) {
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
