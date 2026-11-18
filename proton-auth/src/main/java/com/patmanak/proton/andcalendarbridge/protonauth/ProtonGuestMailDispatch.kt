// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import java.io.IOException
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl

internal val directGuestMailUrl = "https://calendar-api.proton.me/mail/v4/messages/send/direct".toHttpUrl()

/** One authenticated exchange of the exact bytes previously frozen before the durable Mail claim. */
internal class ProtonGuestMailDispatchAttempt(private val sessionId: String, sender: String, recipient: String,
    method: String, bytes: ByteArray, private val allowsTransport: () -> Boolean) : AutoCloseable {
    private val entered = AtomicBoolean()
    private val exchanged = AtomicBoolean()
    private val body = SingleDispatchBody(guestMailBytes(sender, recipient, method, bytes)) { exchanged.get() && allowsTransport() }
    val requestBody: RequestBody get() = body
    init { require(sessionId.isNotBlank()) }

    internal fun authorize(request: Request, network: Boolean): Boolean {
        if (request.url != directGuestMailUrl || request.method != "POST" || request.body !== body ||
            request.tag(ProtonGuestMailDispatchAttempt::class.java) !== this) return false
        if (!network) return entered.compareAndSet(false, true) && transportAllowed(allowsTransport)
        return entered.get() && transportAllowed(allowsTransport) &&
            request.headers.values("x-pm-uid").singleOrNull() == sessionId &&
            request.headers.values("Authorization").singleOrNull()?.let { it.startsWith("Bearer ") && it.drop(7).isNotBlank() } == true &&
            exchanged.compareAndSet(false, true)
    }

    fun matchesResponse(request: Request) = exchanged.get() && request.url == directGuestMailUrl && request.method == "POST" &&
        request.body === body && request.tag(ProtonGuestMailDispatchAttempt::class.java) === this
    override fun close() = body.close()
    override fun toString() = "ProtonGuestMailDispatchAttempt(redacted)"
}

internal class ProtonGuestMailGuard(private val network: Boolean) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val attempt = request.tag(ProtonGuestMailDispatchAttempt::class.java)
        if (attempt != null || request.url.pathSegments.filter { it.isNotEmpty() } == directGuestMailUrl.pathSegments) {
            if (attempt?.authorize(request, network) != true) throw IOException("GUEST_MAIL_DISPATCH_DENIED")
        }
        return chain.proceed(request)
    }
}

/** Accept only the encrypted single-address structure emitted by prepareGuestMailPackage. */
private fun guestMailBytes(sender: String, recipient: String, method: String, bytes: ByteArray): ByteArray {
    require(validGuestMailbox(sender) && validGuestMailbox(recipient) && !sender.equals(recipient, true))
    require(method in setOf("REQUEST", "CANCEL") && bytes.size in 1..2_097_152)
    val raw = bytes.copyOf()
    try {
        val text = raw.decodeToString(throwOnInvalidSequence = true)
        require(UniqueJsonKeys(text).validate())
        val root = Json.parseToJsonElement(text).jsonObject
        fun JsonObject.fields(vararg names: String) = require(keys == names.toSet())
        fun JsonObject.packet(name: String) = checkPacket(string(name))
        fun JsonObject.singleObject(name: String) = array(name).single().jsonObject
        fun JsonObject.mailbox(address: String) {
            fields("Address", "Name")
            require(string("Address") == address && string("Name").isNotBlank())
        }
        root.fields("AutoSaveContacts", "AttachmentKeys", "Message", "Packages")
        require(root.number("AutoSaveContacts") == 0L && root.array("AttachmentKeys").isEmpty())
        val message = root.obj("Message")
        message.fields("Subject", "Sender", "ToList", "CCList", "BCCList", "MIMEType", "Body", "Attachments")
        require(message.string("Subject").let { it.length in 1..512 && it.none(Char::isISOControl) })
        message.obj("Sender").mailbox(sender)
        message.singleObject("ToList").mailbox(recipient)
        require(message.array("CCList").isEmpty() && message.array("BCCList").isEmpty() && message.string("MIMEType") == "text/plain")
        val body = message.string("Body").trimEnd()
        require(body.startsWith("-----BEGIN PGP MESSAGE-----") && body.endsWith("-----END PGP MESSAGE-----"))
        val attachment = message.singleObject("Attachments")
        attachment.fields("Filename", "MIMEType", "Contents")
        require(attachment.string("Filename") == "invite.ics" && attachment.string("MIMEType") == "text/calendar; method=$method")
        attachment.packet("Contents")
        val pack = root.singleObject("Packages")
        pack.fields("Type", "MIMEType", "Body", "Addresses")
        require(pack.number("Type") == 1L && pack.string("MIMEType") == "text/plain")
        pack.packet("Body")
        val addresses = pack.obj("Addresses")
        addresses.fields(recipient)
        val target = addresses.obj(recipient)
        target.fields("Type", "Signature", "BodyKeyPacket", "AttachmentKeyPackets")
        require(target.number("Type") == 1L && target.number("Signature") == 1L)
        target.packet("BodyKeyPacket")
        val key = target.array("AttachmentKeyPackets").single().jsonPrimitive
        require(key.isString)
        checkPacket(key.content)
        return raw
    } catch (_: Exception) {
        raw.fill(0)
        throw IllegalArgumentException("Invalid guest Mail package")
    }
}

private fun checkPacket(text: String) {
    require(text.isNotEmpty())
    Base64.getDecoder().decode(text).fill(0)
}

internal fun guestDeliveryTime(text: String): Long? = try {
    require(text.length <= 8192 && UniqueJsonKeys(text).validate())
    val root = Json.parseToJsonElement(text).jsonObject
    require(root.number("Code") == 1000L && root["Error"] == null)
    root.number("DeliveryTime").takeIf { it in 1..Int.MAX_VALUE.toLong() }
} catch (_: Exception) { null }
