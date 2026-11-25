// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import me.proton.core.crypto.common.context.CryptoContext
import me.proton.core.network.data.ApiProvider

/** A single qualified internal recipient on an already shared organizer event. */
internal class ProtonGuestDeliveryAdapter(private val sessions: CatalogSessionSource,
    private val hasMailGrant: suspend (CatalogSession) -> Boolean, provider: ApiProvider,
    private val crypto: CryptoContext, private val addresses: LocalEventAddresses,
    private val metadata: CreateCalendarMetadataRemote, private val events: EventImportRemote,
    protector: EventPayloadProtector) : CalendarGuestDeliveryPort {
    private val codec = ProtonGuestDeliveryCapsule(protector)
    private val mail = ProtonGuestMailTransport(provider, crypto)
    private val calendar = ProtonGuestCalendar(crypto, addresses)
    private val write = ProtonGuestCalendarRemote(provider)
    private val read = ProtonCreateSubmissionRemote(provider)

    override suspend fun restoreSource(owner: PersonalUpdateAttemptIdentity, capsule: GuestDeliveryCapsule,
        active: () -> Boolean): GuestDeliverySource? = codec.restore(owner, capsule).takeIf { active() }

    override suspend fun restoreEvidence(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, protectedProof: String,
        expected: EventContent, active: () -> Boolean): GuestCalendarEvidence? =
        codec.restoreEvidence(source, capsule, protectedProof, expected)?.takeIf { active() }

    private inner class Live(val source: GuestDeliverySource, val session: CatalogSession, val active: () -> Boolean) {
        suspend fun checkAccess() {
            currentCoroutineContext().ensureActive()
            check(active() && sessions.current() == session && hasMailGrant(session) && active())
        }
        suspend fun snapshot(): Snapshot {
            checkAccess()
            val id = source.scope.calendar.value
            val meta = metadata.calendar(session, id)
            checkAccess()
            val boot = events.bootstrap(session, id)
            checkAccess()
            val selection = ProtonCreateContextPolicy.select(source.scope, meta, boot, addresses.get(session.userId))
            checkAccess()
            val row = read.event(session, id, source.event.value)
            checkAccess()
            require(row.string("ID") == source.event.value && row.string("CalendarID") == id)
            return Snapshot(meta, boot, row, selection)
        }
    }
    private class Snapshot(val metadata: JsonObject, val bootstrap: JsonObject, val row: JsonObject,
        val selection: ProtonCreateSelection) {
        val authority = ProtonTitleUpdateSubmissionCodec.context(selection, metadata, bootstrap)
    }
    private suspend fun live(source: GuestDeliverySource, active: () -> Boolean): Live {
        check(active())
        val session = checkNotNull(sessions.current())
        check(session.userId.id == source.scope.account.value)
        return Live(source, session, active).also { it.checkAccess() }
    }

    override suspend fun stage(source: GuestDeliverySource, active: () -> Boolean): GuestDeliveryCapsule {
        val run = live(source, active)
        val s = run.snapshot()
        require(s.row.revision(s.bootstrap) == source.revision)
        val guest = checkNotNull(mail.resolve(run.session, source.recipient, run::checkAccess))
        val prepared = calendar.prepare(run.session, source.scope, source.event, source.revision, s.row.string("UID"),
            s.metadata, s.bootstrap, s.row, guest.recipient, guest.canonicalEmail,
            source.method == GuestMailMethod.REQUEST, source.timestamp)
        return prepared.attachment.use { attachment ->
            require(prepared.before.title == source.title && prepared.after.title == source.title &&
                prepared.organizer.addressId == s.selection.address.addressId &&
                prepared.organizer.email == s.selection.address.email && attachment.recipient == source.recipient)
            val prefix = if (source.method == GuestMailMethod.REQUEST) "Invitation" else "Cancellation"
            val subject = prefix + ": " + source.title
            val pkg = checkNotNull(prepareGuestMailPackage(crypto, prepared.organizer, guest.recipient,
                attachment, subject, subject))
            val bytes = pkg.encodedForSealing()
            try {
                // Both frozen requests must pass the actual one-shot wire validators before Mail can be claimed.
                ProtonGuestCalendarWire.dispatchBytes(source.event.value, prepared.request).fill(0)
                ProtonGuestMailDispatchAttempt(run.session.sessionId.id, prepared.organizer.email,
                    source.recipient, source.method.name, bytes) { false }.close()
                run.checkAccess()
                codec.seal(source, buildJsonObject {
                    put("row", s.row); put("authority", s.authority); put("sender", prepared.organizer.email)
                    put("canonical", guest.canonicalEmail); put("key", guest.keyFingerprint)
                }, bytes.decodeToString(throwOnInvalidSequence = true), prepared.request)
            } finally { bytes.fill(0) }
        }
    }

    private suspend fun requalify(run: Live, capsule: GuestDeliveryCapsule): JsonObject {
        val original = codec.open(run.source, capsule)
        val s = run.snapshot()
        require(s.row == original.obj("row") && s.authority == original.obj("authority") &&
            s.row.revision(s.bootstrap) == run.source.revision && s.selection.address.email == original.string("sender"))
        val guest = checkNotNull(mail.resolve(run.session, run.source.recipient, run::checkAccess))
        require(guest.canonicalEmail == original.string("canonical") && guest.keyFingerprint == original.string("key"))
        run.checkAccess()
        return original
    }
    override suspend fun qualify(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, active: () -> Boolean): Boolean {
        requalify(live(source, active), capsule)
        return true
    }
    override suspend fun sendMail(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, active: () -> Boolean) =
        sendMailGuarded(source, capsule, active) { true }

    override suspend fun sendMailGuarded(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, active: () -> Boolean,
        beforeDispatch: suspend () -> Boolean): Long? {
        val run = live(source, active)
        val original = requalify(run, capsule)
        val bytes = codec.mail(capsule)
        try {
            if (!beforeDispatch()) return null
            return mail.send(run.session, original.string("sender"), source.recipient, source.method.name, bytes, active)
        } finally { bytes.fill(0) }
    }
    override suspend fun sendCalendar(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, active: () -> Boolean): GuestCalendarSubmission {
        val run = live(source, active)
        requalify(run, capsule)
        return write.send(run.session, source.scope.calendar.value, source.event.value, codec.calendar(capsule), active)
    }
    override suspend fun inspectCalendar(source: GuestDeliverySource, capsule: GuestDeliveryCapsule, retainedProof: String?,
        active: () -> Boolean): GuestCalendarEvidence? {
        val original = codec.open(source, capsule).obj("row")
        val run = live(source, active)
        val s = run.snapshot()
        val actual = calendar.inspect(run.session, source.scope, source.event, original.string("UID"), original,
            codec.calendar(capsule), s.metadata, s.bootstrap, s.row) ?: return null
        run.checkAccess()
        require(actual.eventId == source.event && actual.revision != source.revision && actual.content.title == source.title)
        return GuestCalendarEvidence(source.scope, actual.eventId, actual.revision,
            codec.proof(source, capsule, actual, retainedProof), actual)
    }
}
