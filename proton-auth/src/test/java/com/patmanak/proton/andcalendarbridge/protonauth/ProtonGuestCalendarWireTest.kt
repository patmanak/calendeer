// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import kotlinx.serialization.json.*
import com.patmanak.proton.andcalendarbridge.sync.*
import java.time.Instant
import java.time.ZoneOffset
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ProtonGuestCalendarWireTest {
    private val token = "1".repeat(40)
    private fun info(status: JsonArray) = buildJsonObject {
        put("Code", 1000); put("MoreAttendees", 0); put("Attendees", status)
    }
    private val guests = buildJsonArray { add(buildJsonObject {
        put("ID", "guest-id"); put("Token", token); put("Status", 0); put("UpdateTime", 0); put("Comment", JsonNull)
    }) }

    @Test fun signedParticipantMustAccountForAllStatusRowsInBothViews() {
        val row = buildJsonObject { put("AttendeesInfo", info(guests)); put("Attendees", guests) }
        assertTrue(ProtonGuestCalendarWire.statusMatches(row, token))
        assertFalse(ProtonGuestCalendarWire.statusMatches(row, "2".repeat(40)))
        assertFalse(ProtonGuestCalendarWire.statusMatches(row, null))
        assertFalse(ProtonGuestCalendarWire.statusMatches(JsonObject(row + ("Attendees" to JsonArray(emptyList()))), token))
        val partial = JsonObject(info(guests) + ("MoreAttendees" to JsonPrimitive(1)))
        assertFalse(ProtonGuestCalendarWire.statusMatches(JsonObject(row + ("AttendeesInfo" to partial)), token))
    }

    @Test fun absentEvidenceCannotEstablishAnEmptyGuestList() {
        assertFalse(ProtonGuestCalendarWire.statusMatches(JsonObject(emptyMap()), null))
        assertTrue(ProtonGuestCalendarWire.statusMatches(buildJsonObject {
            put("AttendeesInfo", info(JsonArray(emptyList())))
        }, null))
    }

    @Test fun readOnlyParticipantMetadataMustHaveItsDocumentedType() {
        val base = guests.single().jsonObject
        fun matches(vararg fields: Pair<String, JsonElement>) = ProtonGuestCalendarWire.statusMatches(
            buildJsonObject { put("AttendeesInfo", info(JsonArray(listOf(JsonObject(base + fields.toMap()))))) }, token)
        assertTrue(matches("UpdateTime" to JsonNull))
        assertTrue(matches("UpdateTime" to JsonPrimitive(42)))
        assertFalse(matches("UpdateTime" to JsonPrimitive("42")))
        assertFalse(matches("UpdateTime" to JsonPrimitive(-1)))
        assertFalse(matches("ID" to JsonPrimitive(42)))
        assertFalse(matches("ID" to JsonPrimitive("")))
        assertFalse(matches("Role" to JsonPrimitive(1)))
    }

    @Test fun toleratesOneEmptyAuxiliaryArrayWhenTheCompleteRosterConfirmsTheSignedGuest() {
        val empty = JsonArray(emptyList())
        val populated = JsonArray(listOf(JsonPrimitive("preserve")))
        val extra = "FixtureMetadata"
        fun person(value: JsonElement, name: String = extra) =
            JsonObject(guests.single().jsonObject + (name to value))
        fun row(legacy: JsonObject?, actual: JsonObject?) = buildJsonObject {
            if (legacy != null) put("Attendees", JsonArray(listOf(legacy)))
            if (actual != null) put("AttendeesInfo", info(JsonArray(listOf(actual))))
        }
        val second = JsonObject(person(empty) + ("Extra" to empty))
        val answered = JsonObject(person(empty) + ("Status" to JsonPrimitive(3)))
        val over = person(JsonArray(List(17) { JsonPrimitive(0) }))
        val compact = JsonObject(guests.single().jsonObject - setOf("ID", "UpdateTime", "Comment"))
        val otherId = JsonObject(person(empty) + ("ID" to JsonPrimitive("different")))
        val newTime = JsonObject(person(empty) + ("UpdateTime" to JsonPrimitive(1)))
        for (allowed in listOf(row(person(empty), person(empty)), row(null, person(empty)), row(compact, person(empty)), row(person(empty), compact),
            row(person(empty), newTime), row(person(empty), guests.single().jsonObject))) {
            assertTrue(ProtonGuestCalendarWire.statusMatches(allowed, token))
        }
        for (invalid in listOf(row(person(populated), person(populated)), row(person(empty), person(populated)), row(person(empty), person(empty, "Different")),
            row(person(empty), null), row(person(empty), otherId), row(second, second), row(answered, answered),
            row(person(JsonNull), person(JsonNull)), row(over, over))) {
            assertFalse(ProtonGuestCalendarWire.statusMatches(invalid, token))
        }
        assertFalse(ProtonGuestCalendarWire.statusMatches(row(compact, person(populated)), token))
    }

    @Test fun addingAFirstGuestPromotesOwnedSourcePreservingSequenceAndOtherSignedFields() {
        val stamp = Instant.parse("2026-11-18T09:22:00Z")
        val uid = "fixture@example.invalid"
        val email = "owner@example.invalid"
        val guest = "guest@example.invalid"
        val content = EventContent("Meeting", EventTime.Timed(stamp.plusSeconds(300), stamp.plusSeconds(600), ZoneOffset.UTC),
            "First line\nSecond line", "Office")
        val split = ProtonSimpleEventSerializer.serialize(uid, stamp, content)
        val clear = ProtonGuestEventPart(split.clearShared, uid, GuestPartition.CLEAR)
        val secret = ProtonGuestEventPart(split.encryptedShared, uid, GuestPartition.SECRET)
        val source = guestMergedCalendar(listOf(clear, secret), email)
        assertEquals(content.title, biweekly.Biweekly.parse(source).first().events.single().summary.value)
        val now = stamp.plusSeconds(1)
        val proposed = listOf(ProtonGuestEventPart(clear.updated(now, email), uid, GuestPartition.CLEAR),
            ProtonGuestEventPart(secret.updated(now), uid, GuestPartition.SECRET),
            ProtonGuestEventPart(guestAttendeeFragment(uid, now, guest, token), uid, GuestPartition.GUEST))
        val edited = biweekly.Biweekly.parse(guestMergedCalendar(proposed)).first().events.single()
        assertEquals(0, edited.sequence.value)
        assertEquals(email, edited.organizer.email)
        assertEquals(guest, edited.attendees.single().email)
        assertEquals(token, edited.attendees.single().getParameter("X-PM-TOKEN"))
        assertNull(edited.attendees.single().commonName)
        assertThrows(IllegalArgumentException::class.java) { ProtonGuestEventPart(
            split.clearShared.replace("END:VEVENT", "ATTENDEE:mailto:foreign@example.invalid\r\nEND:VEVENT"), uid, GuestPartition.CLEAR) }
        assertThrows(IllegalArgumentException::class.java) { clear.updated(stamp, email) }
    }

    @Test fun permitBindsToOneCalendarEventAndOneAuthenticatedExchange() {
        val scope = "https://calendar-api.proton.me/calendar/v1/test/events/sync".toHttpUrl()
        fun part(type: Int) = buildJsonObject { put("Type", type); put("Data", "YQ=="); put("Signature", "signature") }
        val source = buildJsonObject { put("ID", "event"); put("Notifications", JsonArray(emptyList())) }
        val request = ProtonGuestCalendarWire.request(source, "member", listOf(part(2), part(3)), null,
            part(3), "guest@example.invalid", token, "YQ==")
        assertThrows(ProtonSingleDispatchDenied::class.java) { ProtonGuestCalendarWire.dispatchBytes("foreign", request) }
        val permit = ProtonGuestCalendarDispatchAttempt(scope, "session", "event", request) { true }
        val call = Request.Builder().url(scope).put(permit.requestBody).tag(ProtonGuestCalendarDispatchAttempt::class.java, permit)
            .header("Authorization", "Bearer synthetic").header("x-pm-uid", "session").build()
        assertFalse(permit.exchange(call))
        assertTrue(permit.enter(call))
        assertFalse(permit.enter(call))
        assertTrue(permit.exchange(call))
        val forbid = Response.Builder().request(call).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden")
            .body("".toResponseBody()).build()
        permit.capture(forbid.newBuilder().request(call.newBuilder().url(scope.newBuilder().addPathSegment("foreign").build()).build()).build())
        assertEquals(GuestCalendarSubmission.INSPECT, permit.outcome)
        permit.capture(forbid)
        assertEquals(GuestCalendarSubmission.REJECTED, permit.outcome)
        assertFalse(permit.exchange(call))
        val sink = Buffer()
        permit.requestBody.writeTo(sink)
        assertEquals(request.toString(), sink.readUtf8())
        assertThrows(ProtonSingleDispatchDenied::class.java) { permit.requestBody.writeTo(sink) }
        val rebound = ProtonGuestCalendarDispatchAttempt(scope, "other-session", "event", request) { true }
        val other = call.newBuilder().put(rebound.requestBody).build()
        assertTrue(rebound.enter(other))
        assertFalse(rebound.exchange(other))
    }

    @Test fun onlyAnUnambiguousRefusalCanBlockReadback() {
        val failure = """{"Code":1001,"Responses":[{"Index":0,"Response":{"Code":2011,"Error":"fixture"}}]}"""
        assertEquals(GuestCalendarSubmission.REJECTED, guestCalendarResponse(failure))
        assertEquals(GuestCalendarSubmission.REJECTED, guestCalendarResponse("""{"Code":2001,"Error":"fixture"}"""))
        for (ambiguous in listOf(failure.replace("2011", "1000"), failure.replace("2011", "1001"),
            failure.replace("2011", "0"), failure.replace("2011", "2011,\"Code\":1000"),
            failure.replace("\"Index\":0", "\"Index\":1"), failure.replace("\"Error\":\"fixture\"", "\"Event\":{}"),
            failure.replace("}]}", "},{\"Index\":1,\"Response\":{\"Code\":2011}}]}"), "")) {
            assertEquals(GuestCalendarSubmission.INSPECT, guestCalendarResponse(ambiguous))
        }
    }
}
