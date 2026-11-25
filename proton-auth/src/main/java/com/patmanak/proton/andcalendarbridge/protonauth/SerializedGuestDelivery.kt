// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*

internal class SerializedGuestDelivery(private val auth: SerializedAuthenticationPort) : CalendarGuestDeliveryPort {
    override suspend fun restoreSource(owner: PersonalUpdateAttemptIdentity, capsule: GuestDeliveryCapsule, active: () -> Boolean) =
        auth.guestOperation(owner.scope, active, null as GuestDeliverySource?) { port, lease ->
            port.restoreSource(owner, capsule, lease)
        }
    override suspend fun restoreEvidence(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, protectedProof: String,
        expected: EventContent, active: () -> Boolean) =
        auth.guestOperation(source.scope, active, null as GuestCalendarEvidence?) { port, lease ->
            port.restoreEvidence(source, capsule, protectedProof, expected, lease)
        }
    override suspend fun stage(source: GuestDeliverySource, active: () -> Boolean) =
        auth.guestOperation(source.scope, active, null as GuestDeliveryCapsule?) { port, lease -> port.stage(source, lease) }
    override suspend fun qualify(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, active: () -> Boolean) =
        auth.guestOperation(source.scope, active, false) { port, lease -> port.qualify(source, capsule, lease) }
    override suspend fun sendMail(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, active: () -> Boolean) =
        auth.guestOperation(source.scope, active, null as Long?) { port, lease -> port.sendMail(source, capsule, lease) }
    override suspend fun sendMailGuarded(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, active: () -> Boolean,
        beforeDispatch: suspend () -> Boolean) =
        auth.guestOperation(source.scope, active, null as Long?) { port, lease ->
            port.sendMailGuarded(source, capsule, lease, beforeDispatch)
        }
    override suspend fun sendCalendar(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, active: () -> Boolean): GuestCalendarSubmission {
        var observed = GuestCalendarSubmission.INSPECT
        try {
            auth.guestOperation(source.scope, active, Unit) { port, lease ->
                observed = port.sendCalendar(source, capsule, lease)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            if (observed != GuestCalendarSubmission.REJECTED) throw cancelled
        }
        return observed
    }
    override suspend fun inspectCalendar(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, retainedProof: String?, active: () -> Boolean) =
        auth.guestOperation(source.scope, active, null as GuestCalendarEvidence?) { port, lease -> port.inspectCalendar(source, capsule, retainedProof, lease) }
}
