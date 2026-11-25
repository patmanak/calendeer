// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge

import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Events
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection
import com.patmanak.proton.andcalendarbridge.data.importing.ImportStore
import com.patmanak.proton.andcalendarbridge.data.outgoing.CreateAttemptStore
import com.patmanak.proton.andcalendarbridge.data.outgoing.GuestOrganizerDelivery
import com.patmanak.proton.andcalendarbridge.data.outgoing.SystemCreateWorkStore
import com.patmanak.proton.andcalendarbridge.data.outgoing.TitleUpdateAttemptStore
import com.patmanak.proton.andcalendarbridge.protonauth.ProtonAuthentication
import com.patmanak.proton.andcalendarbridge.protonauth.ProtonCreateSubmissionProbe
import com.patmanak.proton.andcalendarbridge.sync.*
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Live opt-in only. The seed has no guests. Each authorized Mail operation uses one frozen owner. */
class CalendarGuestFixtureLiveDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun qualifyOneOrganizerEventAndGuest() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("guestFixturePhase")
        assumeTrue(phase in setOf("OPEN", "SEED", "PROJECT", "PREPARE_REQUEST", "PREPARE_CANCEL",
            "REQUEST", "CANCEL", "INSPECT_REQUEST", "INSPECT_CANCEL", "VERIFY_WORKER_REQUEST", "VERIFY_WORKER_CANCEL", "CLOSE"))
        val token = requireNotNull(args.getString("guestFixtureToken"))
        val accountHash = requireNotNull(args.getString("guestAccountHash"))
        val guestHash = requireNotNull(args.getString("guestRecipientHash"))
        require(token.matches(Regex("[a-f0-9]{12}")) && listOf(accountHash, guestHash).all { it.matches(Regex("[a-f0-9]{64}")) })
        val app = compose.activity.application as BridgeApplication
        val prefs = app.getSharedPreferences("guest-fixture-$token", Context.MODE_PRIVATE)
        compose.waitUntil(60_000) { app.imports.state.value.let { it.authenticated && it.hasPermission && it.selections.isNotEmpty() } }
        val account = app.imports.state.value.selections.map { it.scope.account }.distinct().single()
        check(ProtonCreateSubmissionProbe.matchesAccount(app, account, accountHash))
        val dedicated = "Calendeer QA Guest Delivery"
        if (phase == "OPEN") compose.runOnUiThread { app.calendarCatalog.refresh() }
        compose.waitUntil(60_000) { app.imports.state.value.selections.any {
            it.scope.account == account && it.summary.title == dedicated && it.available } }
        val selected = app.imports.state.value.selections.single {
            it.scope.account == account && it.summary.title == dedicated && it.available }
        val target = selected.scope
        fun observe(scope: CalendarScope) = scope == target && app.imports.state.value.let { state ->
            state.authenticated && state.hasPermission && state.selections.any { it.scope == scope && it.enabled && it.available }
        }
        SystemCreateWorkStore(app).use { modes ->
            fun write(scope: CalendarScope) = observe(scope) && modes.modeEnabled(scope)
            val native = AndroidCalendarProjection(app).apply { admitOperation = { observe(target) } }
            if (phase == "OPEN" && !prefs.contains("account")) {
                check(prefs.edit().putString("account", accountHash).putString("recipient", guestHash)
                    .putString("calendar", digest(target.calendar.value)).putLong("generation", target.generation)
                    .putBoolean("was-synced", selected.enabled).putBoolean("was-editable", modes.modeEnabled(target)).commit())
            }
            check(prefs.getString("account", null) == accountHash && prefs.getString("recipient", null) == guestHash &&
                prefs.getString("calendar", null) == digest(target.calendar.value) && prefs.getLong("generation", -1) == target.generation)
            if (phase == "CLOSE") {
                if (!prefs.getBoolean("was-editable", false) && modes.modeEnabled(target))
                    compose.runOnUiThread { app.systemCreates.setEnabled(selected, false, unified = true) }
                check(modes.modeEnabled(target) == prefs.getBoolean("was-editable", false))
                if (!prefs.getBoolean("was-synced", true) && selected.enabled) {
                    compose.runOnUiThread { app.imports.setEnabled(selected, false) }
                    compose.waitUntil(240_000) { app.imports.state.value.selections.any { it.scope == target && !it.enabled } }
                }
                return@runBlocking
            }
            if (phase == "OPEN") {
                check(app.imports.state.value.selections.none { it.scope != target && modes.modeEnabled(it.scope) })
                TitleUpdateAttemptStore(app).use { shared ->
                    shared.readableDatabase.rawQuery("SELECT 1 FROM personal_update_attempts WHERE account=? AND calendar=? " +
                        "AND completion IS NULL LIMIT 1", arrayOf(account.value, target.calendar.value)).use {
                        check(!it.moveToFirst()) { "Dedicated calendar retains pending personal work" }
                    }
                }
                SystemWorkerFixtureAudit.assertQuiescent(app, native, target, allowPendingIncoming = true)
                if (!selected.enabled) compose.runOnUiThread { app.imports.setEnabled(selected, true) }
                compose.waitUntil(60_000) { observe(target) }
                val enabled = app.imports.state.value.selections.single { it.scope == target && it.enabled && it.available }
                SystemWorkerFixtureAudit.assertQuiescent(app, native, target, allowPendingIncoming = true)
                if (!modes.modeEnabled(target)) compose.runOnUiThread { app.systemCreates.setEnabled(enabled, true, unified = true) }
                check(write(target))
                return@runBlocking
            }
            check(observe(target))
            val title = "Calendeer guest $token"
            if (phase == "SEED") {
                check(write(target))
                if (!prefs.contains("seed-stamp")) check(prefs.edit().putString("seed-stamp", now().toString()).commit())
                val stamp = Instant.parse(prefs.getString("seed-stamp", null))
                val start = stamp.atZone(ZoneOffset.UTC).toLocalDate().plusDays(3).atTime(12, 0).toInstant(ZoneOffset.UTC)
                val draft = CalendarCreateDraft(target, MutationId("guest-seed-$token"), stamp,
                    EventContent(title, EventTime.Timed(start, start.plusSeconds(3600), ZoneOffset.UTC),
                        colorRgb = 0x8080ff, details = EventDetails()))
                seed(app, prefs, draft, ::write)
                return@runBlocking
            }
            val event = EventId(requireNotNull(prefs.getString("event", null)))
            val revision = Revision(requireNotNull(prefs.getString("seed-revision", null)))
            if (phase == "PROJECT") {
                awaitProjection(app, native, target, event, revision, title, 0, prefs)
                return@runBlocking
            }
            val action = requireNotNull(phase)
            val method = GuestMailMethod.valueOf(action.substringAfterLast('_'))
            val send = action == method.name
            if (send) check(args.getString("guestAuthorizeMethod") == method.name && write(target))
            val recipient = requireNotNull(args.getString("guestRecipient"))
            require(recipient == recipient.trim() && recipient.matches(Regex("[^@\\s]+@[^@\\s]+")) && digest(recipient) == guestHash)
            if (action.startsWith("VERIFY_WORKER_")) {
                verifyWorker(app, native, target, event, revision, prefs, title, recipient, method, ::observe)
                return@runBlocking
            }
            val before = if (method == GuestMailMethod.REQUEST) revision else {
                check(prefs.getBoolean("REQUEST-complete", false))
                Revision(requireNotNull(prefs.getString("REQUEST-revision", null)))
            }
            if (!prefs.contains("$method-attempt")) {
                check(send || action.startsWith("PREPARE_"))
                check(prefs.edit().putString("$method-attempt", UUID.randomUUID().toString())
                    .putString("$method-local", UUID.randomUUID().toString()).putString("$method-stamp", now().toString()).commit())
            }
            val source = GuestDeliverySource(target, MutationId(requireNotNull(prefs.getString("$method-attempt", null))),
                MutationId(requireNotNull(prefs.getString("$method-local", null))), event, before, recipient, method,
                title, Instant.parse(prefs.getString("$method-stamp", null)))
            val port = ProtonAuthentication.guestDelivery(app)
            TitleUpdateAttemptStore(app).use { shared ->
                val journal = shared.guestJournal
                val previous = journal.read(target, source.attempt, ::observe)
                if (previous == null) {
                    check(!action.startsWith("INSPECT_"))
                    awaitProjection(app, native, target, event, before, title, if (method == GuestMailMethod.REQUEST) 0 else 1, prefs)
                }
                val key = native.eventIdentityKey(target, event)
                fun writable(scope: CalendarScope) = write(scope) && app.contentResolver.query(Events.CONTENT_URI,
                    arrayOf(Events._ID), "${Events._ID}=? AND ${Events.CALENDAR_ID}=? AND ${Events._SYNC_ID}=? AND " +
                        "${Events.SYNC_DATA4}=? AND ${Events.SYNC_DATA1}=? AND ${Events.SYNC_DATA2}=? AND " +
                        "${Events.DIRTY}=0 AND ${Events.DELETED}=0", arrayOf(prefs.getLong("row", -1).toString(),
                        prefs.getLong("native-calendar", -1).toString(), key, key, AndroidCalendarProjection.OWNER_MARKER,
                        AndroidCalendarProjection.digest("revision-v1", before.value)), null)?.use { it.count == 1 } == true
                if (action.startsWith("PREPARE_")) {
                    check(previous == null && writable(target))
                    val staged = checkNotNull(port.stage(source) { writable(target) })
                    check(port.qualify(source, staged) { writable(target) })
                    report("PREPARATION_QUALIFIED")
                    return@runBlocking
                }
                val state = GuestOrganizerDelivery(journal, port).advance(source, { send && writable(it) }, ::observe)
                report(state?.name ?: "NO_PROVEN_PHASE")
                check(state == GuestDeliveryPhase.BOTH_PROVEN) { "Delivery remains in its recorded phase" }
                val row = checkNotNull(journal.read(target, source.attempt, ::observe))
                val capsule = GuestDeliveryCapsule(row.protectedContext, row.protectedMail, row.protectedCalendar)
                val proof = checkNotNull(port.inspectCalendar(source, capsule, row.protectedProof) { observe(target) })
                check(proof.scope == target && proof.event == event && proof.revision != before && proof.protectedProof == row.protectedProof)
                awaitProjection(app, native, target, event, proof.revision, title, if (method == GuestMailMethod.REQUEST) 1 else 0, prefs)
                check(journal.completeProjected(row, proof, native, ::observe))
                check(prefs.edit().putString("$method-revision", proof.revision.value).putBoolean("$method-complete", true).commit())
                report("PROJECTION_COMPLETE")
            }
        }
        Unit
    }

    private suspend fun verifyWorker(app: BridgeApplication, native: AndroidCalendarProjection, target: CalendarScope,
        event: EventId, seeded: Revision, prefs: SharedPreferences, title: String, recipient: String, method: GuestMailMethod,
        observe: (CalendarScope) -> Boolean) {
        val request = method == GuestMailMethod.REQUEST
        TitleUpdateAttemptStore(app).use { store ->
            val attempts = store.readableDatabase.rawQuery(
                "SELECT mutation,completion IS NOT NULL FROM personal_update_attempts WHERE account=? AND calendar=? " +
                    "AND generation=? AND event=? AND guest=1 ORDER BY rowid LIMIT 3",
                arrayOf(target.account.value, target.calendar.value, target.generation.toString(), event.value), null).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        check(cursor.getInt(1) == 1) { "Worker has no completed guest acknowledgement" }
                        add(MutationId(cursor.getString(0)))
                    }
                }
            }
            check(attempts.size == if (request) 1 else 2)
            val port = ProtonAuthentication.guestDelivery(app)
            var before = seeded
            for ((index, id) in attempts.withIndex()) {
                val row = requireNotNull(store.guestJournal.read(target, id, observe))
                check(row.progress.phase == GuestDeliveryPhase.BOTH_PROVEN && row.progress.deliveryTime != null &&
                    id.value == "guest/" + row.owner.localIntentId.value)
                val capsule = GuestDeliveryCapsule(row.protectedContext, row.protectedMail, row.protectedCalendar)
                val source = requireNotNull(port.restoreSource(row.owner, capsule) { observe(target) })
                val expectedMethod = if (index == 0) GuestMailMethod.REQUEST else GuestMailMethod.CANCEL
                check(source.attempt == id && source.event == event && source.method == expectedMethod &&
                    source.recipient == recipient && source.title == title && source.revision == before)
                if (index == attempts.lastIndex) {
                    val proof = requireNotNull(port.inspectCalendar(source, capsule, row.protectedProof) { observe(target) })
                    check(proof.scope == target && proof.event == event && proof.revision != before &&
                        proof.protectedProof == row.protectedProof)
                    val projection = ImportStore(app).use {
                        check(it.localEdit(target, event) == null) { "Guest draft remains open in the import store" }
                        requireNotNull(it.projectedBaseline(target, event))
                    }
                    check(proof.change?.let(projection::sameProjectionAs) == true && projection.revision == proof.revision)
                    val witness = requireNotNull(native.inspectOwnedEvent(target, event, projection.revision))
                    check(witness.eventRow == prefs.getLong("row", -1) && witness.calendarRow == prefs.getLong("native-calendar", -1))
                    val expected = if (request) listOf(recipient) else emptyList()
                    check(projection.content.details?.attendees?.map { it.person.email } == expected)
                    val nativeGuest = app.contentResolver.query(Attendees.CONTENT_URI, arrayOf(Attendees.ATTENDEE_EMAIL),
                        "${Attendees.EVENT_ID}=? AND ${Attendees.ATTENDEE_RELATIONSHIP}=?",
                        arrayOf(witness.eventRow.toString(), Attendees.RELATIONSHIP_ATTENDEE.toString()), null)?.use { cursor ->
                        buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
                    }
                    check(nativeGuest == expected)
                    if (request) check(prefs.edit().putString("worker-request-revision", proof.revision.value).commit())
                } else {
                    before = Revision(requireNotNull(prefs.getString("worker-request-revision", null)))
                }
            }
        }
        report("WORKER_PROJECTION_COMPLETE")
    }

    private suspend fun seed(app: BridgeApplication, prefs: SharedPreferences, draft: CalendarCreateDraft,
        write: (CalendarScope) -> Boolean) {
        val port = ProtonAuthentication.createSubmissions(app)
        CreateAttemptStore(app, "guest-fixture-seed.db").use { journal ->
            journal.admitDispatch = write
            val record = journal.read(draft.scope, draft.correlation) ?: run {
                check(!prefs.contains("event") && !prefs.getBoolean("seed-requested", false))
                val prepared = port.prepareSubmission(draft)
                check(prepared.format == port.personalSubmissionFormat && write(draft.scope))
                CreateAttemptRecord(draft.correlation, draft.scope, prepared.format, prepared.protectedPayload).also { journal.remember(it) }
            }
            val result = if (record.state == CreateAttemptState.OUTCOME_UNKNOWN) port.inspectCaptured(record, draft) else {
                check(!prefs.getBoolean("seed-requested", false) && write(draft.scope))
                check(prefs.edit().putBoolean("seed-requested", true).commit())
                port.submitCaptured(record, draft, journal)
            }
            val verified = result as? CreateSubmissionObservation.Verified ?: error("Seed remains unverified")
            check(verified.event.content == draft.content)
            if (prefs.contains("event")) check(prefs.getString("event", null) == verified.event.eventId.value &&
                prefs.getString("seed-revision", null) == verified.event.revision.value)
            else check(prefs.edit().putString("event", verified.event.eventId.value)
                .putString("seed-revision", verified.event.revision.value).commit())
        }
    }

    private suspend fun awaitProjection(app: BridgeApplication, native: AndroidCalendarProjection, target: CalendarScope,
        event: EventId, revision: Revision, title: String, attendees: Int, prefs: SharedPreferences) = withTimeout(240_000) {
        while (true) {
            val base = ImportStore(app).use { it.stabilizedProjection(target, event) }
            val row = native.inspectOwnedEvent(target, event, revision)
            if (base?.revision == revision && row != null) {
                check(base.eventId == event && base.content.title == title && base.content.recurrence == null &&
                    base.content.details?.attendees?.size == attendees)
                val guests = requireNotNull(app.contentResolver.query(Attendees.CONTENT_URI,
                    arrayOf(Attendees.ATTENDEE_EMAIL), "${Attendees.EVENT_ID}=? AND ${Attendees.ATTENDEE_RELATIONSHIP}=?",
                    arrayOf(row.eventRow.toString(), Attendees.RELATIONSHIP_ATTENDEE.toString()), null)).use { cursor ->
                    buildList { while (cursor.moveToNext()) add(digest(cursor.getString(0))) }
                }
                val expected = if (attendees == 0) emptyList() else listOf(requireNotNull(prefs.getString("recipient", null)))
                check(guests == expected) { "Android guest list differs from the enrolled roster" }
                if (prefs.contains("row")) check(prefs.getLong("row", -1) == row.eventRow &&
                    prefs.getLong("native-calendar", -1) == row.calendarRow)
                else check(prefs.edit().putLong("row", row.eventRow).putLong("native-calendar", row.calendarRow).commit())
                return@withTimeout
            }
            app.imports.run(network = true, expectedAccount = target.account)
            delay(3_000)
        }
    }

    private fun now() = Instant.now().truncatedTo(ChronoUnit.SECONDS)
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun report(value: String) = InstrumentationRegistry.getInstrumentation().sendStatus(0,
        Bundle().apply { putString("guest_fixture_result", value) })
}
