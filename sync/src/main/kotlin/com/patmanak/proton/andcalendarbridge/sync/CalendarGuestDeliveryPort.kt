// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.sync

import java.time.Instant

/** Exact organizer operation and original source. A retry retains these identifiers and the original timestamp. */
data class GuestDeliverySource(val scope: CalendarScope, val attempt: MutationId, val local: MutationId,
    val event: EventId, val revision: Revision, val recipient: String, val method: GuestMailMethod,
    val title: String, val timestamp: Instant) {
    init {
        require(attempt != local && timestamp.nano == 0)
        require(recipient.length in 3..254 && recipient.none(Char::isISOControl))
        require(title.length in 1..400 && title.none(Char::isISOControl))
    }
    override fun toString() = "GuestDeliverySource(redacted)"
}

enum class GuestMailMethod { REQUEST, CANCEL }

enum class GuestCalendarSubmission { INSPECT, REJECTED }

data class GuestDeliveryCapsule(val context: String, val mail: String, val calendar: String) {
    override fun toString() = "GuestDeliveryCapsule(redacted)"
}

data class GuestCalendarEvidence(val scope: CalendarScope, val event: EventId, val revision: Revision, val protectedProof: String,
    val change: RemoteChange.Upsert? = null) {
    override fun toString() = "GuestCalendarEvidence(redacted)"
}

interface CalendarGuestDeliveryPort {
    suspend fun restoreSource(owner: PersonalUpdateAttemptIdentity, capsule: GuestDeliveryCapsule,
        active: () -> Boolean): GuestDeliverySource? = null
    suspend fun restoreEvidence(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, protectedProof: String,
        expected: EventContent, active: () -> Boolean): GuestCalendarEvidence? = null
    suspend fun stage(source: GuestDeliverySource, active: () -> Boolean): GuestDeliveryCapsule?
    suspend fun qualify(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, active: () -> Boolean): Boolean
    /** Caller has durably claimed Mail. The delivery time proves service acceptance only. */
    suspend fun sendMail(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, active: () -> Boolean): Long?
    suspend fun sendMailGuarded(source: GuestDeliverySource, capsule: GuestDeliveryCapsule,
        active: () -> Boolean, beforeDispatch: suspend () -> Boolean): Long? =
        if (beforeDispatch()) sendMail(source, capsule, active) else null
    /** Caller has durably claimed Calendar after retaining Mail acceptance. */
    suspend fun sendCalendar(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, active: () -> Boolean): GuestCalendarSubmission
    suspend fun inspectCalendar(source: GuestDeliverySource, capsule: GuestDeliveryCapsule,
        retainedProof: String? = null, active: () -> Boolean): GuestCalendarEvidence?
}
