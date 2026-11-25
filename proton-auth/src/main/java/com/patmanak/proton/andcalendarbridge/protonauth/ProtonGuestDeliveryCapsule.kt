// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*
import java.security.MessageDigest
import kotlinx.serialization.json.*

/** Cross-bind both independently encrypted requests to a single original organizer intent. */
internal class ProtonGuestDeliveryCapsule(private val protector: EventPayloadProtector) {
    fun seal(source: GuestDeliverySource, snapshot: JsonObject, mail: String, calendar: JsonObject): GuestDeliveryCapsule {
        require(mail.length in 1..1_048_576 && calendar.toString().length in 1..1_048_576)
        val m = protector.seal(mail)
        val c = protector.seal(calendar.toString())
        val context = buildJsonObject {
            put("kind", "guest-pair-v1"); put("identity", identity(source)); put("source", snapshot)
            put("mail", digest(m)); put("calendar", digest(c))
        }
        return GuestDeliveryCapsule(protector.seal(context.toString()), m, c)
    }
    fun open(source: GuestDeliverySource, capsule: GuestDeliveryCapsule): JsonObject {
        val value = Json.parseToJsonElement(protector.open(capsule.context)).jsonObject
        require(value.string("kind") == "guest-pair-v1" && value["identity"] == identity(source) &&
            value.string("mail") == digest(capsule.mail) && value.string("calendar") == digest(capsule.calendar))
        return value.obj("source")
    }
    fun restore(owner: PersonalUpdateAttemptIdentity, capsule: GuestDeliveryCapsule): GuestDeliverySource {
        val fields = Json.parseToJsonElement(protector.open(capsule.context)).jsonObject.getValue("identity").jsonArray
        require(fields.size == 11)
        val source = GuestDeliverySource(owner.scope, owner.id, owner.localIntentId, owner.eventId, owner.baseRevision,
            fields[7].jsonPrimitive.content, GuestMailMethod.valueOf(fields[8].jsonPrimitive.content),
            fields[9].jsonPrimitive.content, java.time.Instant.ofEpochSecond(fields[10].jsonPrimitive.long))
        open(source, capsule)
        return source
    }
    fun mail(capsule: GuestDeliveryCapsule) = protector.open(capsule.mail).encodeToByteArray()
    fun calendar(capsule: GuestDeliveryCapsule) = Json.parseToJsonElement(protector.open(capsule.calendar)).jsonObject
    fun proof(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, actual: RemoteChange.Upsert, retained: String?): String {
        val legacy = buildJsonObject {
            put("kind", "guest-readback-v1"); put("identity", identity(source))
            put("context", digest(capsule.context)); put("revision", actual.revision.value)
        }
        val organizer = requireNotNull(actual.content.details?.organizer)
        val expected = JsonObject(legacy + mapOf(
            "kind" to JsonPrimitive("guest-readback-v2"), "email" to JsonPrimitive(organizer.email),
            "name" to JsonPrimitive(organizer.name), "content" to JsonPrimitive(contentHash(actual.content))))
        if (retained == null) return protector.seal(expected.toString())
        val decoded = Json.parseToJsonElement(protector.open(retained))
        require(decoded == expected || decoded == legacy)
        return retained
    }

    fun restoreEvidence(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, protectedProof: String,
        expected: EventContent): GuestCalendarEvidence? {
        open(source, capsule)
        val data = Json.parseToJsonElement(protector.open(protectedProof)).jsonObject
        if (data.string("kind") != "guest-readback-v2") return null
        val details = requireNotNull(expected.details)
        val organizer = EventPerson(data.string("email"), data.getValue("name").jsonPrimitive.content)
        require(details.organizer == null || details.organizer == organizer)
        val revision = Revision(data.string("revision"))
        require(revision != source.revision)
        val change = RemoteChange.Upsert(source.event, revision, expected.copy(details = details.copy(organizer = organizer)),
            guestOrganizerEditorEligible = true)
        proof(source, capsule, change, protectedProof)
        return GuestCalendarEvidence(source.scope, source.event, revision, protectedProof, change)
    }

    private fun contentHash(content: EventContent): String {
        val time = content.time as EventTime.Timed
        val details = requireNotNull(content.details)
        val organizer = requireNotNull(details.organizer)
        val guest = details.attendees.singleOrNull()
        require(content.recurrence == null && details.attendees.size <= 1)
        return digest(buildJsonArray {
            add(content.title); add(content.description); add(content.location); add(JsonPrimitive(content.colorRgb))
            add(time.start.toString()); add(time.end.toString()); add(time.zone.id)
            add(organizer.email); add(organizer.name)
            add(buildJsonArray { details.reminders.forEach { add(it.minutesBefore) } })
            if (guest != null) {
                add(guest.person.email); add(guest.person.name); add(guest.role.name); add(guest.status.name)
            }
        }.toString())
    }

    private fun identity(s: GuestDeliverySource) = buildJsonArray {
        add(s.scope.account.value); add(s.scope.calendar.value); add(s.scope.generation)
        add(s.attempt.value); add(s.local.value); add(s.event.value); add(s.revision.value)
        add(s.recipient); add(s.method.name); add(s.title); add(s.timestamp.epochSecond)
    }
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
}
