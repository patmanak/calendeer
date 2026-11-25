// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink

/** Distinct one-exchange permit, never an idempotency key or a CREATE/UPDATE permit. */
internal class ProtonDeleteDispatchAttempt(private val url: HttpUrl, payload: String,
    private val allowsTransport: () -> Boolean = { true }) {
    private val body = DeleteBody(deleteOnlyBytes(payload))
    private val entered = AtomicBoolean()
    private val exchanged = AtomicBoolean()
    init {
        require(url.query == null && url.fragment == null && url.pathSegments.let {
            it.size == 5 && it[0] == "calendar" && it[1] == "v1" && it[2].isNotBlank() && it[3] == "events" && it[4] == "sync"
        })
    }
    val requestBody: RequestBody get() = body
    fun request(): Request = Request.Builder().url(url).put(body).tag(ProtonDeleteDispatchAttempt::class.java, this).build()
    internal fun enter(request: Request) = matches(request) && entered.compareAndSet(false, true) && transportAllowed(allowsTransport)
    internal fun exchange(request: Request) = matches(request) && entered.get() && exchanged.compareAndSet(false, true) && transportAllowed(allowsTransport)
    private fun matches(request: Request) = request.method == "PUT" && request.url == url && request.body === body && body.isOneShot()
    override fun toString() = "ProtonDeleteDispatchAttempt(redacted)"
}

/** Process-local exchange permit for a sealed whole-series batch after durable claim. */
internal class ProtonEntireSeriesDeleteDispatchAttempt(session: CatalogSession, sealed: ProtonSealedSeriesRemoval,
    codec: ProtonEntireSeriesRemovalCodec, private val allowsTransport: () -> Boolean) {
    private val sessionId = session.sessionId.id
    private val url = "https://calendar-api.proton.me/calendar/v1/".toHttpUrl().newBuilder()
        .addPathSegment(sealed.key.scope.calendar.value).addPathSegment("events").addPathSegment("sync").build()
    init {
        require(session.userId.id == sealed.key.scope.account.value && sessionId.isNotBlank())
        require(url.pathSegments == listOf("calendar", "v1", sealed.key.scope.calendar.value, "events", "sync"))
    }

    private enum class State { NEW, ENTERED, EXCHANGED, CLOSED }

    private val state = AtomicReference(State.NEW)
    private val body = SingleDispatchBody(entireSeriesDeleteBytes(codec, sealed)) {
        state.get() == State.EXCHANGED && allowsTransport()
    }

    fun request(): Request = Request.Builder().url(url).put(body)
        .tag(ProtonEntireSeriesDeleteDispatchAttempt::class.java, this).build()
    internal fun enter(request: Request) = advance(request, State.NEW, State.ENTERED)
    internal fun exchange(request: Request) = advance(request, State.ENTERED, State.EXCHANGED) {
        val authorization = request.headers.values("Authorization").singleOrNull() ?: return@advance false
        request.headers.values("x-pm-uid").singleOrNull() == sessionId && authorization.startsWith("Bearer ") &&
            authorization.removePrefix("Bearer ").isNotBlank()
    }

    private fun advance(request: Request, expected: State, next: State, qualified: () -> Boolean = { true }): Boolean {
        if (!matches(request) || !state.compareAndSet(expected, State.CLOSED) || !qualified() || !transportAllowed(allowsTransport))
            return false
        state.set(next)
        return true
    }

    private fun matches(request: Request) = request.method == "PUT" && request.url == url && request.body === body &&
        request.tag(ProtonEntireSeriesDeleteDispatchAttempt::class.java) === this
    override fun toString() = "ProtonEntireSeriesDeleteDispatchAttempt(redacted)"
}

private fun entireSeriesDeleteBytes(codec: ProtonEntireSeriesRemovalCodec, sealed: ProtonSealedSeriesRemoval): ByteArray = try {
    // Opening checks the sealed scope, ordered revisions and exact delete-only request before reconstructing canonical bytes.
    val payload = codec.open(sealed).request.toString()
    deleteBounded(payload)
    payload.toByteArray(Charsets.UTF_8)
} catch (_: Exception) { throw ProtonSingleDispatchDenied() }

internal fun deleteOnlyBytes(payload: String): ByteArray = try {
    deleteBounded(payload); require(UniqueJsonKeys(payload).validate())
    val root = (Json.parseToJsonElement(payload) as JsonObject).also { deleteValidateJson(it) }
    require(root.keys == setOf("MemberID", "Events") && root.string("MemberID").isNotBlank())
    val operation = root.array("Events").single() as JsonObject
    require(operation.keys == setOf("ID", "DeletionReason") && operation.string("ID").isNotBlank() && operation.number("DeletionReason") == 0L)
    payload.toByteArray(Charsets.UTF_8)
} catch (_: Exception) { throw ProtonSingleDispatchDenied() }

private class DeleteBody(private val bytes: ByteArray) : RequestBody() {
    private val written = AtomicBoolean()
    override fun contentType() = "application/json; charset=utf-8".toMediaType()
    override fun contentLength() = bytes.size.toLong()
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) {
        if (!written.compareAndSet(false, true)) throw ProtonSingleDispatchDenied()
        try { sink.write(bytes) } finally { bytes.fill(0) }
    }
    override fun toString() = "DeleteBody(redacted)"
}
