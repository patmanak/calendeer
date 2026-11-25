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

    @Test fun retainedReadbackRestoresOrganizerPromotionAndRejectsAnyChangedDraft() {
        val pair = codec.seal(source, buildJsonObject {}, "message", buildJsonObject {})
        val owner = EventPerson("owner@example.org")
        val guest = EventAttendee(EventPerson(source.recipient), AttendanceRole.REQUIRED, AttendanceStatus.NEEDS_ACTION)
        val expected = EventContent(source.title, EventTime.Timed(Instant.EPOCH, Instant.EPOCH.plusSeconds(60),
            java.time.ZoneOffset.UTC), details = EventDetails(attendees = listOf(guest)))
        val actual = RemoteChange.Upsert(source.event, Revision("r2"),
            expected.copy(details = EventDetails(organizer = owner, attendees = listOf(guest))),
            guestOrganizerEditorEligible = true)
        val proof = codec.proof(source, pair, actual, null)
        assertEquals(actual, codec.restoreEvidence(source, pair, proof, expected)?.change)
        assertThrows(IllegalArgumentException::class.java) {
            codec.restoreEvidence(source, pair, proof, expected.copy(title = "Newer local edit"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            codec.restoreEvidence(source, pair.copy(mail = "other"), proof, expected)
        }
    }
}
