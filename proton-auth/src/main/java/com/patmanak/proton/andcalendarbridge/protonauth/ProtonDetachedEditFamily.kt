// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*
import kotlinx.serialization.json.*

internal fun interface DetachedEditQualification {
    suspend fun qualify(session: CatalogSession, intent: LocalEditIntent, target: RemoteChange.Upsert,
        checkpoint: suspend () -> Unit): Int
}

/** A new family read is mandatory both before the journal claim and at readback. */
internal class ProtonDetachedEditFamily(private val family: ProtonCreatedEventReadback,
    private val remote: CreateReadbackRemote, private val events: EventImportRemote,
    private val masterVerifier: SeriesFamilyEventVerifier, private val childVerifier: OccurrenceChildVerifier) : DetachedEditQualification {
    override suspend fun qualify(session: CatalogSession, intent: LocalEditIntent, target: RemoteChange.Upsert,
        checkpoint: suspend () -> Unit): Int {
        val profile = requireNotNull(intent.detachedProfile)
        val master = profile.master
        val uid = requireNotNull(master.content.recurrence).uid
        val calendar = intent.scope.calendar.value
        require(target.eventId == intent.base.eventId && target.content.recurrence == intent.base.content.recurrence)
        val expected = (listOf(master, target) + profile.siblings).associateBy { it.eventId.value }
        suspend fun members() {
            val ids = family.uidFamily(session, intent.scope, uid, expected.size, checkpoint = checkpoint)
                ?: localEditUnavailable(LocalEditPreparationFailure.RETRY)
            if (ids != expected.keys) localEditUnavailable(LocalEditPreparationFailure.CONFLICT)
        }
        checkpoint()
        members()
        val bootstrap = events.bootstrap(session, calendar)
        checkpoint()
        suspend fun row(id: String): JsonObject {
            val row = remote.event(session, calendar, id)
            checkpoint()
            require(row.string("ID") == id && row.string("UID") == uid && row.string("CalendarID") == calendar)
            if (row.revision(bootstrap) != expected.getValue(id).revision) localEditUnavailable(LocalEditPreparationFailure.CONFLICT)
            return row
        }
        val source = row(master.eventId.value)
        if (masterVerifier.verify(session, calendar, bootstrap, source, uid) != master)
            localEditUnavailable(LocalEditPreparationFailure.CONFLICT)
        checkpoint()
        val clear = source.array("SharedEvents").single { it.jsonObject.number("Type") == 2L }.jsonObject
        val sequence = ProtonDetachedEventPatch.sequence(clear.string("Data"))
        for (child in listOf(target) + profile.siblings) {
            val actual = row(child.eventId.value)
            qualifySeriesRemovalRow(actual, child.content)
            if (childVerifier.verify(session, calendar, bootstrap, actual, uid) != child)
                localEditUnavailable(LocalEditPreparationFailure.CONFLICT)
            checkpoint()
        }
        for (id in expected.keys) row(id)
        val latestBootstrap = events.bootstrap(session, calendar)
        checkpoint()
        if (latestBootstrap != bootstrap) localEditUnavailable(LocalEditPreparationFailure.CONFLICT)
        members()
        return sequence
    }
}
