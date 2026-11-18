// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** Exercise the same projection contract through each import entry point and its own checkpoint. */
internal suspend fun assertSeriesEditorRefresh(store: InMemorySyncStore, scope: CalendarScope, format: AdapterFormat,
    original: RemoteChange.Upsert, refresh: suspend (RemoteChange.Upsert) -> Unit) {
    val initial = store.snapshot(scope)
    val master = original.copy(content = original.content.copy(details = EventDetails(),
        recurrence = EventRecurrence("fixture-series", "FREQ=DAILY;COUNT=3")))
    val local = Mutation(MutationId("local"), scope, format, MutationKind.UPDATE, master.eventId,
        master.revision, master.content.copy(title = "Phone edit"))
    for (before in listOf(false, true)) for (after in listOf(false, true)) for (pending in listOf(false, true)) {
        val old = master.copy(personalSeriesEditorEligible = before)
        val observation = master.copy(personalSeriesEditorEligible = after)
        store.seed(scope, initial.copy(remote = mutableMapOf(master.eventId to old),
            mutations = if (pending) mutableMapOf(local.id to local) else mutableMapOf()))
        refresh(observation)
        val state = store.snapshot(scope)
        assertEquals(after, (state.remote.getValue(master.eventId) as RemoteChange.Upsert).personalSeriesEditorEligible)
        if (pending || before == after) assertTrue(state.projections.isEmpty())
        else {
            val queued = state.projections.getValue(master.eventId).change as RemoteChange.Upsert
            assertEquals(observation, queued)
            assertEquals(after, queued.personalSeriesEditorEligible)
        }
        assertEquals(if (pending) local else null, state.mutations[local.id])
    }
}
