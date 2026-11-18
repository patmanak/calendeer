// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** Supplied explicit personal-v2/series-v3 observations; exact signed parts AND API dates must match.
 * This grants no authentication, dispatch, persistence or native acknowledgement authority.
 */
internal class ProtonPersonalUpdateReadbackVerifier(
    private val codec: ProtonPersonalUpdateRequestCodec,
    private val verifier: CreateEventVerifier,
    private val seriesVerifier: SeriesFamilyEventVerifier? = null,
    private val childVerifier: OccurrenceChildVerifier? = null,
) {
    suspend fun verify(session: CatalogSession, record: ProtonProtectedPersonalUpdateRequest,
        currentContext: JsonObject, bootstrap: JsonObject, row: JsonObject): RemoteChange.Upsert? = try {
        currentCoroutineContext().ensureActive()
        // No caller-owned JSON or mutable detail lists survive the first codec suspension.
        val frozen = ProtonProtectedPersonalUpdateRequest(record.id, record.preparation, record.format, record.protectedPayload)
        val contextSnapshot = snapshot(currentContext)
        val bootstrapSnapshot = snapshot(bootstrap)
        val rowSnapshot = snapshot(row)
        currentCoroutineContext().ensureActive()
        val preparation = frozen.preparation
        val intent = preparation.intent
        if (session.userId.id != intent.scope.account.value) null else {
            // Codec errors describe invalid/unavailable retained history and keep their closed categories.
            val request = codec.open(frozen)
            currentCoroutineContext().ensureActive()
            val fragments = request.fragments
            val wireMatches = if (preparation.isDetached) ProtonDetachedEventUpdate.matches(
                fragments, rowSnapshot, intent.base.content, intent.content)
            else if (preparation.isSeries) ProtonSeriesEventUpdate.matchesReadback(
                fragments.originalRow, fragments.clearSharedPart, fragments.encryptedSharedPart, rowSnapshot,
                intent.base.content, intent.content, fragments.defaults, fragments.calendarPart)
            else ProtonPersonalEventUpdate.matchesReadback(fragments.originalRow, fragments.clearSharedPart,
                fragments.encryptedSharedPart, rowSnapshot, intent.base.content, intent.content, fragments.defaults, fragments.calendarPart)
            if (contextSnapshot != request.context ||
                ProtonSimpleEventUpdate.hash(bootstrapSnapshot.toString()) != request.context.string("bootstrap") ||
                rowSnapshot.string("ID") != intent.base.eventId.value ||
                rowSnapshot.string("CalendarID") != intent.scope.calendar.value ||
                !wireMatches || !acceptsExpected(preparation, intent.content)) null else {
                val expectedRevision = rowSnapshot.revision(bootstrapSnapshot)
                if (expectedRevision == intent.base.revision) null else {
                    // A supplied decoder receives independent copies, never the comparison snapshots.
                    val decoded = try {
                        if (preparation.isDetached) childVerifier?.verify(session, intent.scope.calendar.value,
                            snapshot(bootstrapSnapshot), snapshot(rowSnapshot), fragments.originalRow.string("UID"))
                        else if (preparation.isSeries) seriesVerifier?.verify(session, intent.scope.calendar.value,
                            snapshot(bootstrapSnapshot), snapshot(rowSnapshot), fragments.originalRow.string("UID"))
                        else verifier.verify(session, intent.scope.calendar.value, snapshot(bootstrapSnapshot), snapshot(rowSnapshot),
                            fragments.originalRow.string("UID"), CreatedEventReadbackPolicy.PERSONAL_EDIT_V2)
                    } catch (cancelled: CancellationException) { throw cancelled }
                      catch (_: Exception) { currentCoroutineContext().ensureActive(); null }
                    currentCoroutineContext().ensureActive()
                    if (decoded == null || decoded.eventId != intent.base.eventId || decoded.revision != expectedRevision ||
                        !acceptsExpected(preparation, decoded.content) ||
                        canonicalText(decoded.content) != canonicalText(intent.content)) null
                    else if (preparation.isSeries) decoded.copy(content = SeriesEditProfile.freezeMaster(decoded.content))
                    else decoded.copy(content = decoded.content.copy(details = decoded.content.details!!.copy(reminders = java.util.Collections.unmodifiableList(decoded.content.details!!.reminders.toList()))))
                }
            }
        }
    } catch (cancelled: CancellationException) { throw cancelled }
      catch (failure: ProtonPersonalUpdateRequestException) { currentCoroutineContext().ensureActive(); throw failure }
      catch (_: Exception) { currentCoroutineContext().ensureActive(); null }

    private fun acceptsExpected(preparation: PersonalEditPreparation, content: EventContent): Boolean = if (preparation.isDetached)
        content.recurrence == preparation.intent.base.content.recurrence &&
            CreatedEventReadbackPolicy.PERSONAL_EDIT_V2.acceptsExpected(content.copy(recurrence = null))
    else if (preparation.isSeries) try {
        SeriesEditProfile.freezeMaster(content); true
    } catch (_: Exception) { false }
    else CreatedEventReadbackPolicy.PERSONAL_EDIT_V2.acceptsExpected(content)

    private fun snapshot(value: JsonObject): JsonObject {
        val encoded = value.toString()
        // Bound before parsing, and before encoding obviously oversized character sequences.
        require(encoded.length <= PersonalEditPreparation.MAX_PAYLOAD_BYTES)
        val bytes = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(encoded))
        require(bytes.remaining() <= PersonalEditPreparation.MAX_PAYLOAD_BYTES)
        return Json.parseToJsonElement(encoded) as JsonObject
    }

    // The raw retained intent and returned decoded value remain untouched. No zone/Unicode/space normalization.
    private fun canonicalText(content: EventContent) = content.copy(title = content.title.replace("\r\n", "\n"),
        description = content.description.replace("\r\n", "\n"), location = content.location.replace("\r\n", "\n"))
}
