// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.data.importing

import android.database.sqlite.SQLiteDatabase
import com.patmanak.proton.andcalendarbridge.data.importing.ImportPayloadCodec.key
import com.patmanak.proton.andcalendarbridge.sync.LocalEditIntent
import com.patmanak.proton.andcalendarbridge.sync.LocalEditState

/** Caller has retired any unsent journal request. Archive and replace the observable draft atomically. */
internal fun replaceGuestDraft(db: SQLiteDatabase, mutations: ImportStoreLocalMutationSql,
    archives: ConflictArchiveSql, previous: LocalEditIntent, replacement: LocalEditIntent): Boolean {
    val scope = previous.scope
    val event = previous.base.eventId
    if (previous.guestChange == null || previous.state != LocalEditState.PAUSED ||
        replacement.copy(id = previous.id, content = previous.content) != previous ||
        replacement.id == previous.id || !mutations.guestAcknowledgementSource(db, previous, null, false)) return false
    checkNotNull(archives.ensure(scope, event, force = true))
    check(db.delete("local_edits", "scope=? AND event=? AND mutation=? AND kind='UPDATE'",
        arrayOf(key(scope), event.value, previous.id.value)) == 1)
    mutations.captureLocalEdit(db, replacement)
    return true
}
