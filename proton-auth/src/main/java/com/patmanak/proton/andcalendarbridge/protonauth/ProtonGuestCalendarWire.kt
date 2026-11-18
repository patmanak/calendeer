// SPDX-License-Identifier: GPL-3.0-only
// Same-calendar organizer UPDATE from Proton Calendar EditCreateEventUseCase and Web formatData.
package com.patmanak.proton.andcalendarbridge.protonauth

import java.util.Base64
import kotlinx.serialization.json.*

internal object ProtonGuestCalendarWire {
    private val empty = JsonArray(emptyList())
    private val tokenFormat = Regex("[a-f0-9]{40}")
    private val guestViews = setOf("Attendees", "AttendeesInfo", "AttendeesEvents", "IsProtonProtonInvite")
    private val baseFields = setOf("Permissions", "IsOrganizer", "IsBreakingChange", "IsPersonalSingleEdit",
        "Notifications", "Color", "VideoConferencingData", "SharedEventContent")
    private val addFields = setOf("AttendeesEventContent", "AddedProtonAttendees", "Attendees")
    private val removeFields = setOf("RemovedAttendeeAddresses", "Attendees")
    private val statusFields = setOf("ID", "Token", "Status", "UpdateTime", "Comment")
    private fun validStatusId(value: JsonElement?) =
        value == null || value is JsonPrimitive && value.isString && value.content.length in 1..1024 &&
            value.content.none { it.isWhitespace() || it.isISOControl() }
    private fun validUpdateTime(value: JsonElement?) = value == null || value == JsonNull ||
        value is JsonPrimitive && !value.isString && value.longOrNull?.let { it >= 0 } == true
    fun statusMatches(row: JsonObject, token: String?): Boolean = try {
        val views = listOfNotNull(row["Attendees"]?.takeUnless { it == JsonNull }?.jsonArray,
            row["AttendeesInfo"]?.takeUnless { it == JsonNull }?.jsonObject?.let { info ->
                require(info.keys.all { it in setOf("Attendees", "MoreAttendees", "Code") } &&
                    info.number("MoreAttendees") == 0L && ("Code" !in info || info.number("Code") == 1000L))
                info.array("Attendees")
            })
        val ordinary = views.isNotEmpty() && views.all { rows ->
            if (token == null) rows.isEmpty() else rows.singleOrNull()?.jsonObject?.let { status ->
                validStatusId(status["ID"]) && validUpdateTime(status["UpdateTime"]) &&
                    status.string("Token") == token && status.number("Status") == 0L &&
                    (status["Comment"] == null || status["Comment"] == JsonNull)
            } == true
        }
        ordinary && (token == null || compatibleParticipantViews(views, row["AttendeesInfo"] is JsonObject))
    } catch (_: Exception) { false }

    /** AttendeesInfo supersedes the deprecated Attendees projection. Both bind the same pending token when present.
     * Readback checks exact signed packets separately. No auxiliary value supplies identity, status or rights.
     */
    private fun compatibleParticipantViews(views: List<JsonArray>, hasFullView: Boolean): Boolean {
        val records = views.map { it.single().jsonObject }
        if (records.mapNotNull { it["ID"] }.distinct().size > 1) return false
        val extras = records.map { it - statusFields }
        if (extras.all { it.isEmpty() }) return true
        if (!hasFullView) return false
        val extension = extras.flatMap { it.entries }.distinct().singleOrNull() ?: return false
        if (extension.key.length !in 1..128 || extension.key.any { it.isISOControl() }) return false
        val values = extension.value as? JsonArray ?: return false
        return values.isEmpty()
    }

    fun qualify(row: JsonObject) {
        require(row.toString().length <= 2_000_000)
        require(row.string("SharedEventID").matches(Regex("[A-Za-z0-9_+/=-]{1,512}")))
        require(row.number("FullDay") == 0L)
        if (row["IsProtonProtonInvite"] != null && row["IsProtonProtonInvite"] != JsonNull)
            require(row.number("IsProtonProtonInvite") in 0L..1L)
        require(row.array("AttendeesEvents").size <= 1)
        row.array("AttendeesEvents").forEach {
            val part = it.jsonObject
            require(part.keys == setOf("Type", "Data", "Signature", "Author") && part.number("Type") == 3L)
        }
        val flat = JsonObject(row - guestViews + mapOf("Attendees" to empty, "AttendeesEvents" to empty))
        ProtonPersonalEventWire.qualify(flat)
    }

    fun request(original: JsonObject, member: String, shared: List<JsonObject>, calendarPart: JsonObject?,
        guestPart: JsonObject?, address: String, token: String?, keyPacket: String?): JsonObject {
        val add = guestPart != null
        require(add == (token != null) && add == (keyPacket != null))
        return buildJsonObject {
            put("MemberID", member); put("IsImport", 0)
            putJsonArray("Events") { add(buildJsonObject {
                put("ID", original.string("ID"))
                putJsonObject("Event") {
                    put("Permissions", 1); put("IsOrganizer", 1); put("IsBreakingChange", 0); put("IsPersonalSingleEdit", false)
                    put("Notifications", original.getValue("Notifications")); put("Color", original["Color"] ?: JsonNull)
                    put("VideoConferencingData", JsonNull); put("SharedEventContent", JsonArray(shared))
                    if (calendarPart != null) put("CalendarEventContent", JsonArray(listOf(calendarPart)))
                    if (add) {
                        put("AttendeesEventContent", JsonArray(listOf(requireNotNull(guestPart))))
                        putJsonArray("Attendees") { add(buildJsonObject { put("Token", token); put("Status", 0); put("Comment", JsonNull) }) }
                        putJsonArray("AddedProtonAttendees") { add(buildJsonObject { put("Email", address); put("AddressKeyPacket", keyPacket) }) }
                    } else {
                        put("Attendees", empty); put("RemovedAttendeeAddresses", JsonArray(listOf(JsonPrimitive(address))))
                    }
                }
            }) }
        }.also { dispatchBytes(original.string("ID"), it).fill(0) }
    }

    fun dispatchBytes(id: String, root: JsonObject): ByteArray = try {
        require(id.isNotBlank() && root.keys == setOf("MemberID", "IsImport", "Events") &&
            root.string("MemberID").isNotBlank() && root.number("IsImport") == 0L)
        val op = root.array("Events").single().jsonObject
        require(op.keys == setOf("ID", "Event") && op.string("ID") == id)
        val event = op.obj("Event")
        val add = "AddedProtonAttendees" in event
        val guest = if (add) addFields else removeFields
        val wanted = baseFields + guest
        require(event.keys == wanted || event.keys == wanted + "CalendarEventContent")
        val base = JsonObject(event - guest)
        val baseline = JsonObject(root + ("Events" to JsonArray(listOf(JsonObject(op + ("Event" to base))))))
        personalEventUpdateOnlyBytes(baseline.toString()).fill(0)
        val address = if (add) {
            val part = event.array("AttendeesEventContent").single().jsonObject
            require(part.keys == setOf("Type", "Data", "Signature") && part.number("Type") == 3L &&
                part.string("Signature").isNotBlank() && Base64.getDecoder().decode(part.string("Data")).isNotEmpty())
            val status = event.array("Attendees").single().jsonObject
            require(status.keys == setOf("Token", "Status", "Comment") && status.string("Token").matches(tokenFormat) &&
                status.number("Status") == 0L && status["Comment"] == JsonNull)
            val added = event.array("AddedProtonAttendees").single().jsonObject
            require(added.keys == setOf("Email", "AddressKeyPacket") &&
                Base64.getDecoder().decode(added.string("AddressKeyPacket")).isNotEmpty())
            added.string("Email")
        } else {
            require(event.array("Attendees").isEmpty())
            event.array("RemovedAttendeeAddresses").single().jsonPrimitive.also { require(it.isString) }.content
        }
        require(address.length in 3..254 && address.count { it == '@' } == 1 &&
            address.all { it.code in 33..126 && it !in "<>,;\"\\?#%" })
        root.toString().toByteArray().also { require(it.size <= 2_000_000) }
    } catch (_: Exception) { throw ProtonSingleDispatchDenied() }

    fun matches(source: JsonObject, current: JsonObject, root: JsonObject, author: String): Boolean = try {
        val id = source.string("ID")
        dispatchBytes(id, root).fill(0)
        qualify(current)
        val event = root.array("Events").single().jsonObject.obj("Event")
        val changed = guestViews + setOf("SharedEvents", "CalendarEvents", "LastEditTime", "ModifyTime")
        fun signed(name: String, field: String) =
            (event[name]?.jsonArray ?: empty).map { JsonObject(it.jsonObject + ("Author" to JsonPrimitive(author))) }
                .sortedBy { it.number("Type") } == current.array(field).map { it.jsonObject }.sortedBy { it.number("Type") }
        val token = event.array("Attendees").singleOrNull()?.jsonObject?.string("Token")
        JsonObject(source - changed) == JsonObject(current - changed) && current.number("ModifyTime") >= source.number("ModifyTime") &&
            editClockMatches(source, current) && signed("SharedEventContent", "SharedEvents") && signed("CalendarEventContent", "CalendarEvents") &&
            signed("AttendeesEventContent", "AttendeesEvents") && statusMatches(current, token)
    } catch (_: Exception) { false }

    private fun editClockMatches(source: JsonObject, current: JsonObject) =
        ("LastEditTime" in current) == ("LastEditTime" in source) &&
            ("LastEditTime" !in current || current.number("LastEditTime") >= source.number("LastEditTime") &&
                (current["LastEditTime"] == source["LastEditTime"] || current["LastEditTime"] == current["ModifyTime"]))
}
