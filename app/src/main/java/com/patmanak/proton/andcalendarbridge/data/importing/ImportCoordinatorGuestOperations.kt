// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.data.importing

import com.patmanak.proton.andcalendarbridge.data.calendar.CalendarProjection
import com.patmanak.proton.andcalendarbridge.data.outgoing.GuestDeliveryJournal
import com.patmanak.proton.andcalendarbridge.data.outgoing.GuestJournalRecord
import com.patmanak.proton.andcalendarbridge.data.outgoing.GuestOrganizerDelivery
import com.patmanak.proton.andcalendarbridge.data.outgoing.SystemTitleUpdateOperations
import com.patmanak.proton.andcalendarbridge.sync.*
import java.time.Instant
import java.util.UUID

/** Guest changes share the UPDATE owner and the existing worker's bounded discovery. */
internal class ImportCoordinatorGuestOperations(
    private val imports: ImportCoordinator,
    private val store: ImportStore,
    private val projection: CalendarProjection,
    private val access: ImportCoordinatorEditAccess,
    private val journal: GuestDeliveryJournal,
    private val port: CalendarGuestDeliveryPort,
    private val enabled: (CalendarScope) -> Boolean,
    private val refresh: suspend () -> Unit,
) : SystemTitleUpdateOperations {
    private val delivery = GuestOrganizerDelivery(journal, port)

    override suspend fun discover(query: RetainedLocalChangeQuery) = imports.retainedLocalChanges(query)

    override suspend fun process(scope: CalendarScope, reference: RetainedLocalChangeRef, attempt: MutationId,
        timestamp: Instant, admission: (CalendarScope) -> Boolean, proofRetained: () -> Unit): Boolean {
        val retained = (imports.inspectLocalEdit(scope, reference.eventId, reference.mutationId)
            as? LocalEditInspection.Available)?.review?.owner ?: return false
        val change = retained.guestChange ?: return false
        val id = MutationId("guest/" + retained.id.value)
        return !advance(scope, id, admission, proofRetained) {
            GuestDeliverySource(scope, id, retained.id, retained.base.eventId, retained.base.revision,
                when (change) {
                    is GuestRecipientChange.Request -> change.guest.person.email
                    is GuestRecipientChange.Cancel -> change.guest.person.email
                },
                if (change is GuestRecipientChange.Request) GuestMailMethod.REQUEST else GuestMailMethod.CANCEL,
                retained.base.content.title, timestamp)
        }
    }

    override suspend fun inspect(query: TitleUpdateWorkQuery, admission: (CalendarScope) -> Boolean,
        proofRetained: () -> Unit): TitleUpdateOfflineRecoveryProgress {
        val requested = PersonalUpdateWorkQuery(query.scope, query.limit,
            query.cursor?.let { PersonalUpdateWorkCursor(it.scope, it.afterEvent, it.protocol) })
        val page = journal.page(requested, admission) ?: return TitleUpdateOfflineRecoveryProgress(inactive = true)
        var held = 0
        for (reference in page.entries) {
            if (!admission(query.scope)) return TitleUpdateOfflineRecoveryProgress(inactive = true)
            if (!reference.id.value.startsWith("guest/")) continue
            if (!advance(query.scope, reference.id, admission, proofRetained) { null }) held++
        }
        return TitleUpdateOfflineRecoveryProgress(failed = held,
            next = page.next?.let { TitleUpdateWorkCursor(it.scope, it.afterEvent, it.protocol) })
    }

    private suspend fun advance(scope: CalendarScope, id: MutationId, admission: (CalendarScope) -> Boolean,
        proofRetained: () -> Unit, fresh: () -> GuestDeliverySource?): Boolean =
        access.withScopedEditOwner(scope, admission, true, false, sendingEnabled = enabled) { owner ->
            val observe = imports.systemPersonalEvidenceAdmission(scope)
            val retained = journal.read(scope, id, observe)
            suspend fun finish(completed: Boolean): Boolean {
                if (completed) {
                    proofRetained()
                    refresh()
                }
                return completed
            }
            if (retained?.progress?.phase == GuestDeliveryPhase.BOTH_PROVEN) {
                val hash = GuestJournalRecord.hash(requireNotNull(retained.protectedProof))
                val receipt = owner.read { store.guestAcknowledgement(retained.owner, hash) }
                if (receipt != null)
                    return@withScopedEditOwner finish(journal.completeRecorded(retained, receipt, owner.admit))
            }
            val source = if (retained == null) fresh() else port.restoreSource(retained.owner, retained.capsule()) { owner.active() }
            if (source == null || source.scope != scope || source.attempt != id ||
                source.attempt != MutationId("guest/" + source.local.value)) return@withScopedEditOwner false

            suspend fun local() = owner.read { store.localEdit(scope, source.event) }
                ?.takeIf { it.id == source.local && it.base.revision == source.revision && it.guestChange != null }
            suspend fun nativeDraft(): Boolean {
                val intent = local() ?: return false
                if (intent.state != LocalEditState.PAUSED || !owner.read { store.qualifyGuestAcknowledgement(intent) }) return false
                return owner.read { projection.captureOwnedGuestEdit(scope, intent.base) }?.content == intent.content
            }

            if (retained == null || retained.progress.phase == GuestDeliveryPhase.MAIL_READY) {
                val retired = retained != null && journal.unsentRetired(retained, observe)
                if (retired || !nativeDraft()) {
                    val previous = local() ?: return@withScopedEditOwner false
                    if (previous.state != LocalEditState.PAUSED) return@withScopedEditOwner false
                    val qualified = owner.read { store.qualifyGuestAcknowledgement(previous) }
                    val latest = if (qualified) owner.read {
                        projection.captureOwnedGuestEdit(scope, previous.base)
                            ?: projection.captureOwnedPersonalEdit(scope, previous.base)
                            ?: projection.captureOwnedSimpleEdit(scope, previous.base)
                    } else null
                    val reverted = latest == null && qualified &&
                        owner.read { projection.revertedGuestDraft(scope, previous.base, clearDirty = false) }
                    if (latest == null && !reverted) {
                        if (retained == null && owner.read { store.retainUnsupportedBareUpdate(previous) }) refresh()
                        return@withScopedEditOwner false
                    }
                    if (!retired && latest?.content == previous.content) return@withScopedEditOwner false
                    val replacement = latest?.let { previous.copy(id = MutationId(UUID.randomUUID().toString()), content = it.content) }
                    if (retained != null && !journal.retireUnsent(retained, owner.admit)) return@withScopedEditOwner false
                    if (reverted && !owner.read { projection.revertedGuestDraft(scope, previous.base, clearDirty = true) })
                        return@withScopedEditOwner false
                    if (!owner.read { store.replaceUnsentGuestDraft(previous, replacement) }) return@withScopedEditOwner false
                    proofRetained()
                    refresh()
                    return@withScopedEditOwner true
                }
            }
            val phase = delivery.advance(source, owner.admit, observe, ::nativeDraft)
            if (phase != GuestDeliveryPhase.BOTH_PROVEN) return@withScopedEditOwner false
            val record = journal.read(scope, id, observe) ?: return@withScopedEditOwner false
            val protectedProof = record.protectedProof ?: return@withScopedEditOwner false
            val intent = local()
            val expected = intent?.content ?: owner.read { store.projectedBaseline(scope, source.event) }?.content
                ?: return@withScopedEditOwner false
            val capsule = record.capsule()
            val proof = port.restoreEvidence(source, capsule, protectedProof, expected, owner::active)
                ?: port.inspectCalendar(source, capsule, protectedProof, owner::active) ?: return@withScopedEditOwner false
            val change = proof.change ?: return@withScopedEditOwner false
            if (proof.scope != scope || change.eventId != source.event || proof.event != source.event ||
                change.revision != proof.revision || proof.protectedProof != record.protectedProof) return@withScopedEditOwner false

            if (intent != null) {
                val nonce = UUID.nameUUIDFromBytes(protectedProof.encodeToByteArray()).toString()
                val receipt = GuestAcknowledgementReceipt(scope, source.event, intent.id, intent.base.revision, proof.revision,
                    GuestJournalRecord.hash(protectedProof))
                val previous = owner.read { projection.inspectGuestAcknowledgement(scope, source.event, proof.revision, nonce) }
                if (!guestReadbackMatches(intent.base, intent.content, change) ||
                    !owner.read { store.qualifyGuestAcknowledgement(intent, change, previous != null) })
                    return@withScopedEditOwner false
                val witness = previous ?: owner.read {
                    projection.acknowledgeOwnedGuestEdit(scope, intent.base, intent.content, change, nonce)
                }
                if (witness?.revision != proof.revision ||
                    !owner.read { store.restoreGuestAcknowledgement(intent, change, nativeAcknowledged = true, receipt = receipt) })
                    return@withScopedEditOwner false
                return@withScopedEditOwner finish(journal.completeRecorded(record, receipt, owner.admit))
            }
            // Compatibility for a v28 import that committed the native ACK before receipts existed.
            val baseline = owner.read { store.projectedBaseline(scope, source.event) } ?: return@withScopedEditOwner false
            if (!baseline.sameProjectionAs(change)) return@withScopedEditOwner false
            finish(journal.completeAcknowledged(record, proof, baseline, owner.admit))
        }

    private fun GuestJournalRecord.capsule() = GuestDeliveryCapsule(protectedContext, protectedMail, protectedCalendar)
}
