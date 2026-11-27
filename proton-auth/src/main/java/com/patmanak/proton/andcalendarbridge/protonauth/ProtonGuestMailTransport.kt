// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.proton.core.crypto.common.context.CryptoContext
import me.proton.core.key.data.api.KeyApi
import me.proton.core.key.data.api.response.toPublicAddressInfo
import me.proton.core.key.domain.entity.key.*
import me.proton.core.network.data.ApiProvider
import me.proton.core.network.data.protonApi.BaseRetrofitApi
import okhttp3.ResponseBody
import okhttp3.RequestBody
import retrofit2.http.*

internal interface GuestMailSettingsReadApi : BaseRetrofitApi {
    @Streaming @GET("mail/v4/settings") suspend fun settings(): ResponseBody
    @Streaming @GET("core/v4/addresses/canonical")
    suspend fun canonical(@Query("Emails[]") email: String): ResponseBody
    @Streaming @GET("contacts/v4/contacts/emails")
    suspend fun contacts(@Query("Page") page: Int, @Query("PageSize") size: Int): ResponseBody
}

internal interface GuestMailDirectApi : BaseRetrofitApi {
    @Streaming @POST("mail/v4/messages/send/direct")
    suspend fun send(@Body body: RequestBody, @Tag attempt: ProtonGuestMailDispatchAttempt): retrofit2.Response<ResponseBody>
}

internal class ResolvedGuestMailRecipient(val canonicalEmail: String, val recipient: InternalGuestMailRecipient) {
    val keyFingerprint = MessageDigest.getInstance("SHA-256").digest(recipient.key.key.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
    override fun toString() = "ResolvedGuestMailRecipient(redacted)"
}

internal class ProtonGuestMailTransport(private val provider: ApiProvider, private val crypto: CryptoContext) {
    suspend fun send(session: CatalogSession, sender: String, email: String, method: String, payload: ByteArray,
        allowsTransport: () -> Boolean, claim: suspend () -> Boolean): Long? = try {
        ProtonGuestMailDispatchAttempt(session.sessionId.id, sender, email, method, payload, allowsTransport).use { attempt ->
            provider.get<GuestMailDirectApi>(sessionId = session.sessionId).invoke(forceNoRetryOnConnectionErrors = true) {
                if (!transportAllowed(allowsTransport) || !claim()) throw ProtonSingleDispatchDenied()
                val response = send(attempt.requestBody, attempt)
                response.errorBody()?.close()
                requireNotNull(response.body()).use {
                    require(response.code() == 200 && attempt.matchesResponse(response.raw().request))
                    requireNotNull(guestDeliveryTime(CalendarCatalogBodyReader.read(it)))
                }
            }.valueOrThrow
        }
    } catch (cancelled: CancellationException) { throw cancelled }
      catch (_: Exception) { null }

    @Suppress("DEPRECATION")
    suspend fun resolve(session: CatalogSession, email: String, checkpoint: suspend () -> Unit): ResolvedGuestMailRecipient? {
        return try {
            require(validGuestMailbox(email))
            checkpoint()
            val reads = provider.get<GuestMailSettingsReadApi>(sessionId = session.sessionId)
            val mime = reads.invoke(forceNoRetryOnConnectionErrors = true) {
                settings().use { guestDraftMimeType(CalendarCatalogBodyReader.read(it)) }
            }.valueOrThrow
            checkpoint()
            val canonical = reads.invoke(forceNoRetryOnConnectionErrors = true) {
                canonical(email).use { canonicalGuestMailbox(email, CalendarCatalogBodyReader.read(it)) }
            }.valueOrThrow
            checkpoint()
            val contacts = inspectGuestContactIndex(canonical) { page, size ->
                checkpoint()
                reads.invoke(forceNoRetryOnConnectionErrors = true) { contacts(page, size) }.valueOrThrow
            }
            if (contacts !in setOf(GuestContactMatch.DEFAULT, GuestContactMatch.ABSENT)) return null
            checkpoint()
            val directory = provider.get<KeyApi>(sessionId = session.sessionId)
            val modern = directory.invoke(forceNoRetryOnConnectionErrors = true) {
                getAllActivePublicKeys(email, internalOnly = 0).toPublicAddressInfo(email)
            }.valueOrThrow
            checkpoint()
            val legacy = directory.invoke(forceNoRetryOnConnectionErrors = true) {
                getPublicAddressKeys(email).toPublicAddress(email)
            }.valueOrThrow
            checkpoint()
            val recipient = agreedGuestMailKey(email, modern, legacy, mime) ?: return null
            val key = recipient.key.key
            if (crypto.pgpCrypto.isKeyExpired(key) || crypto.pgpCrypto.isKeyRevoked(key)) return null
            ResolvedGuestMailRecipient(canonical, recipient)
        } catch (cancelled: CancellationException) { throw cancelled }
          catch (_: Exception) { null }
    }
}

internal fun validGuestMailbox(email: String) = email.length in 3..254 && email.matches(Regex("[a-zA-Z0-9._+-]+@[a-zA-Z0-9.-]+"))

internal fun guestDraftMimeType(text: String): String {
    require(UniqueJsonKeys(text).validate())
    val root = Json.parseToJsonElement(text).jsonObject
    require(root.number("Code") == 1000L)
    val settings = root.obj("MailSettings")
    require(settings.number("PGPScheme") in setOf(1L, 2L, 4L, 8L, 16L, 32L))
    return settings.string("DraftMIMEType").also { require(it in setOf("text/plain", "text/html")) }
}

internal fun canonicalGuestMailbox(email: String, text: String): String {
    require(UniqueJsonKeys(text).validate())
    val root = Json.parseToJsonElement(text).jsonObject
    require(root.number("Code") == 1001L)
    val row = root.array("Responses").single().jsonObject
    require(row.string("Email") == email)
    val response = row.obj("Response")
    require(response.number("Code") == 1000L)
    return response.string("CanonicalEmail").also { require(validGuestMailbox(it)) }
}

@Suppress("DEPRECATION")
internal fun agreedGuestMailKey(email: String, modern: PublicAddressInfo, legacy: PublicAddress, mime: String): InternalGuestMailRecipient? {
    if (modern.email != email || modern.warnings.isNotEmpty() || !modern.catchAll?.keys.isNullOrEmpty() ||
        !modern.unverified?.keys.isNullOrEmpty() || legacy.recipient != Recipient.Internal) return null
    val candidate = internalGuestMailRecipient(email, legacy, GuestContactPreferences.DEFAULTS, mime) ?: return null
    val direct = internalGuestMailRecipient(email, legacy.copy(keys = modern.address.keys), GuestContactPreferences.DEFAULTS, mime)
        ?: return null
    return direct.takeIf { candidate.key == it.key }
}
