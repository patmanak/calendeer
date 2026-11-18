// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.data.calendar

import android.content.ContentProviderOperation
import android.content.ContentValues
import android.database.DatabaseUtils
import android.net.Uri
import android.provider.CalendarContract.Events
import com.patmanak.proton.andcalendarbridge.sync.*
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection.Companion.OWNER_MARKER
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection.Companion.digest

/** Assert exact membership and slot ownership in the same Provider batch as the target write. */
internal fun AndroidCalendarProjection.occurrenceFamilyChecks(uri: Uri, calendar: Long, parent: Long,
    series: String, master: RemoteChange.Upsert, child: Long, original: RecurrencePoint,
    expectedSiblings: Map<String, RemoteChange.Upsert>? = null): List<ContentProviderOperation>? {
    val family = "(${Events.ORIGINAL_ID}=? OR (${Events.CALENDAR_ID}=? AND ${Events.ORIGINAL_SYNC_ID}=?))"
    val scope = arrayOf(parent.toString(), calendar.toString(), series)
    val slots = generatedOccurrenceSlots(master.content).mapTo(mutableSetOf(), ::recurrenceInstant)
    if (!slots.remove(recurrenceInstant(original))) return null
    val columns = arrayOf(Events._ID, Events.CALENDAR_ID, Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID,
        Events.ORIGINAL_INSTANCE_TIME, Events.ORIGINAL_ALL_DAY, Events._SYNC_ID, Events.SYNC_DATA1,
        Events.SYNC_DATA2, Events.SYNC_DATA4, Events.DIRTY, Events.DELETED)
    val checks = mutableListOf<ContentProviderOperation>()
    val siblings = mutableListOf<String>()
    val identities = mutableSetOf<String>()
    requirePermissions()
    resolver.query(uri, columns, family, scope, null)?.use { cursor ->
        if (cursor.count !in 1..(slots.size + 1)) return null
        while (cursor.moveToNext()) {
            val values = ContentValues().also { DatabaseUtils.cursorRowToContentValues(cursor, it) }
            val row = values.getAsLong(Events._ID)
            if (row == child) continue
            val remote = values.getAsString(Events._SYNC_ID) ?: return null
            if (expectedSiblings != null) {
                val sibling = expectedSiblings[remote] ?: return null
                if (values.getAsString(Events.SYNC_DATA2) != digest("revision-v1", sibling.revision.value) ||
                    values.getAsLong(Events.ORIGINAL_INSTANCE_TIME) != recurrenceInstant(requireNotNull(sibling.content.recurrence?.original))) return null
            }
            if (remote == series || remote != values.getAsString(Events.SYNC_DATA4) || !identities.add(remote) ||
                values.getAsString(Events.SYNC_DATA1) != OWNER_MARKER || values.getAsString(Events.SYNC_DATA2).isNullOrEmpty() ||
                values.getAsLong(Events.CALENDAR_ID) != calendar || values.getAsLong(Events.ORIGINAL_ID) != parent ||
                values.getAsString(Events.ORIGINAL_SYNC_ID) != series || values.getAsInteger(Events.DIRTY) != 0 ||
                values.getAsInteger(Events.DELETED) != 0 || !slots.remove(values.getAsLong(Events.ORIGINAL_INSTANCE_TIME)) ||
                values.getAsInteger(Events.ORIGINAL_ALL_DAY) != (if (original is RecurrencePoint.AllDay) 1 else 0)) return null
            siblings += row.toString()
            checks += ContentProviderOperation.newAssertQuery(uri).withSelection("${Events._ID}=?", arrayOf(row.toString()))
                .withValues(values).withExpectedCount(1).build()
        }
    } ?: return null
    if (expectedSiblings != null && expectedSiblings.keys != identities) return null
    // Excluding the individually asserted rows leaves exactly our target. A concurrent insert,
    // deletion, or relink fails the batch, including changes between the query and the write.
    val remaining = if (siblings.isEmpty()) family else
        "$family AND ${Events._ID} NOT IN (${siblings.joinToString(",") { "?" }})"
    checks += ContentProviderOperation.newAssertQuery(uri).withSelection(remaining, scope + siblings)
        .withValue(Events._ID, child).withValue(Events.CALENDAR_ID, calendar).withValue(Events.ORIGINAL_ID, parent)
        .withValue(Events.ORIGINAL_INSTANCE_TIME, recurrenceInstant(original))
        .withValue(Events.ORIGINAL_ALL_DAY, if (original is RecurrencePoint.AllDay) 1 else 0).withExpectedCount(1).build()
    return checks
}
