// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import biweekly.Biweekly
import com.patmanak.proton.andcalendarbridge.sync.*
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.proton.core.crypto.common.context.CryptoContext
import me.proton.core.crypto.common.keystore.*
import me.proton.core.key.domain.*
import me.proton.core.key.domain.entity.key.*
import me.proton.core.key.domain.entity.keyholder.KeyHolderContext
import me.proton.core.network.domain.session.SessionId
import me.proton.core.user.domain.entity.UserAddress

/** No account, service or network. Reports only fixture stages. */
internal object ProtonGuestCalendarCryptoProbe {
    suspend fun verify(crypto: CryptoContext, owner: UserAddress, calendarKey: PublicKey, scope: CalendarScope,
        metadata: JsonObject, bootstrap: JsonObject): String {
        val stamp = Instant.parse("2026-11-18T09:00:00Z")
        val eventId = EventId("synthetic-event")
        val uid = "guest-fixture@example.invalid"
        val session = CatalogSession(owner.userId, SessionId("synthetic-session"))
        val recipient = "guest@example.invalid"
        val pgp = crypto.pgpCrypto
        val secret = pgp.generateNewToken()
        var stage = "CREATE"
        try {
            val guestKey = PrivateKey(pgp.generateNewPrivateKey("guest", "example.invalid", secret), true,
                passphrase = PlainByteArray(secret).encrypt(crypto.keyStoreCrypto))
            val guest = InternalGuestMailRecipient(recipient, guestKey.publicKey(crypto))
            val time = EventTime.Timed(stamp.plusSeconds(7200), stamp.plusSeconds(10800), ZoneOffset.UTC)
            val content = EventContent("Synthetic", time)
            val parts = ProtonSimpleEventEncryptor(crypto).prepare(uid, stamp, content,
                owner.keys.single().privateKey, calendarKey).event
            val empty = JsonArray(emptyList())
            fun authored(parts: JsonArray) = JsonArray(parts.map { JsonObject(it.jsonObject + ("Author" to JsonPrimitive(owner.email))) })
            var row = JsonObject(ProtonPersonalEventUpdate.metadata(time) + buildJsonObject {
                put("ID", eventId.value); put("UID", uid); put("CalendarID", scope.calendar.value)
                put("SharedEventID", "shared-fixture"); put("SharedKeyPacket", parts.string("SharedKeyPacket"))
                put("IsOrganizer", 1); put("Permissions", 3); put("IsPersonalSingleEdit", false)
                put("CreateTime", 1); put("ModifyTime", 1); put("AttendeesEvents", empty)
                put("Exdates", empty); put("Attendees", empty); put("CalendarEvents", empty)
                put("Notifications", empty); put("Color", JsonNull); put("SharedEvents", authored(parts.array("SharedEventContent")))
            })
            val calendar = ProtonGuestCalendar(crypto) { listOf(owner) }
            for (add in listOf(true, false)) {
                val method = if (add) "REQUEST" else "CANCEL"
                stage = method + "_PREPARE"
                calendar.prepare(session, scope, eventId, row.revision(bootstrap), uid, metadata, bootstrap, row, guest,
                    recipient, add, stamp.plusSeconds(if (add) 10 else 20)).use { prepared ->
                    val event = prepared.request.array("Events").single().jsonObject.obj("Event")
                    val attachment = requireNotNull(prepared.attachment.bytesForEncryption())
                    try {
                        val ics = Biweekly.parse(attachment.decodeToString()).first()
                        check(ics.method.value == method && ics.events.single().uid.value == uid)
                        val keyProperty = ics.events.single().getExperimentalProperty("X-PM-SESSION-KEY")
                        if (add) {
                            stage = "UNWRAP_GUEST_KEY"
                            val packet = event.array("AddedProtonAttendees").single().jsonObject.string("AddressKeyPacket")
                            val invited = event.array("AttendeesEventContent").single().jsonObject
                            KeyHolderContext(crypto, PrivateKeyRing(crypto, listOf(guestKey)), PublicKeyRing(emptyList())).use { keys ->
                                keys.decryptSessionKey(Base64.getDecoder().decode(packet)).use { key ->
                                    check(key.key.contentEquals(Base64.getDecoder().decode(keyProperty.value)))
                                    val bytes = pgp.decryptData(Base64.getDecoder().decode(invited.string("Data")), key)
                                    try {
                                        check(pgp.verifyText(bytes.decodeToString(), invited.string("Signature"), owner.keys.single().privateKey.publicKey(crypto).key))
                                        check(Biweekly.parse(bytes.decodeToString()).first().events.single().attendees.single().email == recipient)
                                    } finally { bytes.fill(0) }
                                }
                            }
                        } else check(keyProperty == null && event.array("RemovedAttendeeAddresses").single().jsonPrimitive.content == recipient)
                    } finally { attachment.fill(0) }
                    stage = method + "_INSPECT"
                    val next = JsonObject(row + mapOf(
                        "ModifyTime" to JsonPrimitive(row.number("ModifyTime") + 1),
                        "SharedEvents" to authored(event.array("SharedEventContent")),
                        "AttendeesEvents" to authored(event["AttendeesEventContent"]?.jsonArray ?: empty),
                        "Attendees" to event.array("Attendees")
                    ))
                    suspend fun inspect(actual: JsonObject) = calendar.inspect(session, scope, eventId, uid, row,
                        prepared.request, metadata, bootstrap, actual)
                    check(inspect(row) == null && inspect(next)?.content == prepared.after)
                    check(inspect(JsonObject(next + ("SharedEventID" to JsonPrimitive("foreign-shared")))) == null)
                    if (add) check(inspect(JsonObject(next + ("Attendees" to empty))) == null)
                    row = next
                }
            }
            return "VERIFIED"
        } catch (cancelled: CancellationException) { throw cancelled }
          catch (_: Exception) { return stage }
        finally { secret.fill(0) }
    }
}
