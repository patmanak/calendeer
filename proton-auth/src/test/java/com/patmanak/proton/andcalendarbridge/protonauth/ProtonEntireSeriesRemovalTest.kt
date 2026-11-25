// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.proton.core.domain.entity.UserId
import me.proton.core.network.domain.session.SessionId
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ProtonEntireSeriesRemovalTest {
    @Test fun sealedBatchBindsScopeAttemptMasterAndEveryOrderedRevision() = runTest {
        val f = Fixture()
        val sealed = requireNotNull(f.prepare())
        val codec = ProtonEntireSeriesRemovalCodec(f.seed.protector)
        val batch = codec.open(sealed)
        assertEquals(listOf(f.child.eventId to f.child.revision, f.master.eventId to f.master.revision), batch.members)
        assertEquals("""{"MemberID":"${f.seed.context.string("member")}","Events":[{"ID":"child","DeletionReason":0},{"ID":"master","DeletionReason":0}]}""",
            batch.request.toString())
        val key = sealed.key
        for (other in listOf(key.copy(id = MutationId("other")), key.copy(scope = key.scope.copy(generation = 9)),
            key.copy(masterId = EventId("child")), key.copy(revision = Revision("other")), key.copy(uid = "other"))) {
            assertTrue(runCatching { codec.open(sealed.copy(key = other)) }.isFailure)
        }
        val plain = f.seed.protector.open(sealed.protectedPayload)
        val mismatched = plain.replace("\"DeletionReason\":0", "\"DeletionReason\":1")
        assertTrue(runCatching { codec.open(sealed.copy(protectedPayload = f.seed.protector.seal(mismatched))) }.isFailure)
    }

    @Test fun changedRevisionBootstrapOrWriteContextCannotPrepareABatch() = runTest {
        for (mode in listOf("revision", "bootstrap", "permissions", "logout", "growth")) {
            val f = Fixture()
            f.afterVerified = {
                when (mode) {
                    "revision" -> f.rows["child"] = JsonObject(f.rows.getValue("child") + ("ModifyTime" to JsonPrimitive(2)))
                    "bootstrap" -> f.bootstrap = buildJsonObject { put("changed", true) }
                    "permissions" -> f.context = JsonObject(f.context + ("permissions" to JsonPrimitive(0)))
                    "logout" -> f.seed.current = null
                    "growth" -> f.listed += "unexpected"
                }
            }
            assertNull(mode, f.prepare())
        }
    }

    @Test fun requalificationReturnsTheSessionForTheExactFrozenPaginatedFamily() = runTest {
        val fixture = Fixture(100)
        val sealed = requireNotNull(fixture.prepare())
        fixture.listed.reverse()
        fixture.pages.clear()
        val previousContextReads = fixture.contextReads

        assertEquals(fixture.seed.initial, fixture.adapter.requalifyEntireSeriesRemoval(sealed, fixture.master) { it == fixture.seed.scope })
        assertEquals(listOf(0, 1, 0, 1), fixture.pages)
        assertEquals(previousContextReads + 2, fixture.contextReads)
        assertEquals(0, fixture.submissions)
    }

    @Test fun requalificationRefusesAnyChangeToTheFrozenFamilyOrRetainedMaster() = runTest {
        for (mode in listOf("added-child", "removed-child", "replaced-child", "child-revision", "master-revision",
            "master-profile", "duplicate", "mid-read-revision")) {
            val fixture = Fixture(2)
            if (mode == "added-child" || mode == "replaced-child") fixture.listed.remove("child-2")
            val sealed = requireNotNull(fixture.prepare())
            fun changeRow(id: String) {
                fixture.rows[id] = JsonObject(fixture.rows.getValue(id) + ("ModifyTime" to JsonPrimitive(2)))
            }
            when (mode) {
                "added-child" -> fixture.listed += "child-2"
                "removed-child" -> fixture.listed.remove("child-2")
                "replaced-child" -> { fixture.listed.remove("child"); fixture.listed += "child-2" }
                "child-revision" -> changeRow("child")
                "master-revision" -> changeRow("master")
                "duplicate" -> fixture.listed += "child"
                "mid-read-revision" -> {
                    var verifiedChildren = 0
                    fixture.afterVerified = { if (++verifiedChildren == 2) changeRow("child") }
                }
            }
            val master = if (mode == "master-profile") fixture.master.copy(content = fixture.master.content.copy(title = "Different"))
                else fixture.master
            assertNull(mode, fixture.adapter.requalifyEntireSeriesRemoval(sealed, master) { true })
            assertEquals(mode, 0, fixture.submissions)
        }
    }

    @Test fun requalificationRefusesChangedContextBootstrapSessionAndAdmission() = runTest {
        for (mode in listOf("new-member", "permissions", "bootstrap", "foreign-account", "replacement-session", "revoked")) {
            val fixture = Fixture()
            val sealed = requireNotNull(fixture.prepare())
            var admitted = true
            when (mode) {
                "new-member" -> fixture.context = JsonObject(fixture.context + ("member" to JsonPrimitive("replacement")))
                "permissions" -> fixture.afterVerified = {
                    fixture.context = JsonObject(fixture.context + ("permissions" to JsonPrimitive(17)))
                }
                "bootstrap" -> fixture.afterVerified = { fixture.bootstrap = buildJsonObject { put("changed", true) } }
                "foreign-account" -> fixture.seed.current = fixture.seed.initial.copy(userId = UserId("foreign"))
                "replacement-session" -> fixture.afterVerified = {
                    fixture.seed.current = fixture.seed.initial.copy(sessionId = SessionId("replacement"))
                }
                "revoked" -> fixture.afterVerified = { admitted = false }
            }
            assertNull(mode, fixture.adapter.requalifyEntireSeriesRemoval(sealed, fixture.master) { admitted })
            assertEquals(mode, 0, fixture.submissions)
        }
    }

    @Test fun requalificationPropagatesCancellationAndOnlyTheNextInvocationCanResume() = runTest {
        val fixture = Fixture()
        val sealed = requireNotNull(fixture.prepare())
        fixture.afterVerified = { throw CancellationException("Interrupted fixture read") }
        try {
            fixture.adapter.requalifyEntireSeriesRemoval(sealed, fixture.master) { true }
            fail("Cancellation must propagate")
        } catch (_: CancellationException) { }
        fixture.afterVerified = {}
        assertEquals(fixture.seed.initial, fixture.adapter.requalifyEntireSeriesRemoval(sealed, fixture.master) { true })
        assertEquals(0, fixture.submissions)
    }

    @Test fun completeMultiplePagesFreezeAllDetachedRevisionsBeforeTheMaster() = runTest {
        val f = Fixture(100)
        f.listed.reverse()
        val batch = ProtonEntireSeriesRemovalCodec(f.seed.protector).open(requireNotNull(f.prepare()))
        assertEquals(f.children.values.map { it.eventId to it.revision } + (f.master.eventId to f.master.revision), batch.members)
        assertEquals(listOf(0, 1, 0, 1), f.pages)
    }

    @Test fun mixedResponsesAreMappedByIndexAndAmbiguousIndexesCannotDonateSuccess() = runTest {
        val f = Fixture()
        val batch = ProtonEntireSeriesRemovalCodec(f.seed.protector).open(requireNotNull(f.prepare()))
        val success = """{"Index":0,"Response":{"Code":1000}}"""
        val failure = """{"Index":1,"Response":{"Code":2501,"Error":"missing"}}"""
        fun parse(entries: String) = batch.reportedOutcomes("""{"Code":1001,"Responses":[$entries]}""")
        assertEquals(mapOf(f.child.eventId to ProtonDeleteResponse.ReportedSuccess, f.master.eventId to
            ProtonDeleteResponse.ReportedFailure(2501)), parse("$failure,$success"))
        for (entries in listOf("", success, "$success,$success", "$success,${failure.replace("1,", "2,")}",
            "$success,${failure.replace("\"Index\":1", "\"Index\":1,\"Index\":0")}")) assertNull(parse(entries))
    }

    @Test fun entireSeriesPermitSendsTheFrozenOperationsOnce() = runTest {
        val fixture = Fixture()
        val sealed = requireNotNull(fixture.prepare())
        val codec = ProtonEntireSeriesRemovalCodec(fixture.seed.protector)
        val session = fixture.seed.initial
        val permit = ProtonEntireSeriesDeleteDispatchAttempt(session, sealed, codec) { true }
        val request = permit.request()
        assertTrue(requireNotNull(request.body).isOneShot())
        var exchanges = 0
        val client = guardedClient { received ->
            exchanges++
            assertEquals("PUT", received.method)
            assertEquals("calendar-api.proton.me", received.url.host)
            assertEquals("https", received.url.scheme)
            assertEquals(listOf("calendar", "v1", sealed.key.scope.calendar.value, "events", "sync"), received.url.pathSegments)
            val sink = Buffer()
            requireNotNull(received.body).writeTo(sink)
            assertEquals("""{"MemberID":"${fixture.seed.context.string("member")}","Events":[{"ID":"child","DeletionReason":0},{"ID":"master","DeletionReason":0}]}""",
                sink.readUtf8())
            throw java.io.IOException("Synthetic response loss")
        }
        assertEquals("Synthetic response loss", assertThrows(java.io.IOException::class.java) {
            client.newCall(request.authenticatedAs(session)).execute().close()
        }.message)
        assertThrows(ProtonSingleDispatchDenied::class.java) {
            client.newCall(request.authenticatedAs(session)).execute().close()
        }
        assertEquals(1, exchanges)
    }

    @Test fun entireSeriesPermitRejectsTamperingAndCannotBorrowAnotherPermit() = runTest {
        val fixture = Fixture()
        val sealed = requireNotNull(fixture.prepare())
        val codec = ProtonEntireSeriesRemovalCodec(fixture.seed.protector)
        val clean = fixture.seed.protector.open(sealed.protectedPayload)
        val session = fixture.seed.initial
        val permit = ProtonEntireSeriesDeleteDispatchAttempt(session, sealed, codec) { true }
        val request = permit.request()
        val url = request.url
        val batch = codec.open(sealed).request.toString()
        val single = """{"MemberID":"member","Events":[{"ID":"master","DeletionReason":0}]}"""
        assertThrows(ProtonSingleDispatchDenied::class.java) { ProtonDeleteDispatchAttempt(url, batch) }
        for (tampered in listOf(clean.replace("\"DeletionReason\":0", "\"DeletionReason\":1"),
            clean.replace("\"id\":\"child\"", "\"id\":\"master\""),
            clean.replace("\"ID\":\"child\"", "\"ID\":\"master\""),
            clean.replace("\"DeletionReason\":0", "\"DeletionReason\":0,\"DeletionReason\":1"),
            clean.replace("\"ID\":\"child\"", "\"ID\":\"child\",\"Event\":{}"),
            " ".repeat(DeleteAttemptRecord.MAX_PAYLOAD_BYTES + 1))) {
            val forged = sealed.copy(protectedPayload = fixture.seed.protector.seal(tampered))
            assertThrows(ProtonSingleDispatchDenied::class.java) {
                ProtonEntireSeriesDeleteDispatchAttempt(session, forged, codec) { true }
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProtonEntireSeriesDeleteDispatchAttempt(session.copy(userId = UserId("foreign-account")), sealed, codec) { true }
        }
        val client = guardedClient { error("Unexpected exchange") }
        val legacy = ProtonDeleteDispatchAttempt(url, single)
        for (modified in listOf(
            request.newBuilder().url(url.newBuilder().setPathSegment(2, "other").build()).build(),
            request.newBuilder().url(url.newBuilder().host("foreign.invalid").build()).build(),
            request.newBuilder().url(url.newBuilder().addQueryParameter("extra", "1").build()).build(),
            request.newBuilder().get().build(), request.newBuilder().put(batch.toRequestBody()).build(),
            request.newBuilder().tag(ProtonEntireSeriesDeleteDispatchAttempt::class.java, null).build(),
            request.newBuilder().tag(ProtonDeleteDispatchAttempt::class.java, legacy).build(),
            legacy.request().newBuilder().tag(ProtonEntireSeriesDeleteDispatchAttempt::class.java, permit).build())) {
            assertThrows(ProtonSingleDispatchDenied::class.java) {
                client.newCall(modified.authenticatedAs(session)).execute().close()
            }
        }
        val legacyClient = guardedClient { submitted ->
            val sink = Buffer()
            requireNotNull(submitted.body).writeTo(sink)
            assertEquals(single, sink.readUtf8())
            Response.Builder().request(submitted).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{}".toResponseBody()).build()
        }
        legacyClient.newCall(legacy.request()).execute().use { assertEquals(200, it.code) }
    }

    @Test fun entireSeriesExchangeRequiresOneHeaderForTheFrozenAuthenticatedSession() = runTest {
        val fixture = Fixture()
        val sealed = requireNotNull(fixture.prepare())
        val codec = ProtonEntireSeriesRemovalCodec(fixture.seed.protector)
        val session = fixture.seed.initial
        val modifications: List<(Request) -> Request> = listOf(
            { it.newBuilder().removeHeader("x-pm-uid").build() },
            { it.newBuilder().header("x-pm-uid", "other-session").build() },
            { it.newBuilder().addHeader("x-pm-uid", session.sessionId.id).build() },
            { it.newBuilder().removeHeader("Authorization").build() },
            { it.newBuilder().header("Authorization", "Basic synthetic").build() },
            { it.newBuilder().addHeader("Authorization", "Bearer alternate").build() },
        )
        val client = guardedClient { error("Unexpected exchange") }
        for (modify in modifications) {
            val permit = ProtonEntireSeriesDeleteDispatchAttempt(session, sealed, codec) { true }
            val authenticated = permit.request().authenticatedAs(session)
            assertThrows(ProtonSingleDispatchDenied::class.java) { client.newCall(modify(authenticated)).execute().close() }
            assertFalse(permit.exchange(authenticated))
            assertThrows(ProtonSingleDispatchDenied::class.java) {
                requireNotNull(authenticated.body).writeTo(Buffer())
            }
        }
    }

    @Test fun entireSeriesBodyRequiresTheExchangeAndCurrentAdmission() = runTest {
        val fixture = Fixture()
        val sealed = requireNotNull(fixture.prepare())
        val codec = ProtonEntireSeriesRemovalCodec(fixture.seed.protector)
        val session = fixture.seed.initial
        val unclaimed = ProtonEntireSeriesDeleteDispatchAttempt(session, sealed, codec) { true }.request()
        assertThrows(ProtonSingleDispatchDenied::class.java) { requireNotNull(unclaimed.body).writeTo(Buffer()) }
        var allowed = true
        val deniedExchange = ProtonEntireSeriesDeleteDispatchAttempt(session, sealed, codec) { allowed }
        val deniedRequest = deniedExchange.request().authenticatedAs(session)
        assertTrue(deniedExchange.enter(deniedRequest))
        allowed = false
        assertFalse(deniedExchange.exchange(deniedRequest))
        allowed = true
        assertFalse(deniedExchange.exchange(deniedRequest))
        assertThrows(ProtonSingleDispatchDenied::class.java) { requireNotNull(deniedRequest.body).writeTo(Buffer()) }

        val permit = ProtonEntireSeriesDeleteDispatchAttempt(session, sealed, codec) { allowed }
        val request = permit.request().authenticatedAs(session)
        assertTrue(permit.enter(request))
        assertTrue(permit.exchange(request))
        allowed = false
        val sink = Buffer()
        val body = requireNotNull(request.body)
        assertThrows(ProtonSingleDispatchDenied::class.java) { body.writeTo(sink) }
        assertEquals(0L, sink.size)
        allowed = true
        assertFalse(permit.exchange(request))
        assertThrows(ProtonSingleDispatchDenied::class.java) { body.writeTo(sink) }
    }

    private fun Request.authenticatedAs(session: CatalogSession): Request = newBuilder()
        .header("x-pm-uid", session.sessionId.id).header("Authorization", "Bearer synthetic").build()

    // Exercise both production guard classes without opening a connection to the production-only URL.
    private fun guardedClient(exchange: (Request) -> Response): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(ProtonSingleDispatchApplicationGuard())
        .addInterceptor { chain ->
            ProtonSingleDispatchNetworkGuard().intercept(object : Interceptor.Chain by chain {
                override fun proceed(request: Request) = exchange(request)
            })
        }.build()

    @Test fun lostResponseRequiresEmptyUidAndEveryExactAbsenceUnderCurrentRights() = runTest {
        for (mode in listOf("lost", "child-present", "unknown", "foreign-id", "foreign-calendar", "growth", "revoked", "logout")) {
            val f = Fixture()
            val sealed = requireNotNull(f.prepare())
            f.listed.clear()
            f.read = { id ->
                if (id == "child") when (mode) {
                    "growth" -> f.listed += "unexpected"
                    "revoked" -> f.context = JsonObject(f.context + ("permissions" to JsonPrimitive(0)))
                    "logout" -> f.seed.current = null
                }
                when {
                    id == "child" && mode == "child-present" -> ProtonDeleteEventRead.Present(f.rows.getValue(id))
                    id == "master" && mode == "unknown" -> ProtonDeleteEventRead.Unknown
                    mode == "foreign-id" -> ProtonDeleteEventRead.Absent(f.seed.scope.calendar.value, "other")
                    mode == "foreign-calendar" -> ProtonDeleteEventRead.Absent("other", id)
                    else -> ProtonDeleteEventRead.Absent(f.seed.scope.calendar.value, id)
                }
            }
            assertEquals(mode, mode == "lost", f.adapter.inspectEntireSeriesAbsence(sealed) { it == f.seed.scope })
            if (mode == "lost") assertEquals(listOf("child", "master"), f.exactReads)
        }
    }

    @Test fun interruptedInspectionPropagatesCancellationAndCanInspectAgainWithoutSending() = runTest {
        val f = Fixture()
        val sealed = requireNotNull(f.prepare())
        f.listed.clear()
        f.read = { throw CancellationException("fixture") }
        try { f.adapter.inspectEntireSeriesAbsence(sealed) { true }; fail("Cancellation must propagate") }
        catch (_: CancellationException) { }
        f.read = { ProtonDeleteEventRead.Absent(f.seed.scope.calendar.value, it) }
        assertTrue(f.adapter.inspectEntireSeriesAbsence(sealed) { true })
    }

    private class Fixture(numberOfChildren: Int = 1) {
        val seed = DeleteSubmissionFixture()
        var context = seed.context
        var bootstrap = seed.bootstrap
        val uid = "series@fixture.invalid"
        val childIds = (1..numberOfChildren).map { if (it == 1) "child" else "child-$it" }
        val listed = (listOf("master") + childIds).toMutableList()
        val pages = mutableListOf<Int>()
        val rows = listed.associateWith { id -> buildJsonObject {
            put("ID", id); put("CalendarID", seed.scope.calendar.value); put("UID", uid); put("ModifyTime", 1)
        } }.toMutableMap()
        val start = LocalDate.of(2030, 3, 30)
        val master = RemoteChange.Upsert(EventId("master"), rows.getValue("master").revision(bootstrap), EventContent("Series",
            EventTime.AllDay(start, start.plusDays(1)), recurrence = EventRecurrence(uid, "FREQ=DAILY;COUNT=${numberOfChildren + 1}"), details = EventDetails()))
        val children = childIds.mapIndexed { index, id ->
            id to RemoteChange.Upsert(EventId(id), rows.getValue(id).revision(bootstrap),
                master.content.copy(recurrence = EventRecurrence(uid, original = RecurrencePoint.AllDay(start.plusDays(index + 1L)))))
        }.toMap()
        val child get() = children.getValue("child")
        val exactReads = mutableListOf<String>()
        var read: (String) -> ProtonDeleteEventRead = { error("Unexpected absence inspection") }
        var afterVerified: () -> Unit = {}
        var contextReads = 0
        var submissions = 0
        val sessions = CatalogSessionSource { seed.current }
        val imports = object : EventImportRemote {
            override suspend fun page(session: CatalogSession, calendar: String, window: EventWindow): EncryptedEventPage = error("No window lookup")
            override suspend fun bootstrap(session: CatalogSession, calendar: String) = this@Fixture.bootstrap
        }
        val verifier = CreateEventVerifier { _, _, _, _, _, _ -> error("No simple event") }
        val family = ProtonCreatedEventReadback(sessions, object : CreateReadbackRemote {
            override suspend fun byUid(session: CatalogSession, calendar: String, uid: String, page: Int): List<JsonObject> {
                pages += page
                return listed.drop(page * 100).take(100).map { id ->
                    buildJsonObject { put("ID", id); put("UID", uid); put("CalendarID", calendar) }
                }
            }
            override suspend fun event(session: CatalogSession, calendar: String, id: String) = rows.getValue(id)
        }, imports, verifier, removalVerifier = SeriesFamilyEventVerifier { _, _, _, row, _ ->
            if (row.string("ID") == "master") master else children.getValue(row.string("ID")).also { afterVerified() }
        })
        val adapter = ProtonDeleteSubmissionAdapter(seed.protector, sessions, { _, _, _ -> contextReads++; context }, object : DeleteSubmissionRemote {
            override suspend fun send(session: CatalogSession, calendar: String, request: JsonObject, allowsTransport: () -> Boolean): String {
                submissions++
                error("Series preparation and recovery must never submit")
            }
            override suspend fun event(session: CatalogSession, calendar: String, id: String): ProtonDeleteEventRead {
                exactReads += id
                return read(id)
            }
        }, imports, verifier, family)
        suspend fun prepare() = adapter.prepareEntireSeriesRemoval(MutationId("fixture-request"), seed.scope, master) { it == seed.scope }
    }
}
