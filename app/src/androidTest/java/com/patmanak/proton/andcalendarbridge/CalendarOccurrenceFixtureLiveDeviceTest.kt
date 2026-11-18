// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge

import android.content.Context
import android.content.ContentResolver
import android.provider.CalendarContract
import android.provider.CalendarContract.Events
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.patmanak.proton.andcalendarbridge.data.calendar.AndroidCalendarProjection
import com.patmanak.proton.andcalendarbridge.data.importing.ImportStore
import com.patmanak.proton.andcalendarbridge.data.outgoing.CreateAttemptStore
import com.patmanak.proton.andcalendarbridge.data.outgoing.LocalCreateStore
import com.patmanak.proton.andcalendarbridge.data.outgoing.SystemCreateWorkStatus
import com.patmanak.proton.andcalendarbridge.data.outgoing.SystemCreateWorkStore
import com.patmanak.proton.andcalendarbridge.data.outgoing.TitleUpdateAttemptStore
import com.patmanak.proton.andcalendarbridge.protonauth.ProtonAuthentication
import com.patmanak.proton.andcalendarbridge.protonauth.ProtonCreateSubmissionProbe
import com.patmanak.proton.andcalendarbridge.sync.*
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Create a remote master once, then observe its ordinary incoming projection and the real client's exception.
 * Only SEED can submit the master. OPEN and CLOSE manage temporary editable mode on a dedicated QA calendar. */
class CalendarOccurrenceFixtureLiveDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun enrollRemoteMasterForClientEdit() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("occurrenceFixturePhase")
        val repeat = phase == "VERIFY_REPEAT" || phase == "VERIFY_SIBLING_REPEAT"
        assumeTrue(repeat || phase in setOf("OPEN", "CLOSE", "SEED", "PROJECT", "CHILD", "VERIFY_WORKER", "VERIFY_SIBLING"))
        val token = requireNotNull(args.getString("occurrenceFixture"))
        val enrollment = requireNotNull(args.getString("occurrenceAccountHash"))
        require(token.matches(Regex("[a-f0-9]{12}")) && enrollment.matches(Regex("[a-f0-9]{64}")))
        val app = compose.activity.application as BridgeApplication
        val prefs = app.getSharedPreferences("occurrence-fixture-$token", Context.MODE_PRIVATE)
        compose.waitUntil(60_000) { app.imports.state.value.let { it.authenticated && it.hasPermission && it.selections.isNotEmpty() } }
        val account = app.imports.state.value.selections.map { it.scope.account }.distinct().single()
        check(ProtonCreateSubmissionProbe.matchesAccount(app, account, enrollment))
        val worker = args.getString("occurrenceWorkerFixture") == "true"
        val dedicated = if (worker) "Calendeer QA Automatic Worker" else "Calendeer QA Personal Worker"
        if (phase == "OPEN") compose.runOnUiThread { app.calendarCatalog.refresh() }
        compose.waitUntil(60_000) { app.imports.state.value.selections.any {
            it.scope.account == account && it.summary.title == dedicated && it.available } }
        val selected = app.imports.state.value.selections.single { it.scope.account == account && it.summary.title == dedicated && it.available }
        val target = selected.scope
        val scopeHash = hash(target.calendar.value)
        fun matchesOpen() = prefs.getString("opened-calendar", null) == scopeHash &&
            prefs.getLong("opened-generation", -1) == target.generation
        if (phase == "OPEN" || phase == "CLOSE") {
            fun editable() = SystemCreateWorkStore(app).use { it.modeEnabled(target) }
            if (phase == "CLOSE") {
                if (matchesOpen() && prefs.getBoolean("restore-mode", false)) {
                    compose.runOnUiThread { app.systemCreates.setEnabled(selected, false, unified = true) }
                    check(!editable() && prefs.edit().remove("restore-mode").commit())
                }
                return@runBlocking
            }
            if (!prefs.contains("opened-calendar")) check(prefs.edit().putString("opened-calendar", scopeHash)
                .putLong("opened-generation", target.generation).commit())
            check(matchesOpen())
            if (worker) {
                val native = AndroidCalendarProjection(app).apply { admitOperation = { true } }
                val androidAccount = native.accountFor(account)
                check(ContentResolver.getMasterSyncAutomatically() &&
                    ContentResolver.getSyncAutomatically(androidAccount, CalendarContract.AUTHORITY)) { "Automatic calendar uploads are disabled" }
                SystemCreateWorkStore(app).use { modes ->
                    check(app.imports.state.value.selections.none { it.scope != target && modes.modeEnabled(it.scope) })
                }
                if (editable()) SystemWorkerFixtureAudit.assertQuiescent(app, native, target, allowPendingIncoming = true)
            }
            if (!editable()) {
                val native = AndroidCalendarProjection(app).apply { admitOperation = { true } }
                SystemWorkerFixtureAudit.assertQuiescent(app, native, target, allowPendingIncoming = true)
                if (!selected.enabled) compose.runOnUiThread { app.imports.setEnabled(selected, true) }
                compose.waitUntil(60_000) { app.imports.state.value.selections.any { it.scope == target && it.enabled && it.available } }
                SystemWorkerFixtureAudit.assertQuiescent(app, native, target, allowPendingIncoming = true)
                check(prefs.edit().putBoolean("restore-mode", true).commit())
                val currentSelection = app.imports.state.value.selections.single { it.scope == target && it.enabled && it.available }
                compose.runOnUiThread { app.systemCreates.setEnabled(currentSelection, true, unified = true) }
            }
            check(editable())
            return@runBlocking
        }
        fun current() = app.imports.state.value.let { state -> state.authenticated && state.hasPermission &&
            state.selections.any { it.scope == target && it.enabled && it.available } } &&
            SystemCreateWorkStore(app).use { it.modeEnabled(target) }
        check(current() && ProtonCreateSubmissionProbe.matchesAccount(app, target.account, enrollment))
        val calendarHash = hash(target.calendar.value)
        if (!prefs.contains("stamp")) {
            check(phase == "SEED")
            check(prefs.edit().putString("stamp", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString())
                .putString("account", enrollment).putString("calendar", calendarHash)
                .putLong("generation", target.generation).commit())
        }
        check(prefs.getString("account", null) == enrollment && prefs.getString("calendar", null) == calendarHash &&
            prefs.getLong("generation", -1) == target.generation)
        val stamp = Instant.parse(prefs.getString("stamp", null))
        val start = stamp.atZone(ZoneOffset.UTC).toLocalDate().plusDays(2).atTime(12, 0).toInstant(ZoneOffset.UTC)
        val sibling = phase == "VERIFY_SIBLING" || phase == "VERIFY_SIBLING_REPEAT"
        val slot = start.plus(if (sibling) 2 else 1, ChronoUnit.DAYS)
        val id = MutationId("occurrence-master-$token")
        val title = "Calendeer series $token"
        val draft = CalendarCreateDraft(target, id, stamp,
            EventContent(title, EventTime.Timed(start, start.plusSeconds(3600), ZoneOffset.UTC), details = EventDetails()), CreateSeriesRule(3))
        val port = ProtonAuthentication.createSubmissions(app)
        if (phase == "SEED") {
            CreateAttemptStore(app, "occurrence-fixture-create.db").use { journal ->
                journal.admitDispatch = { it == target && current() }
                val work = journal.read(target, id) ?: run {
                    check(!prefs.getBoolean("requested", false))
                    val prepared = port.prepareSubmission(draft)
                    check(prepared.format == port.seriesSubmissionFormat && current())
                    CreateAttemptRecord(id, target, prepared.format, prepared.protectedPayload).also { journal.remember(it) }
                }
                val observation = if (work.state == CreateAttemptState.OUTCOME_UNKNOWN) port.inspectCaptured(work, draft) else {
                    check(!prefs.getBoolean("requested", false) && current())
                    check(prefs.edit().putBoolean("requested", true).commit())
                    port.submitCaptured(work, draft, journal)
                }
                val proof = observation as? CreateSubmissionObservation.Verified ?: error("Master creation remains unverified")
                check(proof.event.content.title == title && proof.event.content.time == draft.content.time)
                check(prefs.edit().putString("event", proof.event.eventId.value).commit())
            }
            return@runBlocking
        }
        val event = EventId(checkNotNull(prefs.getString("event", null)) { "Verified retained master required" })
        val projection = AndroidCalendarProjection(app).apply { admitOperation = ::current }
        if (phase == "PROJECT") withTimeout(180_000) {
            do {
                check(current())
                val base = ImportStore(app).use { store ->
                    store.admitTransaction = { it == target }
                    store.stabilizedProjection(target, event)
                }
                val row = base?.let { projection.inspectOwnedEvent(target, event, it.revision) }
                if (base != null && row != null) {
                    check(base.content.title == title && base.content.time == draft.content.time && base.content.recurrence?.original == null)
                    check(base.personalSeriesEditorEligible) { "Projected fixture lacks authenticated editor evidence" }
                    check(prefs.edit().putString("revision", hash(base.revision.value)).putString("master", hash(event.value))
                        .putLong("row", row.eventRow).putLong("nativeCalendar", row.calendarRow).putString("slot", slot.toString()).commit())
                    break
                }
                app.imports.run(network = true, expectedAccount = target.account)
                delay(5_000)
            } while (true)
        }
        if (repeat || phase in setOf("CHILD", "VERIFY_WORKER", "VERIFY_SIBLING")) {
            val parent = prefs.getLong("row", -1)
            val calendar = prefs.getLong("nativeCalendar", -1)
            check(parent > 0 && calendar > 0)
            val expectedTitle = when (phase) {
                "VERIFY_SIBLING_REPEAT" -> "Calendeer revised sibling $token"
                "VERIFY_SIBLING" -> "Calendeer sibling $token"
                "VERIFY_REPEAT" -> "Calendeer revised $token"
                else -> "Calendeer exception $token"
            }
            val row = app.contentResolver.query(Events.CONTENT_URI, arrayOf(Events._ID, Events.TITLE, Events.DIRTY),
                "${Events.CALENDAR_ID}=? AND ${Events.ORIGINAL_ID}=? AND ${Events.ORIGINAL_INSTANCE_TIME}=? AND ${Events.DELETED}=0",
                arrayOf(calendar.toString(), parent.toString(), slot.toEpochMilli().toString()), null)?.use {
                check(it.count == 1 && it.moveToFirst()) { "Exactly one matching editor exception required" }
                check(it.getString(1) == expectedTitle && (phase == "CHILD" || it.getString(2) == "0"))
                it.getLong(0)
            } ?: error("Calendar Provider unavailable")
            val childKey = if (sibling) "sibling" else "child"
            if (!prefs.contains(childKey) && !repeat) check(prefs.edit().putLong(childKey, row)
                .putString(if (sibling) "sibling-capture" else "capture",
                    Instant.now().truncatedTo(ChronoUnit.SECONDS).toString()).commit())
            check(prefs.getLong(childKey, -1) == row)
            if (repeat) {
                check(worker && current())
                val original = EventId(requireNotNull(prefs.getString("$childKey-event", null)))
                val otherKey = if (sibling) "child" else "sibling"
                val other = EventId(requireNotNull(prefs.getString("$otherKey-event", null)))
                val otherRevision = if (sibling) "child-updated-revision" else "sibling-revision"
                val otherTitle = if (sibling) "Calendeer revised $token" else "Calendeer sibling $token"
                val updates = ProtonAuthentication.personalUpdates(app)
                TitleUpdateAttemptStore(app).use { shared ->
                    val idArgs = arrayOf(target.account.value, target.calendar.value, target.generation.toString(), original.value)
                    val update = shared.readableDatabase.rawQuery("SELECT mutation FROM personal_update_attempts " +
                        "WHERE account=? AND calendar=? AND generation=? AND event=? LIMIT 2", idArgs).use {
                        check(it.count == 1 && it.moveToFirst()) { "Exactly one UPDATE must name the enrolled child" }
                        MutationId(it.getString(0))
                    }
                    val journal = shared.personalJournal
                    val admit: (CalendarScope) -> Boolean = { it == target && current() }
                    val record = checkNotNull(journal.read(target, update, admit))
                    val completion = checkNotNull(journal.readCompletion(target, update, admit))
                    val intent = record.preparation.intent
                    val profile = checkNotNull(intent.detachedProfile)
                    check(record.format == updates.detachedUpdateFormat && record.state == PersonalUpdateAttemptState.OUTCOME_UNKNOWN &&
                        original != other && record.eventId == original && hash(intent.base.revision.value) == prefs.getString("$childKey-revision", null) &&
                        profile.master.eventId == event && hash(profile.master.revision.value) == prefs.getString("revision", null) &&
                        profile.siblings.single().eventId == other && hash(profile.siblings.single().revision.value) == prefs.getString(otherRevision, null) &&
                        profile.siblings.single().content.title == otherTitle &&
                        intent.content == intent.base.content.copy(title = expectedTitle) && intent.content.recurrence?.original == RecurrencePoint.Timed(slot))
                    val observed = updates.inspect(record, journal, admit) as? PersonalUpdateSubmissionObservation.Verified
                        ?: error("Signed updated child and its complete family remain unverified")
                    check(observed.event == completion.result.event && observed.event.eventId == original &&
                        completion.result.record == record.copy(protectedEvidence = null) && completion.receipt.matches(completion.result))
                    val native = checkNotNull(projection.inspectOwnedEvent(target, original, observed.event.revision))
                    check(native.eventRow == row && native.calendarRow == calendar)
                    val key = "$childKey-updated-revision"
                    val revision = hash(observed.event.revision.value)
                    if (prefs.contains(key)) check(prefs.getString(key, null) == revision)
                    else check(prefs.edit().putString(key, revision).commit())
                }
            }
            if (phase == "VERIFY_WORKER" || phase == "VERIFY_SIBLING") {
                check(worker && current())
                val work = SystemCreateWorkStore(app).use { checkNotNull(it.read(target, row)) }
                check(work.status == SystemCreateWorkStatus.COMPLETE) { "Automatic worker has not completed" }
                val saved = LocalCreateStore(app).use { store ->
                    store.admitCapture = { it == target && current() }
                    checkNotNull(store.readSubmission(target, work.localId))
                }
                val reserved = saved.reservation
                val edit = checkNotNull(reserved.intent.occurrence)
                check(reserved.isOccurrence && reserved.attempt == work.attempt && reserved.intent.reservation.id == work.captureId &&
                    edit.master.eventId == event && hash(edit.master.revision.value) == prefs.getString("revision", null) &&
                    edit.original == RecurrencePoint.Timed(slot) && edit.content.title == expectedTitle)
                val record = CreateAttemptStore(app).use { checkNotNull(it.read(target, work.attempt)) }
                check(record.state == CreateAttemptState.OUTCOME_UNKNOWN && record.format == port.occurrenceSubmissionFormat)
                val observed = port.inspectCaptured(record, reserved.draft) as? CreateSubmissionObservation.Verified
                    ?: error("Signed child and unchanged master have not been verified")
                check(observed.attempt == CreateAttemptIdentity.of(record) && observed.event.content == edit.content)
                ImportStore(app).use { store ->
                    store.admitTransaction = { it == target && current() }
                    val role = checkNotNull(store.capturedHandoff(target, observed.event.eventId))
                    check(role.state == CapturedCreateHandoffState.RELEASED && role.frame.base == observed.event &&
                        role.frame.occurrenceMaster == edit.master && observed.event.eventId != event)
                }
                if (sibling) {
                    val first = EventId(requireNotNull(prefs.getString("child-event", null)))
                    check(first != observed.event.eventId && first != event)
                    val remote = ProtonAuthentication.events(app)
                    val before = checkNotNull(remote.decodeEvent(remote.receiveEvent(target, first)).change)
                    check(before.eventId == first && hash(before.revision.value) == prefs.getString("child-revision", null) &&
                        before.content.title == "Calendeer exception $token" &&
                        before.content.recurrence?.original == RecurrencePoint.Timed(start.plus(1, ChronoUnit.DAYS)))
                }
                val key = "$childKey-event"
                val revisionKey = "$childKey-revision"
                if (prefs.contains(key)) {
                    check(prefs.getString(key, null) == observed.event.eventId.value &&
                        prefs.getString(revisionKey, null) == hash(observed.event.revision.value))
                } else check(prefs.edit().putString(key, observed.event.eventId.value)
                    .putString(revisionKey, hash(observed.event.revision.value)).commit())
            }
        }
    }

    private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
