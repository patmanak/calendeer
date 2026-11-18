// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*
import java.time.LocalDate
import kotlinx.serialization.json.*
import me.proton.core.domain.entity.UserId
import me.proton.core.user.domain.entity.AddressId
import me.proton.core.user.domain.entity.UserAddress
import org.junit.Assert.*
import org.junit.Test

class ProtonSeriesEditorAttestationTest {
    private val owner = "owner@example.invalid"
    private val user = UserId("account")
    private val address = UserAddress(user, AddressId("address"), owner, canSend = true, canReceive = true, enabled = true,
        order = 0, keys = emptyList(), signedKeyList = null)
    private val uid = "series-editor-fixture"
    private val rule = "FREQ=DAILY;COUNT=3"
    private val day = LocalDate.of(2026, 11, 18)
    private val time = EventTime.AllDay(day, day.plusDays(1))
    private val content = EventContent("Fixture", time, recurrence = EventRecurrence(uid, rule), details = EventDetails())
    private fun wrap(body: String) = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:$uid\r\n" +
        "DTSTAMP:20261116T100000Z\r\n${body}END:VEVENT\r\nEND:VCALENDAR\r\n"
    private val clear = wrap("SEQUENCE:0\r\nDTSTART;VALUE=DATE:20261118\r\nDTEND;VALUE=DATE:20261119\r\nRRULE:$rule\r\n")
    private val secret = wrap("SUMMARY:Fixture\r\n")
    private val calendar = wrap("TRANSP:OPAQUE\r\nSTATUS:CONFIRMED\r\n")
    private fun part(type: Int, data: String, author: String = owner) = buildJsonObject {
        put("Type", type); put("Data", data); put("Signature", "synthetic"); put("Author", author)
    }
    private val row = JsonObject(ProtonPersonalEventUpdate.metadata(time) + buildJsonObject {
        put("ID", "master"); put("CalendarID", "calendar"); put("UID", uid); put("RRule", rule)
        put("SharedKeyPacket", "fixture"); put("IsOrganizer", 1); put("IsPersonalSingleEdit", false)
        put("Permissions", 1); put("CreateTime", 1); put("ModifyTime", 2)
        for (key in listOf("AttendeesEvents", "Attendees", "Notifications", "Exdates")) put(key, JsonArray(emptyList()))
        put("SharedEvents", JsonArray(listOf(part(3, "ciphertext"), part(2, clear))))
        put("CalendarEvents", JsonArray(listOf(part(2, calendar))))
    })
    private fun eligible(source: JsonObject = row, plaintext: String? = secret, author: String? = owner,
        decoded: EventContent = content) = personalSeriesEditorEligible(source, decoded, plaintext, author?.let { address.copy(email = it) })

    @Test fun acceptsOwnerSignedFiniteMasterWithOptionalBoundCalendarFragment() {
        assertTrue(eligible())
        assertTrue(eligible(JsonObject(row + ("CalendarEvents" to JsonArray(emptyList())))))
    }

    @Test fun onlyOneLocalAddressOfTheCurrentAccountMayMatchTheCalendarMember() {
        val member = buildJsonObject {
            put("CalendarID", "calendar"); put("AddressID", "address"); put("Flags", 1); put("Email", owner)
        }
        fun selected(members: List<JsonObject>, addresses: List<UserAddress> = listOf(address)) =
            personalSeriesEditorOwner(user, "calendar", buildJsonObject { put("Members", JsonArray(members)) }, addresses)
        assertEquals(address, selected(listOf(member)))
        assertNull(selected(listOf(member, member)))
        assertNull(selected(listOf(member), listOf(address.copy(userId = UserId("foreign")))))
        assertNull(selected(listOf(member), listOf(address.copy(enabled = false))))
        assertNull(selected(listOf(JsonObject(member + ("Flags" to JsonPrimitive(0))))))
        assertNull(selected(listOf(JsonObject(member + ("Email" to JsonPrimitive("other@example.invalid"))))))
        assertNull(selected(listOf(JsonObject(member + ("CalendarID" to JsonPrimitive("other"))))))
    }

    @Test fun requiresExplicitPersonalContextAndSupportedServiceMetadata() {
        for ((key, value) in listOf("IsOrganizer" to JsonPrimitive(0), "IsPersonalSingleEdit" to JsonPrimitive(true),
            "Attendees" to JsonArray(listOf(JsonPrimitive("guest"))), "RRule" to JsonPrimitive("FREQ=DAILY;COUNT=4"),
            "Exdates" to JsonArray(listOf(JsonPrimitive(0))), "RecurrenceID" to JsonPrimitive(0),
            "StartTime" to JsonPrimitive(1), "AddressID" to JsonPrimitive("foreign"), "InvitationExtension" to JsonNull)) {
            assertFalse(key, eligible(JsonObject(row + (key to value))))
        }
        assertFalse(eligible(JsonObject(row - "Attendees")))
        assertFalse(eligible(decoded = content.copy(recurrence = EventRecurrence(uid, "FREQ=WEEKLY;COUNT=3"))))
    }

    @Test fun bindsBothVerifiedSharedPartsAndTheOptionalCalendarPartToOneCurrentOwner() {
        assertFalse(eligible(plaintext = null))
        assertFalse(eligible(author = null))
        assertFalse(eligible(author = "other@example.invalid"))
        assertFalse(eligible(plaintext = secret.replace(uid, "other")))
        assertFalse(eligible(plaintext = secret.replace("SUMMARY:", "ATTENDEE:mailto:other@example.invalid\r\nSUMMARY:")))
        for (shared in listOf(listOf(part(2, clear), part(1, "ciphertext")),
            listOf(part(2, clear, "other@example.invalid"), part(3, "ciphertext")),
            listOf(part(2, clear.replace(rule, "FREQ=DAILY;COUNT=2")), part(3, "ciphertext")))) {
            assertFalse(eligible(JsonObject(row + ("SharedEvents" to JsonArray(shared)))))
        }
        for (personal in listOf(part(0, calendar), part(2, calendar, "other@example.invalid"),
            part(2, calendar.replace("20261116", "20261115")), part(2, calendar.replace("TRANSP:OPAQUE", "X-FUTURE:test")))) {
            assertFalse(eligible(JsonObject(row + ("CalendarEvents" to JsonArray(listOf(personal))))))
        }
    }

    @Test fun displayEvidenceDoesNotChangeHistoricalRemoteVersionEquality() {
        val before = RemoteChange.Upsert(EventId("master"), Revision("revision"), content)
        assertFalse(before.personalSeriesEditorEligible)
        val attested = before.copy(personalSeriesEditorEligible = true)
        assertEquals(before, attested)
        assertEquals(before.hashCode(), attested.hashCode())
        assertTrue(attested.copy(content = content.copy()).personalSeriesEditorEligible)
        assertFalse(attested.copy(eventId = EventId("other")).personalSeriesEditorEligible)
        assertFalse(attested.copy(revision = Revision("new")).personalSeriesEditorEligible)
        assertFalse(attested.copy(content = content.copy(title = "Changed")).personalSeriesEditorEligible)
        assertNotEquals(before, attested.copy(revision = Revision("new")))
        assertNotEquals(before, attested.copy(content = content.copy(title = "Changed")))
    }
}
