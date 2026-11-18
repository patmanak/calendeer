package com.patmanak.proton.andcalendarbridge.protonauth

import java.io.IOException
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ProtonGuestMailDispatchTest {
    private val sender = "organizer@example.invalid"
    private val guest = "guest@example.invalid"
    private fun fixture(method: String) = """
        {"AutoSaveContacts":0,"AttachmentKeys":[],"Message":{"Subject":"Meeting","Sender":{"Address":"$sender","Name":"Organizer"},
        "ToList":[{"Address":"$guest","Name":"Guest"}],"CCList":[],"BCCList":[],"MIMEType":"text/plain",
        "Body":"-----BEGIN PGP MESSAGE-----\nfixture\n-----END PGP MESSAGE-----",
        "Attachments":[{"Filename":"invite.ics","MIMEType":"text/calendar; method=$method","Contents":"Ag=="}]},
        "Packages":[{"Type":1,"MIMEType":"text/plain","Body":"BA==","Addresses":{"$guest":{"Type":1,"Signature":1,
        "BodyKeyPacket":"AQ==","AttachmentKeyPackets":["Aw=="]}}}]}
        """.trimIndent().toByteArray()

    @Test fun ordinaryPostCannotEnterDirectMailTransport() {
        val client = OkHttpClient.Builder().withSingleDispatchGuards().addInterceptor {
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(200)
                .message("synthetic").body("{}".toResponseBody()).build()
        }.build()
        val request = Request.Builder().url("https://calendar-api.proton.me/mail/v4/messages/send/direct")
            .post("{}".toRequestBody()).build()
        assertThrows(IOException::class.java) { client.newCall(request).execute().close() }
    }

    @Test fun authenticatedOneShotPreservesExactBytesForBothMethods() {
        for (method in listOf("REQUEST", "CANCEL")) {
            val payload = fixture(method)
            val expected = payload.copyOf()
            ProtonGuestMailDispatchAttempt("session", sender, guest, method, payload) { true }.use { attempt ->
                payload.fill(0)
                val request = Request.Builder().url(directGuestMailUrl).post(attempt.requestBody)
                    .tag(ProtonGuestMailDispatchAttempt::class.java, attempt).header("x-pm-uid", "session")
                    .header("Authorization", "Bearer fixture").build()
                assertFalse(attempt.authorize(request, network = true))
                assertTrue(attempt.authorize(request, network = false))
                assertFalse(attempt.authorize(request, network = false))
                assertTrue(attempt.authorize(request, network = true))
                val sink = Buffer()
                attempt.requestBody.writeTo(sink)
                assertArrayEquals(expected, sink.readByteArray())
                assertThrows(IOException::class.java) { attempt.requestBody.writeTo(sink) }
                assertFalse(attempt.authorize(request, network = true))
                assertTrue(attempt.matchesResponse(request))
            }
        }
    }

    @Test fun authLeaseOrBodySubstitutionCannotSend() {
        var active = true
        ProtonGuestMailDispatchAttempt("session", sender, guest, "REQUEST", fixture("REQUEST")) { active }.use { attempt ->
            val request = Request.Builder().url(directGuestMailUrl).post(attempt.requestBody)
                .tag(ProtonGuestMailDispatchAttempt::class.java, attempt).header("x-pm-uid", "session")
                .header("Authorization", "Bearer fixture").build()
            assertFalse(attempt.authorize(request.newBuilder().post("{}".toRequestBody()).build(), false))
            assertFalse(attempt.authorize(request.newBuilder().url("https://example.invalid/mail/v4/messages/send/direct").build(), false))
            assertTrue(attempt.authorize(request, false))
            assertFalse(attempt.authorize(request.newBuilder().header("x-pm-uid", "other").build(), true))
            assertFalse(attempt.authorize(request.newBuilder().removeHeader("Authorization").build(), true))
            assertTrue(attempt.authorize(request, true))
            active = false
            val sink = Buffer()
            assertThrows(IOException::class.java) { attempt.requestBody.writeTo(sink) }
            assertEquals(0L, sink.size)
        }
    }

    @Test fun directPermitRejectsAnotherRoutingIdentityMethodAndClearMaterial() {
        val source = fixture("REQUEST").decodeToString()
        for (payload in listOf(source.replace(guest, "other@example.invalid"), source.replace(sender, guest),
            source.replace("method=REQUEST", "method=CANCEL"), source.replace("\"Type\":1", "\"Type\":4"),
            source.replace("\"Signature\":1", "\"Signature\":0"), source.replace("\"AttachmentKeys\":[]", "\"AttachmentKeys\":[\"clear\"]"),
            source.replace("\"CCList\":[]", "\"CCList\":[{}]"), source.replace("\"AutoSaveContacts\":0", "\"AutoSaveContacts\":1,\"AutoSaveContacts\":0"))) {
            assertThrows(IllegalArgumentException::class.java) {
                ProtonGuestMailDispatchAttempt("session", sender, guest, "REQUEST", payload.toByteArray()) { true }
            }
        }
    }

    @Test fun onlyAnUnambiguousSubmissionReceiptSuppliesDeliveryTime() {
        assertEquals(123L, guestDeliveryTime("""{"Code":1000,"DeliveryTime":123}"""))
        for (response in listOf("""{"Code":1000}""", """{"Code":1000,"DeliveryTime":0}""",
            """{"Code":1001,"DeliveryTime":1}""", """{"Code":1000,"DeliveryTime":"1"}""",
            """{"Code":1000,"DeliveryTime":1,"DeliveryTime":2}""", """{"Code":1000,"DeliveryTime":2147483648}""",
            """{"Code":1000,"DeliveryTime":1,"Error":"inconsistent"}""")) assertNull(guestDeliveryTime(response))
    }
}
