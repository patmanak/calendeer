// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.GuestCalendarSubmission
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.proton.core.network.data.ApiProvider
import me.proton.core.network.data.protonApi.BaseRetrofitApi
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink
import okio.GzipSource
import okio.buffer
import retrofit2.http.*

/** Each admitted operation allows a single authenticated exchange of these exact frozen bytes. */
internal class ProtonGuestCalendarDispatchAttempt(private val url: HttpUrl, private val sessionId: String,
    eventId: String, request: JsonObject, private val active: () -> Boolean) {
    private val entered = AtomicBoolean()
    private val exchanged = AtomicBoolean()
    private val written = AtomicBoolean()
    @Volatile var outcome = GuestCalendarSubmission.INSPECT
        private set
    private val bytes = ProtonGuestCalendarWire.dispatchBytes(eventId, request)
    init {
        require(url.scheme == "https" && url.host == "calendar-api.proton.me" && url.port == 443 &&
            url.query == null && url.fragment == null && sessionId.isNotBlank() && url.pathSegments.let {
                it.size == 5 && it[0] == "calendar" && it[1] == "v1" && it[2].isNotBlank() &&
                    it[3] == "events" && it[4] == "sync"
            })
    }
    val requestBody = object : RequestBody() {
        override fun contentType() = "application/json; charset=utf-8".toMediaType()
        override fun contentLength() = bytes.size.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) {
            if (!exchanged.get() || !written.compareAndSet(false, true) || !transportAllowed(active))
                throw ProtonSingleDispatchDenied()
            try { sink.write(bytes) } finally { bytes.fill(0) }
        }
    }
    private fun matches(request: Request) = request.method == "PUT" && request.url == url && request.body === requestBody
    fun enter(request: Request) = matches(request) && entered.compareAndSet(false, true) && transportAllowed(active)
    fun exchange(request: Request): Boolean {
        val auth = request.headers.values("Authorization").singleOrNull() ?: return false
        return matches(request) && entered.get() && exchanged.compareAndSet(false, true) &&
            request.headers.values("x-pm-uid").singleOrNull() == sessionId &&
            auth.startsWith("Bearer ") && auth.drop(7).isNotBlank() && transportAllowed(active)
    }
    fun clear() = bytes.fill(0)
    internal fun capture(response: Response) {
        val request = response.request
        if (!exchanged.get() || !matches(request) || request.tag(ProtonGuestCalendarDispatchAttempt::class.java) !== this ||
            request.headers.values("x-pm-uid").singleOrNull() != sessionId) return
        if (response.code in guestHttpRefusals) { outcome = GuestCalendarSubmission.REJECTED; return }
        if (response.code !in 200..299) return
        try {
            val encodings = response.headers.values("Content-Encoding")
            if (encodings.size > 1) return
            val max = 2_097_152L
            response.peekBody(max + 1).use { peek ->
                if (peek.contentLength() > max) return
                val source = when (encodings.singleOrNull()?.lowercase()) {
                    null, "identity" -> peek.source()
                    "gzip" -> GzipSource(peek.source()).buffer()
                    else -> return
                }
                source.use {
                    if (!it.request(max + 1)) outcome = guestCalendarResponse(
                        it.readByteArray().decodeToString(throwOnInvalidSequence = true))
                }
            }
        } catch (_: Exception) { /* Malformed or interrupted response requires signed inspection. */ }
    }
    override fun toString() = "ProtonGuestCalendarDispatchAttempt(redacted)"
}

private val guestHttpRefusals = setOf(400, 401, 403, 404, 405, 409, 410, 412, 413, 415, 422)

internal fun guestCalendarResponse(text: String): GuestCalendarSubmission = try {
    require(text.length <= 2_097_152 && UniqueJsonKeys(text).validate())
    val root = Json.parseToJsonElement(text).jsonObject
    fun refused(response: JsonObject): Boolean {
        val code = response.number("Code")
        return code in 1..Int.MAX_VALUE.toLong() && code !in setOf(1000L, 1001L) &&
            response.keys.all { it in setOf("Code", "Error", "Details", "Event") } &&
            (response["Event"] == null || response["Event"] == JsonNull) &&
            (response["Error"] == null || response["Error"] == JsonNull || response.string("Error").isNotBlank())
    }
    val rejected = if ("Responses" !in root) refused(root) else {
        require(root.number("Code") in setOf(1000L, 1001L) && root.keys == setOf("Code", "Responses"))
        val item = root.array("Responses").single().jsonObject
        require(item.keys == setOf("Index", "Response") && item.number("Index") == 0L)
        refused(item.obj("Response"))
    }
    if (rejected) GuestCalendarSubmission.REJECTED else GuestCalendarSubmission.INSPECT
} catch (_: Exception) { GuestCalendarSubmission.INSPECT }

/** Observe the exact raw response before Core transforms authorization and server errors. */
internal class ProtonGuestCalendarResponseInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        request.tag(ProtonGuestCalendarDispatchAttempt::class.java)?.capture(response)
        return response
    }
}

internal interface ProtonGuestCalendarApi : BaseRetrofitApi {
    @Streaming @PUT("calendar/v1/{calendar}/events/sync")
    suspend fun update(@Path("calendar") calendar: String, @Body body: RequestBody,
        @Tag attempt: ProtonGuestCalendarDispatchAttempt): retrofit2.Response<ResponseBody>
}

internal class ProtonGuestCalendarRemote(private val provider: ApiProvider) {
    suspend fun send(session: CatalogSession, calendar: String, eventId: String, request: JsonObject,
        active: () -> Boolean, claim: suspend () -> Boolean): GuestCalendarSubmission {
        val url = "https://calendar-api.proton.me/calendar/v1/".toHttpUrl().newBuilder()
            .addPathSegment(calendar).addPathSegment("events").addPathSegment("sync").build()
        val attempt = ProtonGuestCalendarDispatchAttempt(url, session.sessionId.id, eventId, request, active)
        try {
            provider.get<ProtonGuestCalendarApi>(sessionId = session.sessionId).invoke(forceNoRetryOnConnectionErrors = true) {
                if (!transportAllowed(active) || !claim()) throw ProtonSingleDispatchDenied()
                val response = update(calendar, attempt.requestBody, attempt)
                response.body()?.close()
                response.errorBody()?.close()
            }.valueOrThrow
        } catch (cancelled: CancellationException) {
            if (attempt.outcome != GuestCalendarSubmission.REJECTED) throw cancelled
        } catch (_: Exception) {
            // The response interceptor can already have observed a refusal before Core throws.
        } finally { attempt.clear() }
        return attempt.outcome
    }
}
