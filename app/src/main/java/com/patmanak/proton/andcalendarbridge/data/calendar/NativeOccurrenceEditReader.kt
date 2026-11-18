// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.data.calendar

import android.content.ContentProviderOperation
import android.content.ContentValues
import android.database.DatabaseUtils
import android.provider.CalendarContract.*
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection.Companion.ATTACHMENT_SYNC_COLUMNS
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection.Companion.ORDINARY_RESERVED_COLUMNS
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection.Companion.OWNER_MARKER
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection.Companion.digest
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection.Companion.fail
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection.Companion.ordinaryReceiptMarker
import com.patmanak.proton.andcalendarbridge.sync.*
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Android locators never enter the candidate's domain identity. No stamping or write admission. */
data class OwnedOccurrenceEditSnapshot(val masterRow: Long, val eventRow: Long, val candidate: OccurrenceEditCandidate) {
    init { require(masterRow > 0 && eventRow > 0 && masterRow != eventRow) }
    override fun toString() = "OwnedOccurrenceEditSnapshot(REDACTED)"
}

private class NativeOccurrenceReading(val master: Long, val child: Long, val content: EventContent,
    val candidate: OccurrenceEditCandidate?) {
    fun capture() = candidate?.let { OwnedOccurrenceEditSnapshot(master, child, it) }
}

internal suspend fun AndroidCalendarProjection.readOccurrenceEdit(scope: CalendarScope,
    master: RemoteChange.Upsert, childRow: Long): OwnedOccurrenceEditSnapshot? {
    // Freeze caller-owned lists before the first suspension. This grants no remote authority.
    val frozen = try { OccurrenceEditCandidate.freezeMaster(master) }
        catch (_: IllegalArgumentException) { return null }
        catch (_: java.nio.charset.CharacterCodingException) { return null }
    return operation { observeOccurrence(scope, frozen, childRow)?.capture() }
}

private fun AndroidCalendarProjection.observeOccurrence(scope: CalendarScope, master: RemoteChange.Upsert,
    childRow: Long, intent: LocalCreateIntent? = null, first: Boolean = false, checkActive: () -> Unit = {},
    step: OccurrenceNativeReceipt? = null): NativeOccurrenceReading? {
    if (childRow <= 0) return null
    val account = accountFor(scope.account)
    val calendar = calendarRow(scope, account) ?: return null
    val uri = syncUri(Events.CONTENT_URI, account)
    val series = digest("series-v1", calendarSyncId(scope), master.content.recurrence!!.uid)
    val remote = digest("event-v1", calendarSyncId(scope), master.eventId.value)
    val masterWhere = "${Events.CALENDAR_ID}=? AND (${Events._SYNC_ID}=? OR ${Events.SYNC_DATA4}=?)"
    val masterArgs = arrayOf(calendar.toString(), series, remote)
    fun row(where: String, args: Array<String>): ContentValues? {
        requirePermissions()
        return resolver.query(uri, OCCURRENCE_COLUMNS, where, args, null)?.use { cursor ->
            if (cursor.count != 1 || !cursor.moveToFirst()) return null
            ContentValues().apply { DatabaseUtils.cursorRowToContentValues(cursor, this) }
        } ?: fail(CalendarProjectionFailure.PROVIDER_UNAVAILABLE)
    }
    val parent = row(masterWhere, masterArgs) ?: return null
    val parentId = parent.getAsLong(Events._ID) ?: return null
    if (parentId == childRow || !matchesOccurrenceParent(parent, parentId, series, remote, master, account)) return null
    val childWhere = "${Events.CALENDAR_ID}=? AND ${Events._ID}=?"
    val childArgs = arrayOf(calendar.toString(), childRow.toString())
    val child = row(childWhere, childArgs) ?: return null
    val marker = intent?.let { occurrenceMarker(it) }
    val expectedSync = step?.let { occurrenceExpectedMetadata(it) } ?: ContentValues()
    if (marker != null && !first) expectedSync.put(Events.SYNC_DATA5, marker)
    val clean = step?.action in setOf(OccurrenceReceiptAction.INSPECT_CLEAN, OccurrenceReceiptAction.PROJECT,
        OccurrenceReceiptAction.RESTORE_EDITOR)
    val expectedContent = step?.frame?.base?.content ?: intent?.occurrence?.content
    val childStyle = NativeColorStyle.read(child.getAsString(Events.SYNC_DATA3)) ?: return null
    if (childStyle.proof != expectedSync.getAsString(Events.SYNC_DATA3) || (childStyle.masked && !clean)) return null
    expectedSync.put(Events.SYNC_DATA3, childStyle.marker())
    if (child.getAsLong(Events.ORIGINAL_ID) != parentId ||
        (child[Events.ORIGINAL_SYNC_ID] != null && child.getAsString(Events.ORIGINAL_SYNC_ID) != series) ||
        child.getAsInteger(Events.DIRTY) != (if (clean) 0 else 1) || child.getAsInteger(Events.DELETED) != 0 ||
        child.getAsInteger(Events.STATUS) != Events.STATUS_CONFIRMED ||
        ATTACHMENT_SYNC_COLUMNS.any { child.getAsString(it) != expectedSync.getAsString(it) } ||
        listOf(Events.RRULE, Events.RDATE, Events.EXRULE, Events.EXDATE, Events.DURATION,
            Events.CUSTOM_APP_PACKAGE, Events.CUSTOM_APP_URI).any { child[it] != null }) return null
    val rawOriginal = child.getAsLong(Events.ORIGINAL_INSTANCE_TIME) ?: return null
    if (rawOriginal % 1000L != 0L) return null
    val original = when (master.content.time) {
        is EventTime.AllDay -> {
            if (child.getAsInteger(Events.ORIGINAL_ALL_DAY) != 1 || rawOriginal % 86_400_000L != 0L) return null
            RecurrencePoint.AllDay(Instant.ofEpochMilli(rawOriginal).atOffset(ZoneOffset.UTC).toLocalDate())
        }
        is EventTime.Timed -> {
            if (child.getAsInteger(Events.ORIGINAL_ALL_DAY) != 0) return null
            RecurrencePoint.Timed(Instant.ofEpochMilli(rawOriginal))
        }
    }
    val placeholder = personalMetadata.knownLocalPlaceholder(child, account)
    // Until the transferred child's first projection, its native editor profile still belongs to the
    // captured revision. The current parent's row and exact reminders are asserted separately below.
    val capturedMaster = if (step?.frame != null && step.frame.lastProjection == null)
        step.intent.occurrence?.master else null
    val clientOwner = timedClientExceptionOwner(master, capturedMaster, parent, child, account.name)
    val time = readSimpleTime(child, placeholder || clientOwner, personalAllDayUtcAlias = true) ?: return null
    val rawColor = child.getAsInteger(Events.EVENT_COLOR)
    if (rawColor != null && rawColor != 0 && rawColor.ushr(24) != 0xff) return null
    // Dirty children have no display history. An absent color can outlive a masked parent.
    if (clean) {
        if (!childStyle.accepts(expectedContent?.colorRgb, rawColor)) return null
    } else if ((rawColor == null || rawColor == 0) && master.content.colorRgb != null) return null
    val personal = EventContent(child.getAsString(Events.TITLE).orEmpty(), time,
        child.getAsString(Events.DESCRIPTION).orEmpty(), child.getAsString(Events.EVENT_LOCATION).orEmpty(),
        colorRgb = childStyle.logicalColor(rawColor), details = EventDetails())
    val personalOwner = knownPersonalOwner(child, account, personal)
    if (!personalOwner && !placeholder && !clientOwner &&
        (child[Events.ORGANIZER] != null || OCCURRENCE_FLAGS.any { child.getAsInteger(it) != 0 })) return null
    if (listOf(parent, child).any { values -> values.getAsInteger(Events.AVAILABILITY) != Events.AVAILABILITY_BUSY ||
            values[Events.CUSTOM_APP_PACKAGE] != null || values[Events.CUSTOM_APP_URI] != null }) return null
    val parentAlerts = personalMetadata.captureReminders(account, parentId, master.content) ?: return null
    if (parentAlerts.reminders != master.content.details!!.reminders ||
        parent.getAsInteger(Events.HAS_ALARM) != if (parentAlerts.reminders.isEmpty()) 0 else 1) return null
    val childAlerts = personalMetadata.captureReminders(account, childRow, personal) ?: return null
    if (child.getAsInteger(Events.HAS_ALARM) != if (childAlerts.reminders.isEmpty()) 0 else 1) return null
    val replacement = personal.copy(details = EventDetails(childAlerts.reminders))
    val readingEdit = step?.action in setOf(OccurrenceReceiptAction.READ_EDIT, OccurrenceReceiptAction.ACK_EDIT)
    val candidate = try { when {
        readingEdit -> null
        step?.frame != null -> OccurrenceEditCandidate.observeExisting(requireNotNull(intent?.occurrence).master, original, replacement)
        else -> OccurrenceEditCandidate(intent?.occurrence?.master ?: master, original, replacement)
    } }
        catch (_: IllegalArgumentException) { return null }
    val content = candidate?.content ?: replacement.copy(recurrence = EventRecurrence(master.content.recurrence!!.uid, original = original))
    if (intent != null && (intent.occurrence?.original != original || (!readingEdit && content != expectedContent))) return null
    if (step?.edit != null && content != step.edit.intent.content) return null
    val expectedSiblings = step?.family?.siblings?.associateBy { eventIdentityKey(scope, it.eventId) }
    val family = occurrenceFamilyChecks(uri, calendar, parentId, series, master, childRow, original, expectedSiblings) ?: return null
    val checks = arrayListOf(assertion(syncUri(Calendars.CONTENT_URI, account), calendarSelection(scope, account), calendar),
        ContentProviderOperation.newAssertQuery(uri).withSelection(masterWhere, masterArgs).withValues(parent).withExpectedCount(1).build(),
        ContentProviderOperation.newAssertQuery(uri).withSelection(childWhere, childArgs).withValues(child).withExpectedCount(1).build())
    checks.addAll(family)
    val expected = MutableList(checks.size) { 1 }
    if (marker != null) {
        checks += ContentProviderOperation.newAssertQuery(uri).withSelection("${Events.CALENDAR_ID}=? AND ${Events.SYNC_DATA5}=?",
            arrayOf(calendar.toString(), marker)).withExpectedCount(if (first) 0 else 1).build()
        expected += if (first) 0 else 1
    }
    for (values in listOf(parent, child)) {
        val color = nativeEventColorKeyAssertions(resolver, account, values, ::syncUri, ::requirePermissions, ::fail) ?: return null
        checks.addAll(color); expected.addAll(color.map { 1 })
    }
    personalMetadata.assertReminders(parentAlerts, checks, expected)
    personalMetadata.assertReminders(childAlerts, checks, expected)
    for (id in listOf(parentId, childRow)) for ((source, column) in listOf(Attendees.CONTENT_URI to Attendees.EVENT_ID,
        ExtendedProperties.CONTENT_URI to ExtendedProperties.EVENT_ID)) {
        val childUri = syncUri(source, account)
        val args = arrayOf(id.toString())
        requirePermissions()
        val absent = resolver.query(childUri, arrayOf("_id"), "$column=?", args, null)?.use { it.count == 0 }
            ?: fail(CalendarProjectionFailure.PROVIDER_UNAVAILABLE)
        if (!absent) return null
        checks += ContentProviderOperation.newAssertQuery(childUri).withSelection("$column=?", args).withExpectedCount(0).build()
        expected += 0
    }
    if (step != null) {
        val remote = capturedRemoteSelection(step.attachment, calendar)
        val count = if (step.action == OccurrenceReceiptAction.ATTACH) 0 else 1
        val remoteAssertion = ContentProviderOperation.newAssertQuery(uri).withSelection(remote.sql, remote.args)
        if (count == 1) remoteAssertion.withValue(Events._ID, childRow)
        checks += remoteAssertion.withExpectedCount(count).build()
        expected += count
        val editorAction = step.action in setOf(OccurrenceReceiptAction.PROJECT, OccurrenceReceiptAction.RESTORE_EDITOR,
            OccurrenceReceiptAction.ACKNOWLEDGE)
        val editor = editorAction && master.qualifiedSeriesEditor() &&
            parent.getAsString(Events.ORGANIZER) == account.name && parent.getAsInteger(Events.IS_ORGANIZER) == 1 &&
            assertEditableOccurrenceCalendar(account, calendar, checks, expected)
        if (step.action == OccurrenceReceiptAction.RESTORE_EDITOR && !editor) return null
        val metadata = occurrenceMetadataWrite(step) ?: ContentValues()
        if (editor && step.projection == null && child[Events.ORGANIZER] == null) {
            metadata.put(Events.ORGANIZER, account.name)
            metadata.put(Events.IS_ORGANIZER, 1)
        }
        if (metadata.size() > 0) {
            checks += ContentProviderOperation.newUpdate(uri).withSelection(childWhere, childArgs).withValues(metadata).withExpectedCount(1).build()
            expected += 1
        }
        step.projection?.let { plan ->
            val change = plan.receipt.change
            val update = eventValues(change, account).apply {
                if (editor) {
                    put(Events.ORGANIZER, account.name)
                    put(Events.IS_ORGANIZER, 1)
                }
                put(Events.ORIGINAL_ID, parentId)
                put(Events.ORIGINAL_SYNC_ID, series)
                put(Events.SYNC_DATA2, digest("revision-v1", change.revision.value))
                displayColor(this, change.content.colorRgb, receiptMarker(plan.receipt))
            }
            checks += ContentProviderOperation.newUpdate(uri).withSelection(childWhere, childArgs).withValues(update).withExpectedCount(1).build()
            expected += 1
        }
    } else if (marker != null && first) {
        checks += ContentProviderOperation.newUpdate(uri).withSelection(childWhere, childArgs)
            .withValue(Events.SYNC_DATA5, marker).withExpectedCount(1).build()
        expected += 1
    }
    val next = step?.projection?.receipt?.change?.content
    if (next != null && next.details != content.details) {
        replaceDetails(checks, account, childRow, checks.lastIndex, next)
        checkActive(); requirePermissions()
        val results = checkedBatch(checks)
        if (expected.indices.any { results[it].count != expected[it] } ||
            results[expected.size].count != childAlerts.raw.size || results[expected.size + 1].count != 0)
            fail(CalendarProjectionFailure.PROVIDER_UNAVAILABLE)
    } else {
        checkActive(); requirePermissions(); capturedBatch(checks, expected.toIntArray())
    }
    checkActive(); requirePermissions()
    return NativeOccurrenceReading(parentId, childRow, content, candidate)
}

private fun AndroidCalendarProjection.assertEditableOccurrenceCalendar(account: android.accounts.Account, calendar: Long,
    checks: MutableList<ContentProviderOperation>, expected: MutableList<Int>): Boolean {
    val uri = syncUri(Calendars.CONTENT_URI, account)
    val where = "${Calendars._ID}=? AND ${Calendars.CALENDAR_ACCESS_LEVEL}=?"
    val args = arrayOf(calendar.toString(), Calendars.CAL_ACCESS_EDITOR.toString())
    requirePermissions()
    val editable = resolver.query(uri, arrayOf(Calendars._ID), where, args, null)?.use { it.count == 1 }
        ?: fail(CalendarProjectionFailure.PROVIDER_UNAVAILABLE)
    if (editable) {
        checks += ContentProviderOperation.newAssertQuery(uri).withSelection(where, args).withExpectedCount(1).build()
        expected += 1
    }
    return editable
}

internal fun AndroidCalendarProjection.occurrenceMarker(intent: LocalCreateIntent) =
    digest("local-occurrence-v1", calendarSyncId(intent.reservation.scope), intent.reservation.localId.value)

/** A previously consumed reservation can inspect only the exact marker, never a row hint. */
internal suspend fun AndroidCalendarProjection.stampOccurrenceIdentity(intent: LocalCreateIntent, firstRow: Long?,
    step: OccurrenceNativeReceipt? = null): OwnedOccurrenceEditSnapshot? =
    readMarkedOccurrence(intent, firstRow, step)?.capture()

internal suspend fun AndroidCalendarProjection.transferredOccurrenceEdit(frame: CapturedCreateHandoffFrame,
    receipt: PersonalUpdateAcknowledgementReceipt? = null, family: DetachedEditProfile? = receipt?.intent?.detachedProfile): CapturedHandoffCurrent? {
    val ack = frame.receipt.acknowledgement
    val intent = ack.baseline.occurrenceIntent ?: return null
    val step = OccurrenceNativeReceipt(if (receipt == null) OccurrenceReceiptAction.READ_EDIT else OccurrenceReceiptAction.ACK_EDIT,
        intent, ack.baseline.receipt, ack, frame, edit = receipt, family = family)
    val reading = readMarkedOccurrence(intent, null, step) ?: return null
    return CapturedHandoffCurrent(frame, reading.content, false)
}

private suspend fun AndroidCalendarProjection.readMarkedOccurrence(intent: LocalCreateIntent, firstRow: Long?,
    step: OccurrenceNativeReceipt?): NativeOccurrenceReading? {
    val caller = currentCoroutineContext()
    caller.ensureActive()
    val candidate = intent.occurrence ?: return null
    return operation {
        val scope = intent.reservation.scope
        val account = accountFor(scope.account)
        val calendar = calendarRow(scope, account) ?: return@operation null
        val row = firstRow ?: resolver.query(syncUri(Events.CONTENT_URI, account), arrayOf(Events._ID),
            "${Events.CALENDAR_ID}=? AND ${Events.SYNC_DATA5}=?", arrayOf(calendar.toString(), occurrenceMarker(intent)), null)?.use {
            if (it.count != 1 || !it.moveToFirst()) return@operation null
            it.getLong(0)
        } ?: fail(CalendarProjectionFailure.PROVIDER_UNAVAILABLE)
        observeOccurrence(scope, step?.frame?.occurrenceMaster ?: candidate.master, row, intent, firstRow != null, caller::ensureActive, step)
    }
}

private val OCCURRENCE_FLAGS = arrayOf(Events.HAS_ATTENDEE_DATA, Events.IS_ORGANIZER, Events.GUESTS_CAN_MODIFY,
    Events.GUESTS_CAN_INVITE_OTHERS, Events.GUESTS_CAN_SEE_GUESTS, Events.SELF_ATTENDEE_STATUS, Events.ACCESS_LEVEL)

/** /e/OS leaves a timed exception's end zone unset and writes two guest defaults even without attendees.
 * Only use its exact owner profile with the already matched parent. Row, reminder and participant assertions
 * still cover both events in the same batch during capture and receipt recovery. */
private fun timedClientExceptionOwner(master: RemoteChange.Upsert, capturedMaster: RemoteChange.Upsert?, parent: ContentValues, child: ContentValues,
    accountName: String): Boolean = master.personalSeriesEditorEligible && master.content.time is EventTime.Timed &&
    parent.getAsString(Events.ORGANIZER) == accountName && parent.getAsInteger(Events.IS_ORGANIZER) == 1 &&
    (parent.getAsInteger(Events.HAS_ALARM) == 0 || (capturedMaster?.personalSeriesEditorEligible == true &&
        capturedMaster.content.details?.reminders?.isEmpty() == true)) &&
    child.getAsString(Events.ORGANIZER) == accountName &&
    child.getAsString(Events.ORIGINAL_SYNC_ID) == parent.getAsString(Events._SYNC_ID) &&
    child.getAsString(Events.EVENT_TIMEZONE) == parent.getAsString(Events.EVENT_TIMEZONE) &&
    child[Events.EVENT_END_TIMEZONE] == null &&
    listOf(Events.IS_ORGANIZER, Events.GUESTS_CAN_INVITE_OTHERS, Events.GUESTS_CAN_SEE_GUESTS)
        .all { child.getAsInteger(it) == 1 } &&
    listOf(Events.ALL_DAY, Events.HAS_ALARM, Events.HAS_ATTENDEE_DATA, Events.GUESTS_CAN_MODIFY,
        Events.SELF_ATTENDEE_STATUS, Events.ACCESS_LEVEL).all { child.getAsInteger(it) == 0 }

internal fun AndroidCalendarProjection.matchesOccurrenceParent(parent: ContentValues, parentId: Long, series: String,
    remote: String, master: RemoteChange.Upsert, account: android.accounts.Account): Boolean {
    if (parentId <= 0 || parent.getAsString(Events._SYNC_ID) != series ||
        parent.getAsString(Events.SYNC_DATA4) != remote || parent.getAsString(Events.SYNC_DATA1) != OWNER_MARKER ||
        parent.getAsString(Events.SYNC_DATA2) != digest("revision-v1", master.revision.value) ||
        ORDINARY_RESERVED_COLUMNS.any { parent[it] != null } ||
        !ordinaryReceiptMarker(parent.getAsString(Events.SYNC_DATA3))) return false
    val style = NativeColorStyle.read(parent.getAsString(Events.SYNC_DATA3)) ?: return false
    val parentColor = parent.getAsInteger(Events.EVENT_COLOR)
    if (parentColor != null && parentColor != 0 && parentColor.ushr(24) != 0xff) return false
    if (parent.getAsInteger(Events.SELF_ATTENDEE_STATUS) != 0 || parent.getAsInteger(Events.ACCESS_LEVEL) != 0) return false
    if (!style.accepts(master.content.colorRgb, parent.getAsInteger(Events.EVENT_COLOR)) ||
        style.logicalColor(parent.getAsInteger(Events.EVENT_COLOR)) != master.content.colorRgb) return false
    val expectedParent = eventValues(master, account)
    // A settled legacy master can survive an upgrade with a captured child and an unfinished receipt.
    // Accept its exact old pair for the observation; the assertion batch freezes the actual row.
    if (parent[Events.ORGANIZER] == null && parent.getAsInteger(Events.IS_ORGANIZER) == 0 &&
        expectedParent.getAsInteger(Events.IS_ORGANIZER) == 1) {
        expectedParent.putNull(Events.ORGANIZER)
        expectedParent.put(Events.IS_ORGANIZER, 0)
    }
    if (expectedParent.keySet().any { it !in setOf(Events.SYNC_DATA3, Events.EVENT_COLOR, Events.EVENT_COLOR_KEY) &&
            parent.getAsString(it) != expectedParent.getAsString(it) }) return false
    return parent.getAsInteger(Events.AVAILABILITY) == Events.AVAILABILITY_BUSY &&
        parent[Events.CUSTOM_APP_PACKAGE] == null && parent[Events.CUSTOM_APP_URI] == null
}

internal val OCCURRENCE_COLUMNS = arrayOf(Events._ID, Events.CALENDAR_ID, Events.DIRTY, Events.DELETED, Events.TITLE,
    Events.DESCRIPTION, Events.EVENT_LOCATION, Events.DTSTART, Events.DTEND, Events.ALL_DAY,
    Events.EVENT_TIMEZONE, Events.EVENT_END_TIMEZONE, Events.EVENT_COLOR, Events.EVENT_COLOR_KEY,
    Events.RRULE, Events.RDATE, Events.EXRULE, Events.EXDATE, Events.DURATION,
    Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID, Events.ORIGINAL_INSTANCE_TIME, Events.ORIGINAL_ALL_DAY,
    Events.ORGANIZER, Events.STATUS, Events.AVAILABILITY, Events.HAS_ALARM, Events.CUSTOM_APP_PACKAGE, Events.CUSTOM_APP_URI) +
    ATTACHMENT_SYNC_COLUMNS + OCCURRENCE_FLAGS
