// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*
import kotlinx.serialization.json.*
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** Web's existing-single UPDATE reuses the child ID and only sends the personal flag to clear it. */
internal object ProtonDetachedEventUpdate {
    fun flatRow(row: JsonObject, content: EventContent): JsonObject {
        require(content.recurrence?.original != null && content.recurrence?.rule == null)
        qualifySeriesRemovalRow(row, content)
        return JsonObject(row + mapOf("RecurrenceID" to JsonNull, "IsPersonalSingleEdit" to JsonPrimitive(false)))
    }

    private fun clearPersonalFlag(row: JsonObject, before: EventContent, after: EventContent): Boolean {
        require(before.recurrence == after.recurrence && before.description == after.description && before.location == after.location)
        val personalOnly = ProtonOccurrenceInviteFields.personalOnly(before, after)
        return row["IsPersonalSingleEdit"] == JsonPrimitive(true) && !personalOnly
    }

    fun request(parts: ProtonTimestampedSharedPersonal, context: JsonObject, before: EventContent, after: EventContent): JsonObject {
        val original = parts.originalRow
        val flat = flatRow(original, before)
        val request = ProtonPersonalEventUpdate.request(flat, parts.clearSharedPart, parts.encryptedSharedPart,
            parts.changed, context, before.copy(recurrence = null), after.copy(recurrence = null), parts.defaults, parts.calendarPart)
        return if (clearPersonalFlag(original, before, after)) request
        else withEvent(request) { JsonObject(it - "IsPersonalSingleEdit") }
    }

    fun matches(parts: ProtonTimestampedSharedPersonal, row: JsonObject, before: EventContent, after: EventContent): Boolean {
        val original = parts.originalRow
        val flag = if (clearPersonalFlag(original, before, after)) JsonPrimitive(false) else original.getValue("IsPersonalSingleEdit")
        return row["IsPersonalSingleEdit"] == flag && row["RecurrenceID"] == original.getValue("RecurrenceID") &&
            ProtonPersonalEventUpdate.matchesReadback(flatRow(original, before), parts.clearSharedPart, parts.encryptedSharedPart,
                flatRow(row, after), before.copy(recurrence = null), after.copy(recurrence = null), parts.defaults, parts.calendarPart)
    }

    private fun withEvent(root: JsonObject, change: (JsonObject) -> JsonObject): JsonObject {
        val operation = root.array("Events").single().jsonObject
        return JsonObject(root + ("Events" to JsonArray(listOf(JsonObject(operation + ("Event" to change(operation.obj("Event"))))))))
    }

    fun dispatchBytes(payload: String): ByteArray = try {
        require(payload.length <= PersonalEditPreparation.MAX_PAYLOAD_BYTES && UniqueJsonKeys(payload).validate())
        val root = Json.parseToJsonElement(payload).jsonObject
        val view = withEvent(root) {
            require("IsPersonalSingleEdit" !in it || it["IsPersonalSingleEdit"] == JsonPrimitive(false))
            JsonObject(it + ("IsPersonalSingleEdit" to JsonPrimitive(false)))
        }
        personalEventUpdateOnlyBytes(view.toString()).fill(0)
        val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(payload))
        require(encoded.remaining() <= PersonalEditPreparation.MAX_PAYLOAD_BYTES)
        ByteArray(encoded.remaining()).also { encoded.get(it) }
    } catch (_: Exception) { throw ProtonSingleDispatchDenied() }
}
