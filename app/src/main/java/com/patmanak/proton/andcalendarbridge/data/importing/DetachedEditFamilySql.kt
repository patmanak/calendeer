// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.data.importing

import android.database.sqlite.SQLiteDatabase
import com.patmanak.proton.andcalendarbridge.sync.*

/** Reads all indexed members on the caller's transaction. No partial family can qualify a detached write. */
internal object DetachedEditFamilySql {
    fun read(db: SQLiteDatabase, scope: CalendarScope, child: RemoteChange.Upsert,
        echo: RemoteChange.Upsert? = null): DetachedEditProfile? {
        val recurrence = child.content.recurrence ?: return null
        if (recurrence.original == null || !ImportStoreLocalPreparations.activeProjectionScope(db, scope)) return null
        val sql = """SELECT s.event,s.role,r.payload,b.payload,b.representation,
            EXISTS(SELECT 1 FROM deferred_events d WHERE d.scope=s.scope AND d.event=s.event),
            EXISTS(SELECT 1 FROM projection_receipts p WHERE p.scope=s.scope AND p.event=s.event),
            EXISTS(SELECT 1 FROM local_edits l WHERE l.scope=s.scope AND l.event=s.event),
            length(CAST(b.payload AS BLOB))
            FROM series_members s LEFT JOIN records r ON r.scope=s.scope AND r.event=s.event
            LEFT JOIN projection_bases b ON b.scope=s.scope AND b.event=s.event
            WHERE s.scope=? AND s.uid=? LIMIT 368"""
        var master: RemoteChange.Upsert? = null
        val siblings = mutableListOf<RemoteChange.Upsert>()
        var found = false
        var inspected = 0
        var retainedBytes = 0L
        ImportSqlValues.stagedQuery(db, sql, arrayOf(ImportPayloadCodec.key(scope), recurrence.uid)).use { rows ->
            while (rows.moveToNext()) {
                if (++inspected > 367) return null
                if (rows.isNull(2) || rows.getInt(5) != 0 || rows.getInt(6) != 0) return null
                val remote = ImportPayloadCodec.decodeChange(rows.getString(2))
                if (remote is RemoteChange.Deleted && rows.isNull(3)) continue
                if (remote !is RemoteChange.Upsert || rows.isNull(3)) return null
                if (rows.getString(0) != child.eventId.value) {
                    retainedBytes += rows.getLong(8)
                    if (retainedBytes > PersonalEditPreparation.MAX_PAYLOAD_BYTES) return null
                }
                val base = ImportPayloadCodec.decodeChange(rows.getString(3)) as? RemoteChange.Upsert ?: return null
                if (base.eventId.value != rows.getString(0) || base.content.recurrence?.uid != recurrence.uid) return null
                val target = base.eventId == child.eventId
                if (remote != base && !(target && echo == remote)) return null
                if (rows.getInt(7) != 0 && !target) return null
                val reference = ProjectionRepresentationCodec.decode(base, rows.getString(4))
                if (reference != null && reference.representation != ProjectionRepresentation.DIRECT_V1) return null
                if (rows.getString(1) == "master") {
                    if (master != null || target || !base.content.recurrence!!.isMaster) return null
                    master = base
                } else if (target) {
                    if (base != child) return null
                    found = true
                } else {
                    if (siblings.size >= 365 || base.content.recurrence?.original == recurrence.original) return null
                    siblings.add(base)
                }
            }
        }
        val anchor = master ?: return null
        if (!found) return null
        return try { DetachedEditProfile(anchor, siblings).also { it.freezeChild(child) } }
            catch (_: IllegalArgumentException) { null }
    }
}
