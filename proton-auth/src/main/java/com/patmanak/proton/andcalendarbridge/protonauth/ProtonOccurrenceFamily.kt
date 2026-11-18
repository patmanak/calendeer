// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*
import kotlinx.serialization.json.*

internal class OccurrenceFamilyObservation(val source: JsonObject, val bootstrap: JsonObject,
    val siblings: JsonObject, val created: RemoteChange.Upsert?)

/** Complete authenticated UID reads. A sibling's revision covers the entire GET and calendar settings. */
internal class ProtonOccurrenceFamily(sessions: CatalogSessionSource, private val events: EventImportRemote,
    private val remote: CreateReadbackRemote, private val masterVerifier: SeriesFamilyEventVerifier,
    private val childVerifier: OccurrenceChildVerifier) {
    private val readback = ProtonCreatedEventReadback(sessions, remote, events,
        CreateEventVerifier { _, _, _, _, _, _ -> null })

    suspend fun observe(session: CatalogSession, scope: CalendarScope, candidate: OccurrenceEditCandidate,
        retained: ProtonOccurrenceSubmission? = null, hint: String? = null,
        checkSession: suspend () -> Unit): OccurrenceFamilyObservation {
        val master = candidate.master
        val masterId = master.eventId.value
        val recurrence = requireNotNull(master.content.recurrence)
        val uid = recurrence.uid
        val calendar = scope.calendar.value
        // At most one detached child per generated slot. Preparation must leave the target free.
        val maximum = if (retained == null) CreateSeriesRule.parse(requireNotNull(recurrence.rule)).count
            else retained.siblings.size + 2
        suspend fun members() = readback.uidFamily(session, scope, uid, maximum, checkpoint = checkSession)
            ?: createUnavailable(CreatePreparationFailure.RETRY)
        suspend fun row(id: String): JsonObject {
            val result = remote.event(session, calendar, id)
            checkSession()
            require(result.string("ID") == id && result.string("UID") == uid && result.string("CalendarID") == calendar)
            return result
        }
        checkSession()
        val ids = members()
        if (masterId !in ids) createUnavailable(CreatePreparationFailure.CONTEXT)
        val newId = retained?.let {
            val previous = it.siblings.keys + masterId
            require(ids.containsAll(previous))
            (ids - previous).single().also { id -> require(hint == null || hint == id) }
        }
        val bootstrap = events.bootstrap(session, calendar)
        checkSession()
        val source = row(masterId)
        require(retained == null || source == retained.source)
        require(source["RecurrenceID"] in setOf(null, JsonNull) &&
            source["Exdates"] in setOf(null, JsonNull, JsonArray(emptyList())))
        val signedMaster = masterVerifier.verify(session, calendar, bootstrap, source, uid)
        checkSession()
        if (signedMaster == null) createUnavailable(CreatePreparationFailure.RETRY)
        require(signedMaster == master)

        val profile = DetachedEditProfile(master, emptyList())
        val occupied = mutableSetOf(candidate.original)
        val siblings = buildJsonObject {
            for (id in (ids - masterId).sorted()) {
                if (id == newId) continue
                val sibling = row(id)
                val actual = childVerifier.verify(session, calendar, bootstrap, sibling, uid)
                checkSession()
                if (actual == null) createUnavailable(CreatePreparationFailure.RETRY)
                require(actual.eventId.value == id && actual.revision == sibling.revision(bootstrap))
                qualifySeriesRemovalRow(sibling, actual.content)
                val child = profile.freezeChild(actual)
                require(occupied.add(requireNotNull(child.content.recurrence?.original)))
                putJsonObject(id) {
                    put("revision", actual.revision.value)
                    put("slot", sibling.number("RecurrenceID"))
                }
            }
        }
        require(retained == null || siblings == retained.siblings)
        val created = if (newId != null && retained != null) {
            val child = row(newId)
            qualifyOccurrenceChild(child, retained)
            val actual = childVerifier.verify(session, calendar, bootstrap, child, uid)
            checkSession()
            require(actual != null && actual.eventId.value == newId &&
                normalizedCreateReadback(actual.content) == normalizedCreateReadback(candidate.content))
            actual.copy(content = candidate.content)
        } else null

        // Detect an edit during the signed reads even when the set of IDs is unchanged.
        for ((id, witness) in siblings) require(row(id).revision(bootstrap).value == witness.jsonObject.string("revision"))
        require(members() == ids)
        return OccurrenceFamilyObservation(source, bootstrap, siblings, created)
    }
}
