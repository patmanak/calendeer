// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*
import java.time.Instant
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ProtonGuestDeliveryCapsuleTest {
    private val codec = ProtonGuestDeliveryCapsule(object : EventPayloadProtector {
        override fun seal(plain: String) = plain
        override fun open(protected: String) = protected
    })
    private val source = GuestDeliverySource(CalendarScope(AccountId("fixture"), CalendarId("calendar"), 1),
        MutationId("pair"), MutationId("local"), EventId("event"), Revision("r1"), "guest@example.org",
        GuestMailMethod.REQUEST, "Fixture", Instant.EPOCH)
    @Test fun frozenPairRejectsAChangedDestinationMethodRevisionOrPayload() {
        val snapshot = buildJsonObject { put("row", "original") }
        val pair = codec.seal(source, snapshot, "encrypted message", buildJsonObject { put("update", 1) })
        assertEquals(snapshot, codec.open(source.copy(), pair))
        fun refused(s: GuestDeliverySource, p: GuestDeliveryCapsule) {
            assertThrows(IllegalArgumentException::class.java) { codec.open(s, p) }
        }
        refused(source.copy(recipient = "other@example.org"), pair)
        refused(source.copy(method = GuestMailMethod.CANCEL), pair)
        refused(source.copy(revision = Revision("r2")), pair)
        refused(source.copy(scope = source.scope.copy(generation = 2)), pair)
        refused(source, pair.copy(mail = "substitute"))
        refused(source, pair.copy(calendar = pair.mail))
    }
}
