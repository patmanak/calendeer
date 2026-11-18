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
    fun mail(capsule: GuestDeliveryCapsule) = protector.open(capsule.mail).encodeToByteArray()
    fun calendar(capsule: GuestDeliveryCapsule) = Json.parseToJsonElement(protector.open(capsule.calendar)).jsonObject
    fun proof(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, actual: RemoteChange.Upsert, retained: String?): String {
        val expected = buildJsonObject {
            put("kind", "guest-readback-v1"); put("identity", identity(source))
            put("context", digest(capsule.context)); put("revision", actual.revision.value)
        }
        if (retained == null) return protector.seal(expected.toString())
        require(Json.parseToJsonElement(protector.open(retained)) == expected)
        return retained
    }

    private fun identity(s: GuestDeliverySource) = buildJsonArray {
        add(s.scope.account.value); add(s.scope.calendar.value); add(s.scope.generation)
        add(s.attempt.value); add(s.local.value); add(s.event.value); add(s.revision.value)
        add(s.recipient); add(s.method.name); add(s.title); add(s.timestamp.epochSecond)
    }
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
}
