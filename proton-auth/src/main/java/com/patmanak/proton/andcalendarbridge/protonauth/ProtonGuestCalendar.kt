// SPDX-License-Identifier: GPL-3.0-only
// Organizer, token and shared-key handling based on Proton Android Calendar release/2.34.1, see GUEST_WRITES.md.
package com.patmanak.proton.andcalendarbridge.protonauth

import biweekly.Biweekly
import com.patmanak.proton.andcalendarbridge.sync.*
import java.time.Instant
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.proton.core.crypto.common.context.CryptoContext
import me.proton.core.crypto.common.pgp.SessionKey
import me.proton.core.key.domain.*
import me.proton.core.user.domain.entity.UserAddress

internal class ProtonGuestCalendarPrepared(val request: JsonObject, val attachment: ProtonGuestAttachment,
    val organizer: UserAddress, val before: EventContent, val after: EventContent) : AutoCloseable {
    override fun close() = attachment.close()
    override fun toString() = "ProtonGuestCalendarPrepared(redacted)"
}

/** The caller holds the current session/access lease and freezes the returned requests before any submission. */
internal class ProtonGuestCalendar(private val crypto: CryptoContext, localAddresses: LocalEventAddresses) {
    private val decryptor = ProtonEventDecryptor(crypto, localAddresses)

    suspend fun prepare(session: CatalogSession, scope: CalendarScope, eventId: EventId, revision: Revision, uid: String,
        metadata: JsonObject, bootstrap: JsonObject, row: JsonObject, recipient: InternalGuestMailRecipient,
        canonical: String, add: Boolean, timestamp: Instant): ProtonGuestCalendarPrepared = try {
        require(row.revision(bootstrap) == revision && timestamp.nano == 0)
        withSource(session, scope, eventId, uid, metadata, bootstrap, row) { source, selected, key, addresses ->
            require(source.hasGuest != add && (add || source.guestEmail == recipient.address))
            val identities = addresses.map { mailboxIdentity(it.email) }.toSet()
            require(listOf(canonical, recipient.address).none { mailboxIdentity(it) in identities })
            require(canonical.length in 3..254 && canonical.count { it == '@' } == 1 &&
                canonical.all { it.code in 33..126 && it !in "%?#\"<>,;:\\" })
            val token = guestAttendeeToken(uid, canonical)
            if (!add) require(source.token == token)
            val initial = requireNotNull(source.content.details)
            val owner = requireNotNull(initial.organizer)
            val edited = initial.copy(attendees = if (add) listOf(EventAttendee(EventPerson(recipient.address),
                AttendanceRole.REQUIRED, AttendanceStatus.NEEDS_ACTION)) else emptyList())
            val newClear = source.clear.updated(timestamp, owner.email.takeIf { source.promotedOrganizer })
            val newSecret = source.secret.updated(timestamp)
            val newCalendar = source.calendar?.updated(timestamp)
            val guest = if (add) guestAttendeeFragment(uid, timestamp, recipient.address, token) else null
            fun signed(raw: String, encrypt: Boolean) = buildJsonObject {
                put("Type", if (encrypt) 3 else 2)
                put("Data", if (encrypt) {
                    val bytes = raw.toByteArray()
                    try { Base64.getEncoder().encodeToString(crypto.pgpCrypto.encryptData(bytes, key)) }
                    finally { bytes.fill(0) }
                } else raw)
                put("Signature", selected.signingKey.signText(crypto, raw))
            }
            val request = ProtonGuestCalendarWire.request(row, selected.member.string("ID"),
                listOf(signed(newClear, false), signed(newSecret, true)), newCalendar?.let { signed(it, false) },
                guest?.let { signed(it, true) }, recipient.address, token.takeIf { add },
                if (add) Base64.getEncoder().encodeToString(recipient.key.encryptSessionKey(crypto, key)) else null)
            val attachment = prepareGuestAttachment(source.merged, uid, owner, initial, edited, row.string("SharedEventID"),
                key.key.takeIf { add }, timestamp, mapOf(recipient.address to canonical)) ?: unsupportedEvents()
            val before = if (source.promotedOrganizer) source.content.copy(details = initial.copy(organizer = null)) else source.content
            ProtonGuestCalendarPrepared(request, attachment, selected.address, before, source.content.copy(details = edited))
        }
    } catch (cancelled: CancellationException) { throw cancelled }
      catch (_: Exception) { unsupportedEvents() }

    suspend fun inspect(session: CatalogSession, scope: CalendarScope, eventId: EventId, uid: String, sourceRow: JsonObject,
        frozenRequest: JsonObject, metadata: JsonObject, bootstrap: JsonObject, currentRow: JsonObject): RemoteChange.Upsert? = try {
        withSource(session, scope, eventId, uid, metadata, bootstrap, currentRow) { current, selected, _, _ ->
            require(frozenRequest.string("MemberID") == selected.member.string("ID") && !current.promotedOrganizer &&
                ProtonGuestCalendarWire.matches(sourceRow, currentRow, frozenRequest, selected.address.email))
            val event = frozenRequest.array("Events").single().jsonObject.obj("Event")
            val added = event["AddedProtonAttendees"]?.jsonArray?.single()?.jsonObject
            require(if (added == null) !current.hasGuest else current.guestEmail == added.string("Email") &&
                current.token == event.array("Attendees").single().jsonObject.string("Token"))
            RemoteChange.Upsert(eventId, currentRow.revision(bootstrap), current.content, guestOrganizerEditorEligible = true)
        }
    } catch (cancelled: CancellationException) { throw cancelled }
      catch (_: Exception) { null }

    private class Source(val clear: ProtonGuestEventPart, val secret: ProtonGuestEventPart,
        val calendar: ProtonGuestEventPart?, val merged: String, val promotedOrganizer: Boolean,
        val content: EventContent, val token: String?, val guestEmail: String?) {
        val hasGuest get() = guestEmail != null
    }

    private suspend fun <T> withSource(session: CatalogSession, scope: CalendarScope, eventId: EventId, uid: String,
        metadata: JsonObject, bootstrap: JsonObject, row: JsonObject,
        use: (Source, ProtonCreateSelection, SessionKey, List<UserAddress>) -> T): T {
        require(session.userId.id == scope.account.value && row.string("ID") == eventId.value && row.string("UID") == uid &&
            row.string("CalendarID") == scope.calendar.value && bootstrap.obj("CalendarSettings").string("CalendarID") == scope.calendar.value)
        ProtonGuestCalendarWire.qualify(row)
        return decryptor.withCalendarKeys(session.userId, scope.calendar.value, bootstrap) { keys, addresses ->
            val selected = ProtonCreateContextPolicy.select(scope, metadata, bootstrap, addresses)
            val author = selected.address.email
            require(row.optionalString("AddressID")?.let { it == selected.address.addressId.id } != false)
            val key = keys.decryptSessionKeyOrNull(Base64.getDecoder().decode(row.string("SharedKeyPacket"))) ?: unsupportedEvents()
            key.use {
                require(key.key.size == 32)
                fun open(part: JsonObject, kind: GuestPartition): ProtonGuestEventPart {
                    require(part.string("Author").equals(author, ignoreCase = true))
                    val data = if (kind == GuestPartition.SECRET || kind == GuestPartition.GUEST) {
                        val bytes = keys.decryptDataOrNull(Base64.getDecoder().decode(part.string("Data")), key) ?: unsupportedEvents()
                        try { bytes.decodeToString(throwOnInvalidSequence = true) } finally { bytes.fill(0) }
                    } else part.string("Data")
                    require(data.length <= 262144 && decryptor.verify(part, data, listOf(selected.address)))
                    return ProtonGuestEventPart(data, uid, kind)
                }
                val shared = row.array("SharedEvents").map { it.jsonObject }
                val clear = open(shared.single { it.number("Type") == 2L }, GuestPartition.CLEAR)
                val secret = open(shared.single { it.number("Type") == 3L }, GuestPartition.SECRET)
                val calendar = row.array("CalendarEvents").singleOrNull()?.let { open(it.jsonObject, GuestPartition.CALENDAR) }
                val guest = row.array("AttendeesEvents").singleOrNull()?.let { open(it.jsonObject, GuestPartition.GUEST) }
                val promote = "ORGANIZER" !in clear.fields
                require(!promote || guest == null)
                val merged = guestMergedCalendar(listOfNotNull(clear, secret, calendar, guest), author.takeIf { promote })
                val parsed = Biweekly.parse(merged).first().events.single()
                val attendee = parsed.attendees.singleOrNull()
                val token = attendee?.getParameter("X-PM-TOKEN")
                require((guest == null) == (attendee == null) && (attendee == null || token?.matches(Regex("[a-f0-9]{40}")) == true))
                require(ProtonGuestCalendarWire.statusMatches(row, token))
                val content = ProtonICalendar.parse(listOf(merged), row, bootstrap, uid).copy(colorRgb = row.eventColorRgb())
                val details = requireNotNull(content.details)
                require(content.recurrence == null && content.time is EventTime.Timed && details.organizer?.email == author &&
                    ProtonPersonalEventUpdate.metadata(content.time).all { (name, value) -> row[name] == value })
                require(details.attendees.size == if (attendee == null) 0 else 1)
                use(Source(clear, secret, calendar, merged, promote, content, token, details.attendees.singleOrNull()?.person?.email),
                    selected, key, addresses)
            }
        }
    }

    // Only used to exclude potential self-invitations. The token always uses the directory's verified canonical address.
    private fun mailboxIdentity(address: String): String {
        val lower = address.lowercase(Locale.ROOT)
        return if (lower.substringAfterLast('@') in setOf("pm.me", "proton.me", "protonmail.com", "protonmail.ch"))
            lower.substringBefore('@').substringBefore('+').filterNot { it in "-_." } + "@proton.me" else lower
    }
}
