// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.EventContent
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import me.proton.core.domain.entity.UserId
import me.proton.core.user.domain.entity.UserAddress

/** Resolve the unique local calendar member independently of the event's claimed authors. */
internal fun personalSeriesEditorOwner(user: UserId, calendar: String, bootstrap: JsonObject,
    addresses: List<UserAddress>): UserAddress? = try {
    require(addresses.all { it.userId == user } && addresses.distinctBy { it.addressId }.size == addresses.size)
    val members = bootstrap.array("Members").mapNotNull { item ->
        val member = item as JsonObject
        require(member.string("CalendarID") == calendar)
        addresses.singleOrNull { it.addressId.id == member.optionalString("AddressID") }?.let { member to it }
    }
    val (member, address) = members.single()
    require(member.number("Flags") == 1L && address.enabled && address.email.isNotBlank())
    require(member.optionalString("Email")?.equals(address.email, ignoreCase = true) != false)
    address.takeIf { addresses.count { other -> other.email.equals(it.email, ignoreCase = true) } == 1 }
} catch (cancelled: CancellationException) { throw cancelled }
  catch (_: Exception) { null }

/** Called after all signed parts of this row have verified. Broader supported imports retain their display data. */
internal fun personalSeriesEditorEligible(row: JsonObject, content: EventContent, verifiedEncryptedShared: String?,
    owner: UserAddress?): Boolean {
    if (content.recurrence?.isMaster != true || verifiedEncryptedShared == null || owner == null) return false
    return try {
        val uid = row.string("UID")
        require(row.optionalString("AddressID")?.let { it == owner.addressId.id } != false)
        ProtonSeriesEventUpdate.qualify(row, content)
        require(ProtonPersonalEventUpdate.metadata(content.time).all { (key, value) -> row[key] == value })
        val shared = row.array("SharedEvents").map { it as JsonObject }
        val calendarPart = row.array("CalendarEvents").singleOrNull() as JsonObject?
        require((shared + listOfNotNull(calendarPart)).all { owner.email.equals(it.string("Author"), ignoreCase = true) })
        val clear = shared.single { it.number("Type") == 2L }.string("Data")
        ProtonSharedTextPatcher.assertSeriesBase(ProtonEventTextParts(clear, verifiedEncryptedShared), uid, content,
            checkEditMetadata = true)
        calendarPart?.let { ProtonSharedTextPatcher.calendarPart(it.string("Data"), uid, sharedBefore = clear) }
        true
    } catch (cancelled: CancellationException) { throw cancelled }
      catch (_: Exception) { false }
}
