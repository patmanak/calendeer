// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*
import java.time.Instant
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ProtonDetachedUpdateSubmissionTest {
    @Test fun lostResponseInspectsOnlyTheSameChildAndRequiresTheOriginalFamily() = runTest {
        val f = PersonalSubmissionFixture()
        val time = f.intent.base.content.time as EventTime.Timed
        val uid = f.originalRow.string("UID")
        val point = RecurrencePoint.Timed(time.start)
        val original = JsonObject(f.originalRow + mapOf("RecurrenceID" to JsonPrimitive(time.start.epochSecond),
            "IsPersonalSingleEdit" to JsonPrimitive(true)))
        val child = f.intent.base.copy(revision = original.revision(f.bootstrap),
            content = f.intent.base.content.copy(recurrence = EventRecurrence(uid, original = point)))
        val master = child.copy(eventId = EventId("master"), content = child.content.copy(
            recurrence = EventRecurrence(uid, rule = "FREQ=DAILY;COUNT=3")))
        val intent = f.intent.copy(base = child, content = child.content.copy(title = "Edited"),
            detachedProfile = DetachedEditProfile(master, emptyList()))
        val parts = ProtonTimestampedSharedPersonal(original, f.fragments.clearSharedPart, f.fragments.encryptedSharedPart, true)
        val preparation = ProtonPersonalPreparationCodec(f.protector).sealDetached(intent, uid, f.timestamp, parts)
        val after = JsonObject(original + mapOf("SharedEvents" to JsonArray(listOf(parts.clearSharedPart, parts.encryptedSharedPart)),
            "ModifyTime" to JsonPrimitive(5), "IsPersonalSingleEdit" to JsonPrimitive(false)))
        val updated = child.copy(revision = after.revision(f.bootstrap), content = intent.content)
        var calls = 0
        var familyIntact = true
        val adapter = ProtonPersonalUpdateSubmissionAdapter(object : CalendarPersonalPreparationPort {
            override val personalFormat = PERSONAL_PREPARATION_FORMAT
            override val detachedFormat = ProtonPersonalEditProfile.DETACHED.preparationFormat
            override suspend fun preparePersonal(intent: LocalEditIntent, timestamp: Instant): PersonalEditPreparation =
                error("Unexpected personal preparation")
            override suspend fun prepareDetached(intent: LocalEditIntent, timestamp: Instant, admit: (CalendarScope) -> Boolean) =
                preparation.takeIf { admit(intent.scope) }
        }, f.protector, { f.initial }, { _, _, check -> check(); f.context }, object : DetachedUpdateSubmissionRemote {
            override suspend fun send(session: CatalogSession, calendar: String, request: JsonObject, allowsTransport: () -> Boolean): String =
                error("Unexpected ordinary personal send")
            override suspend fun sendDetached(session: CatalogSession, calendar: String, request: JsonObject, allowsTransport: () -> Boolean): String {
                assertTrue(allowsTransport())
                assertEquals(PersonalUpdateAttemptState.OUTCOME_UNKNOWN, f.journal.stored!!.state)
                assertEquals(child.eventId.value, request.array("Events").single().jsonObject.string("ID"))
                calls++
                familyIntact = false
                throw java.io.IOException("lost response")
            }
            override suspend fun event(session: CatalogSession, calendar: String, id: String): JsonObject {
                assertEquals(child.eventId.value, id)
                return after
            }
        }, object : EventImportRemote {
            override suspend fun bootstrap(session: CatalogSession, calendar: String) = f.bootstrap
            override suspend fun page(session: CatalogSession, calendar: String, window: EventWindow): EncryptedEventPage =
                error("Unexpected search")
        }, CreateEventVerifier { _, _, _, _, _, _ -> error("Unexpected simple verification") },
            childVerifier = OccurrenceChildVerifier { _, _, _, _, _ -> updated },
            detachedQualification = DetachedEditQualification { _, _, target, check ->
                check()
                require(familyIntact && target in setOf(child, updated))
                9
            })
        val id = PersonalUpdateAttemptIdentity.requestId(preparation, ProtonPersonalEditProfile.DETACHED.requestFormat)
        val attempt = requireNotNull(adapter.prepareSubmission(id, preparation) { true })
        f.journal.stored = attempt
        familyIntact = false
        assertEquals(PersonalUpdateSubmissionObservation.Unknown, adapter.submit(attempt, f.journal, { true }, { true }, { true }))
        assertEquals(0, calls)
        assertEquals(PersonalUpdateAttemptState.PREPARED, f.journal.stored!!.state)
        familyIntact = true
        assertEquals(PersonalUpdateSubmissionObservation.Unknown, adapter.submit(attempt, f.journal, { true }, { true }, { true }))
        val uncertain = f.journal.stored!!
        assertEquals(PersonalUpdateAttemptState.OUTCOME_UNKNOWN, uncertain.state)
        assertEquals(PersonalUpdateSubmissionObservation.Unknown, adapter.inspect(uncertain, f.journal) { true })
        familyIntact = true
        assertEquals(PersonalUpdateSubmissionObservation.Unknown, adapter.submit(uncertain, f.journal, { true }, { true }, { true }))
        val evidence = adapter.inspect(uncertain, f.journal) { true } as PersonalUpdateSubmissionObservation.Verified
        assertEquals(updated, evidence.event)
        assertEquals(1, calls)
    }
}
