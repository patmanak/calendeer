// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.data.importing

import com.patmanak.proton.andcalendarbridge.sync.*
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test

class SubmissionHandoffExpectationTest {
    private val date = LocalDate.of(2030, 1, 1)
    private val content = EventContent("Fixture", EventTime.AllDay(date, date.plusDays(1)), details = EventDetails())
    private val intent = LocalCreateIntent(LocalCreateReservation(MutationId("capture"),
        LocalEventId("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"), CalendarScope(AccountId("fixture"),
            CalendarId("calendar"), 2), AdapterFormat("import", 1), Instant.EPOCH), content)
    private val submission = LocalCreateSubmission(LocalCreateSubmissionReservation(intent,
        MutationId("11111111-2222-3333-4444-555555555555"), AdapterFormat("submission", 2)), "sealed-fixture")

    @Test fun callbacksUnderAdapterLockAcceptOnlyTheExactPreflightCapsule() = runBlocking {
        val adapter = Mutex()
        val proof = SubmissionHandoffExpectation()
        assertEquals(content, proof.read(submission) { adapter.withLock { content } })
        proof.finishPreflight()
        adapter.withLock {
            val reopen = suspend { error("Recursive authentication lock") }
            assertEquals(content, proof.read(submission.copy(), reopen))
            assertNull(proof.read(submission.copy(protectedPayload = "other-capsule"), reopen))
            val other = submission.reservation.copy(attempt = MutationId("22222222-2222-3333-4444-555555555555"))
            assertNull(proof.read(submission.copy(reservation = other), reopen))
            val empty = SubmissionHandoffExpectation().apply { finishPreflight() }
            assertNull(empty.read(submission, reopen))
        }
    }
}
