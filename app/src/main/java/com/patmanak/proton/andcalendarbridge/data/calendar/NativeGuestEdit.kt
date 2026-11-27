// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.data.calendar

import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.database.DatabaseUtils
import android.net.Uri
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.ExtendedProperties
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection.Companion.ORDINARY_RESERVED_COLUMNS
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection.Companion.OWNER_MARKER
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection.Companion.digest
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection.Companion.fail
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection.Companion.ordinaryReceiptMarker
import com.patmanak.proton.andcalendarbridge.sync.AttendanceRole
import com.patmanak.proton.andcalendarbridge.sync.AttendanceStatus
import com.patmanak.proton.andcalendarbridge.sync.CalendarScope
import com.patmanak.proton.andcalendarbridge.sync.EventAttendee
import com.patmanak.proton.andcalendarbridge.sync.EventContent
import com.patmanak.proton.andcalendarbridge.sync.EventId
import com.patmanak.proton.andcalendarbridge.sync.EventPerson
import com.patmanak.proton.andcalendarbridge.sync.EventTime
import com.patmanak.proton.andcalendarbridge.sync.RemoteChange
import com.patmanak.proton.andcalendarbridge.sync.Revision
import com.patmanak.proton.andcalendarbridge.sync.guestOnlyChange
import com.patmanak.proton.andcalendarbridge.sync.guestReadbackMatches
import java.time.ZoneOffset
import java.util.UUID

internal fun RemoteChange.Upsert.qualifiedGuestEditor(): Boolean =
    guestOrganizerEditorEligible && content.recurrence == null &&
        (content.time as? EventTime.Timed)?.zone?.normalized() == ZoneOffset.UTC &&
        content.details?.let { details ->
            details.attendees.size <= 1 && details.attendees.all { it.role == AttendanceRole.REQUIRED &&
                it.status == AttendanceStatus.NEEDS_ACTION && it.person.name.isEmpty() &&
                !it.person.email.equals(details.organizer?.email, ignoreCase = true) }
        } == true

internal enum class GuestReversion { OBSERVE, ACKNOWLEDGE }

internal fun AndroidCalendarProjection.readNativeGuestEdit(scope: CalendarScope, base: RemoteChange.Upsert,
    expected: EventContent? = null, verified: RemoteChange.Upsert? = null, nonce: String? = null,
    reversion: GuestReversion? = null, checkActive: () -> Unit): OwnedLocalEditSnapshot? {
    check(reversion == null || (expected == null && verified == null && nonce == null))
    if (!base.qualifiedGuestEditor() || (verified != null &&
            (expected == null || !guestReadbackMatches(base, expected, verified)))) return null
    val proof = nonce?.let { guestAcknowledgementMarker(it) ?: return null }
    val account = accountFor(scope.account)
    val calendar = calendarRow(scope, account) ?: return null
    val calendarUri = syncUri(Calendars.CONTENT_URI, account)
    val calendarIdentity = calendarSelection(scope, account)
    val calendarValues = readGuestRows(calendarUri, calendarIdentity,
        arrayOf(Calendars._ID, Calendars.CAL_SYNC1, Calendars.OWNER_ACCOUNT, Calendars.CALENDAR_ACCESS_LEVEL), 1)
        ?.singleOrNull() ?: return null
    if (calendarValues.getAsLong(Calendars._ID) != calendar || calendarValues.getAsString(Calendars.CAL_SYNC1) != OWNER_MARKER ||
        calendarValues.getAsString(Calendars.OWNER_ACCOUNT) != account.name ||
        (verified == null && calendarValues.getAsInteger(Calendars.CALENDAR_ACCESS_LEVEL) != Calendars.CAL_ACCESS_EDITOR)) return null
    val uri = syncUri(Events.CONTENT_URI, account)
    val remoteId = digest("event-v1", calendarSyncId(scope), base.eventId.value)
    val identity = guestEventIdentity(calendar, remoteId)
    val values = readGuestRows(uri, identity, guestEventColumns, 1)?.singleOrNull() ?: return null
    val row = values.getAsLong(Events._ID)?.takeIf { it > 0 } ?: return null
    val dirty = values.getAsInteger(Events.DIRTY)
    val source = when (dirty) {
        1 -> base
        0 -> verified ?: base.takeIf { reversion != null } ?: return null
        else -> return null
    }
    val marker = values.getAsString(Events.SYNC_DATA3)
    val color = NativeColorStyle.read(marker) ?: return null
    val rawColor = values.getAsInteger(Events.EVENT_COLOR)
    if (values.getAsLong(Events.CALENDAR_ID) != calendar || values.getAsString(Events._SYNC_ID) != remoteId ||
        values.getAsString(Events.SYNC_DATA4) != remoteId || values.getAsString(Events.SYNC_DATA1) != OWNER_MARKER ||
        values.getAsString(Events.SYNC_DATA2) != digest("revision-v1", source.revision.value) ||
        values.getAsInteger(Events.STATUS) != Events.STATUS_CONFIRMED || values.getAsInteger(Events.HAS_ATTENDEE_DATA) != 1 ||
        values.getAsString(Events.ORGANIZER) != account.name || values.getAsInteger(Events.IS_ORGANIZER) != 1 ||
        guestAbsentEventColumns.any { values[it] != null } || guestZeroEventColumns.any { values.getAsInteger(it) != 0 } ||
        !ordinaryReceiptMarker(marker) || !color.accepts(source.content.colorRgb, rawColor) ||
        (rawColor != null && rawColor != 0 && rawColor.ushr(24) != 0xff)) return null
    val colorChecks = nativeEventColorKeyAssertions(resolver, account, values, ::syncUri, ::requirePermissions, ::fail) ?: return null
    val time = readSimpleTime(values) ?: return null
    val reminders = personalMetadata.captureReminders(account, row, source.content) ?: return null
    if (values.getAsInteger(Events.HAS_ALARM) != (if (reminders.reminders.isEmpty()) 0 else 1)) return null

    val attendeeUri = syncUri(Attendees.CONTENT_URI, account)
    val attendees = NativeCalendarSelection("${Attendees.EVENT_ID}=?", arrayOf(row.toString()))
    val attendeeRows = readGuestRows(attendeeUri, attendees, guestAttendeeColumns, 2) ?: return null
    // Etar adds the calendar's local owner as an organizer child when the first
    // guest is saved. Only accept that exact synthetic identity outside the roster.
    val (organizers, guests) = attendeeRows.partition {
        it.getAsInteger(Attendees.ATTENDEE_RELATIONSHIP) == Attendees.RELATIONSHIP_ORGANIZER
    }
    if (organizers.size > 1 || guests.size > 1) return null
    val organizer = organizers.singleOrNull()
    if (organizer != null && !isNativeGuestOwner(organizer, row, account.name)) return null
    val selfStatus = values.getAsInteger(Events.SELF_ATTENDEE_STATUS)
    // Etar can remove both rows on cancellation. The Provider may keep the
    // previous owner status on the parent even though both children are gone.
    val removingLastGuest = attendeeRows.isEmpty() && base.content.details?.let {
        it.organizer != null && it.attendees.size == 1
    } == true
    val revertedEmptyRoster = reversion != null && attendeeRows.isEmpty() && base.content.details?.attendees?.isEmpty() == true
    if (selfStatus != Attendees.ATTENDEE_STATUS_NONE &&
        !(selfStatus == Attendees.ATTENDEE_STATUS_ACCEPTED && (organizer != null || removingLastGuest || revertedEmptyRoster))) return null
    val guest = guests.singleOrNull()
    val attendee = guest?.let { readNativeGuest(it, row, draft = dirty == 1 && reversion == null) ?: return null }
    val content = EventContent(values.getAsString(Events.TITLE).orEmpty(), time,
        values.getAsString(Events.DESCRIPTION).orEmpty(), values.getAsString(Events.EVENT_LOCATION).orEmpty(),
        color.logicalColor(rawColor), details = requireNotNull(source.content.details)
            .copy(reminders = reminders.reminders, attendees = listOfNotNull(attendee)))
    if (dirty == 0 || reversion != null) {
        if (content != source.content) return null
    } else if (guestOnlyChange(base, content) == null || (expected != null && content != expected)) return null

    val propertiesUri = syncUri(ExtendedProperties.CONTENT_URI, account)
    val properties = NativeCalendarSelection("${ExtendedProperties.EVENT_ID}=?", arrayOf(row.toString()))
    val exceptions = NativeCalendarSelection("${Events.ORIGINAL_ID}=? OR (${Events.CALENDAR_ID}=? AND ${Events.ORIGINAL_SYNC_ID}=?)",
        arrayOf(row.toString(), calendar.toString(), remoteId))
    if (readGuestRows(propertiesUri, properties, arrayOf(ExtendedProperties._ID), 0) == null ||
        readGuestRows(uri, exceptions, arrayOf(Events._ID), 0) == null) return null

    val checks = arrayListOf(guestAssertion(calendarUri, calendarIdentity, 1, calendarValues),
        guestAssertion(uri, identity, 1, values), guestAssertion(propertiesUri, properties, 0),
        guestAssertion(uri, exceptions, 0), guestAssertion(attendeeUri, attendees, attendeeRows.size))
    val counts = mutableListOf(1, 1, 0, 0, attendeeRows.size)
    checks.addAll(colorChecks)
    counts.addAll(colorChecks.map { 1 })
    personalMetadata.assertReminders(reminders, checks, counts)
    if (organizer != null) {
        val organizerUri = ContentUris.withAppendedId(attendeeUri, organizer.getAsLong(Attendees._ID))
        checks += guestAssertion(organizerUri, null, 1, organizer)
        counts += 1
    }
    val guestUri = guest?.getAsLong(Attendees._ID)?.let { ContentUris.withAppendedId(attendeeUri, it) }
    if (guestUri != null) {
        checks += guestAssertion(guestUri, null, 1, guest)
        counts += 1
    }
    if (verified != null && (dirty == 1 || (proof != null && proof != color.proof))) {
        // The native editor already changed the roster. Normalize its one pending
        // row in place and leave reminders, event body and attendee ID untouched.
        val canonicalGuest = if (guestUri != null && dirty == 1) {
            val canonical = ContentValues().apply {
                put(Attendees.ATTENDEE_NAME, "")
                put(Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_STATUS_INVITED)
            }
            if (canonical.keySet().any { canonical.getAsString(it) != guest.getAsString(it) }) {
                checks += ContentProviderOperation.newUpdate(guestUri).withValues(canonical).withExpectedCount(1).build()
                counts += 1
            }
            ContentValues(guest).apply { putAll(canonical) }
        } else guest
        val metadata = ContentValues().apply {
            if (dirty == 1) {
                put(Events.DIRTY, 0)
                put(Events.SYNC_DATA2, digest("revision-v1", verified.revision.value))
            }
            put(Events.SYNC_DATA3, color.copy(proof = proof).marker())
        }
        checks += ContentProviderOperation.newUpdate(uri).withSelection(identity.sql, identity.args)
            .withValues(metadata).withExpectedCount(1).build()
        counts += 1
        // The Provider clears MUTATORS when DIRTY becomes zero.
        val clean = ContentValues(values).apply {
            putAll(metadata)
            if (dirty == 1) putNull(Events.MUTATORS)
        }
        checks += guestAssertion(uri, identity, 1, clean)
        checks += guestAssertion(attendeeUri, attendees, attendeeRows.size)
        counts.addAll(listOf(1, attendeeRows.size))
        if (guestUri != null) {
            checks += guestAssertion(guestUri, null, 1, canonicalGuest)
            counts += 1
        }
        personalMetadata.assertReminders(reminders, checks, counts)
    }
    if (reversion == GuestReversion.ACKNOWLEDGE && dirty == 1) {
        // The Provider owns SELF_ATTENDEE_STATUS and forbids updates to that column.
        val flags = ContentValues().apply { put(Events.DIRTY, 0) }
        checks += ContentProviderOperation.newUpdate(uri).withSelection(identity.sql, identity.args)
            .withValues(flags).withExpectedCount(1).build()
        val clean = ContentValues(values).apply { putAll(flags); putNull(Events.MUTATORS) }
        checks += guestAssertion(uri, identity, 1, clean)
        counts.addAll(listOf(1, 1))
    }
    checkActive()
    requirePermissions()
    capturedBatch(checks, counts.toIntArray())
    checkActive()
    requirePermissions()
    return OwnedLocalEditSnapshot(calendar, row, content)
}

internal fun AndroidCalendarProjection.inspectNativeGuestAcknowledgement(scope: CalendarScope, eventId: EventId,
    revision: Revision, nonce: String, checkActive: () -> Unit): OwnedEventWitness? {
    val marker = guestAcknowledgementMarker(nonce) ?: return null
    val account = accountFor(scope.account)
    val calendar = calendarRow(scope, account) ?: return null
    val uri = syncUri(Events.CONTENT_URI, account)
    val remoteId = digest("event-v1", calendarSyncId(scope), eventId.value)
    val identity = guestEventIdentity(calendar, remoteId)
    val columns = arrayOf(Events._ID, Events.CALENDAR_ID, Events.DIRTY, Events.DELETED) +
        AndroidCalendarProjection.ATTACHMENT_SYNC_COLUMNS
    val values = readGuestRows(uri, identity, columns, 1)?.singleOrNull() ?: return null
    val row = values.getAsLong(Events._ID)?.takeIf { it > 0 } ?: return null
    if (values.getAsLong(Events.CALENDAR_ID) != calendar || values.getAsString(Events._SYNC_ID) != remoteId ||
        values.getAsString(Events.SYNC_DATA4) != remoteId || values.getAsString(Events.SYNC_DATA1) != OWNER_MARKER ||
        values.getAsString(Events.SYNC_DATA2) != digest("revision-v1", revision.value) ||
        NativeColorStyle.read(values.getAsString(Events.SYNC_DATA3))?.proof != marker ||
        values.getAsInteger(Events.DIRTY) !in 0..1 || values.getAsInteger(Events.DELETED) !in 0..1 ||
        ORDINARY_RESERVED_COLUMNS.any { values[it] != null }) return null
    // A later local edit or tombstone keeps the stamp until its own acknowledgement.
    val checks = arrayListOf(assertion(syncUri(Calendars.CONTENT_URI, account), calendarSelection(scope, account), calendar),
        guestAssertion(uri, identity, 1, values))
    checkActive()
    requirePermissions()
    capturedBatch(checks, intArrayOf(1, 1))
    checkActive()
    requirePermissions()
    return OwnedEventWitness(calendar, row, revision)
}

private fun guestEventIdentity(calendar: Long, remoteId: String) = NativeCalendarSelection(
    "${Events.CALENDAR_ID}=? AND (${Events.SYNC_DATA4}=? OR ${Events._SYNC_ID}=?)",
    arrayOf(calendar.toString(), remoteId, remoteId))

private fun guestAcknowledgementMarker(nonce: String): String? =
    try {
        if (UUID.fromString(nonce).toString() == nonce) "calendeer-projection-receipt-v1:$nonce" else null
    } catch (_: IllegalArgumentException) { null }

private fun readNativeGuest(values: ContentValues, row: Long, draft: Boolean): EventAttendee? {
    val email = values.getAsString(Attendees.ATTENDEE_EMAIL) ?: return null
    val label = values.getAsString(Attendees.ATTENDEE_NAME)
    val status = values.getAsInteger(Attendees.ATTENDEE_STATUS)
    if (values.getAsLong(Attendees._ID)?.let { it > 0 } != true || values.getAsLong(Attendees.EVENT_ID) != row ||
        values.getAsInteger(Attendees.ATTENDEE_RELATIONSHIP) != Attendees.RELATIONSHIP_ATTENDEE ||
        values.getAsInteger(Attendees.ATTENDEE_TYPE) != Attendees.TYPE_REQUIRED ||
        values[Attendees.ATTENDEE_IDENTITY] != null || values[Attendees.ATTENDEE_ID_NAMESPACE] != null ||
        (status != Attendees.ATTENDEE_STATUS_INVITED && !(draft && status == Attendees.ATTENDEE_STATUS_NONE)) ||
        (label != "" && !(draft && (label == null || label == email)))) return null
    return try { EventAttendee(EventPerson(email), AttendanceRole.REQUIRED, AttendanceStatus.NEEDS_ACTION) }
    catch (_: IllegalArgumentException) { null }
}

private fun isNativeGuestOwner(values: ContentValues, row: Long, owner: String): Boolean =
    values.getAsLong(Attendees._ID)?.let { it > 0 } == true && values.getAsLong(Attendees.EVENT_ID) == row &&
        values.getAsString(Attendees.ATTENDEE_EMAIL) == owner &&
        values.getAsString(Attendees.ATTENDEE_NAME).let { it.isNullOrEmpty() || it == owner } &&
        values.getAsInteger(Attendees.ATTENDEE_TYPE) == Attendees.TYPE_REQUIRED &&
        values.getAsInteger(Attendees.ATTENDEE_STATUS) == Attendees.ATTENDEE_STATUS_ACCEPTED &&
        values[Attendees.ATTENDEE_IDENTITY] == null && values[Attendees.ATTENDEE_ID_NAMESPACE] == null

private fun AndroidCalendarProjection.readGuestRows(uri: Uri, selection: NativeCalendarSelection, columns: Array<String>,
    limit: Int): List<ContentValues>? {
    val cursor = resolver.query(uri, columns, selection.sql, selection.args, null)
        ?: fail(CalendarProjectionFailure.PROVIDER_UNAVAILABLE)
    return cursor.use {
        if (it.count > limit) return null
        buildList {
            while (it.moveToNext()) add(ContentValues().apply { DatabaseUtils.cursorRowToContentValues(it, this) })
        }
    }
}

private fun guestAssertion(uri: Uri, selection: NativeCalendarSelection?, count: Int, values: ContentValues? = null) =
    ContentProviderOperation.newAssertQuery(uri).apply {
        if (selection != null) withSelection(selection.sql, selection.args)
        if (values != null) withValues(values)
        withExpectedCount(count)
    }.build()

private val guestAbsentEventColumns = arrayOf(Events.RRULE, Events.RDATE, Events.EXRULE, Events.EXDATE, Events.DURATION,
    Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID, Events.ORIGINAL_INSTANCE_TIME, Events.ORIGINAL_ALL_DAY,
    Events.CUSTOM_APP_PACKAGE, Events.CUSTOM_APP_URI, Events.UID_2445) + ORDINARY_RESERVED_COLUMNS
private val guestZeroEventColumns = arrayOf(Events.DELETED, Events.AVAILABILITY, Events.ACCESS_LEVEL, Events.GUESTS_CAN_MODIFY,
    Events.GUESTS_CAN_INVITE_OTHERS, Events.GUESTS_CAN_SEE_GUESTS, Events.HAS_EXTENDED_PROPERTIES)
private val guestEventColumns = arrayOf(Events._ID, Events.CALENDAR_ID, Events._SYNC_ID,
    Events.SYNC_DATA1, Events.SYNC_DATA2, Events.SYNC_DATA3, Events.SYNC_DATA4, Events.DIRTY, Events.MUTATORS,
    Events.TITLE, Events.DESCRIPTION, Events.EVENT_LOCATION, Events.DTSTART, Events.DTEND, Events.ALL_DAY, Events.LAST_DATE,
    Events.EVENT_TIMEZONE, Events.EVENT_END_TIMEZONE, Events.EVENT_COLOR, Events.EVENT_COLOR_KEY, Events.STATUS,
    Events.HAS_ATTENDEE_DATA, Events.ORGANIZER, Events.IS_ORGANIZER, Events.SELF_ATTENDEE_STATUS, Events.HAS_ALARM) +
    guestAbsentEventColumns + guestZeroEventColumns
private val guestAttendeeColumns = arrayOf(Attendees._ID, Attendees.EVENT_ID, Attendees.ATTENDEE_NAME, Attendees.ATTENDEE_EMAIL,
    Attendees.ATTENDEE_RELATIONSHIP, Attendees.ATTENDEE_TYPE, Attendees.ATTENDEE_STATUS,
    Attendees.ATTENDEE_IDENTITY, Attendees.ATTENDEE_ID_NAMESPACE)
