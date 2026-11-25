// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.data.outgoing

import com.patmanak.proton.andcalendarbridge.sync.*

/** One original organizer intent. All submissions, including qualification runs, use the same two durable claims. */
internal class GuestOrganizerDelivery(private val journal: GuestDeliveryJournal, private val port: CalendarGuestDeliveryPort) {
    suspend fun advance(s: GuestDeliverySource, canWrite: (CalendarScope) -> Boolean,
        canObserve: (CalendarScope) -> Boolean, currentDraft: suspend () -> Boolean = { true }): GuestDeliveryPhase? {
        val scope = s.scope
        fun active() = canWrite(scope)
        val stored = journal.read(scope, s.attempt, canObserve)
        val row = stored ?: run {
            if (!active() || !currentDraft()) return null
            val sealed = port.stage(s, ::active) ?: return null
            val new = GuestJournalRecord.prepared(scope, s.attempt, s.local, s.event, s.revision,
                sealed.context, sealed.mail, sealed.calendar)
            if (!currentDraft() || !journal.remember(new, canWrite)) return null
            new
        }
        if (row.owner.scope != scope || row.owner.localIntentId != s.local || row.owner.eventId != s.event ||
            row.owner.baseRevision != s.revision) return null
        val capsule = GuestDeliveryCapsule(row.protectedContext, row.protectedMail, row.protectedCalendar)
        val transport = object : GuestDeliveryTransport {
            override suspend fun prepareMail(row: GuestJournalRecord): GuestMailTransmission? =
                if (port.qualify(s, capsule, ::active))
                    GuestMailTransmission { lease -> port.sendMailGuarded(s, capsule, lease, currentDraft) } else null
            override suspend fun prepareCalendar(row: GuestJournalRecord): GuestCalendarTransmission? =
                if (port.qualify(s, capsule, ::active)) GuestCalendarTransmission { lease -> port.sendCalendar(s, capsule, lease) } else null
            override suspend fun inspectCalendar(row: GuestJournalRecord) =
                port.inspectCalendar(s, capsule) { canObserve(scope) }?.protectedProof
        }
        val worker = GuestDeliveryWorker(journal, transport)
        var phase = row.progress.phase
        repeat(3) {
            if (phase in setOf(GuestDeliveryPhase.BOTH_PROVEN, GuestDeliveryPhase.MAIL_UNKNOWN,
                    GuestDeliveryPhase.CALENDAR_REJECTED)) return phase
            worker.step(scope, s.attempt, canWrite, canObserve, currentDraft)
            val next = journal.read(scope, s.attempt, canObserve)?.progress?.phase ?: return null
            if (next == phase) return phase
            phase = next
        }
        return phase
    }
}
