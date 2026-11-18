// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ProtonDetachedEventUpdateTest {
    @Test fun existingChildIdAndKeyPacketStayBoundAcrossAllPersonalFlagTransitions() {
        val f = PersonalSubmissionFixture()
        val time = f.intent.base.content.time as EventTime.Timed
        val slot = RecurrencePoint.Timed(time.start)
        val before = f.intent.base.content.copy(recurrence = EventRecurrence(f.originalRow.string("UID"), original = slot))
        for (priorFlag in listOf(false, true)) for (sharedChange in listOf(false, true)) {
            val after = if (sharedChange) before.copy(title = "Edited") else before.copy(colorRgb = 0x415df0)
            val original = JsonObject(f.originalRow + mapOf("RecurrenceID" to JsonPrimitive(slot.instant.epochSecond),
                "IsPersonalSingleEdit" to JsonPrimitive(priorFlag)))
            val parts = ProtonTimestampedSharedPersonal(original, f.fragments.clearSharedPart, f.fragments.encryptedSharedPart, true)
            val request = ProtonDetachedEventUpdate.request(parts, f.context, before, after)
            val operation = request.array("Events").single().jsonObject
            assertEquals(original["ID"], operation["ID"])
            val event = operation.obj("Event")
            assertFalse("SharedKeyPacket" in event)
            assertEquals(if (priorFlag && sharedChange) JsonPrimitive(false) else null, event["IsPersonalSingleEdit"])
            assertArrayEquals(request.toString().toByteArray(), ProtonDetachedEventUpdate.dispatchBytes(request.toString()))
            val actual = JsonObject(original + mapOf("ModifyTime" to JsonPrimitive(5), "Color" to event.getValue("Color"),
                "IsPersonalSingleEdit" to JsonPrimitive(priorFlag && !sharedChange),
                "SharedEvents" to JsonArray(listOf(parts.clearSharedPart, parts.encryptedSharedPart))))
            assertTrue(ProtonDetachedEventUpdate.matches(parts, actual, before, after))
            assertFalse(ProtonDetachedEventUpdate.matches(parts, JsonObject(actual + ("SharedKeyPacket" to JsonPrimitive("other"))), before, after))
            assertFalse(ProtonDetachedEventUpdate.matches(parts, JsonObject(actual + ("ID" to JsonPrimitive("other"))), before, after))
            assertFalse(ProtonDetachedEventUpdate.matches(parts, JsonObject(actual + ("IsPersonalSingleEdit" to JsonPrimitive(!(priorFlag && !sharedChange)))), before, after))
        }
    }
}
