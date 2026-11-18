package com.patmanak.proton.andcalendarbridge.protonauth

import me.proton.core.key.domain.entity.key.*
import org.junit.Assert.*
import org.junit.Test

@Suppress("DEPRECATION")
class ProtonGuestMailRecipientTest {
    private val email = "guest@example.test"
    private val key = PublicAddressKey(email, 3, PublicKey("synthetic-public-key", true, true, true, true))
    private val address = PublicAddress(email, Recipient.Internal.value, null, listOf(key), null, null)
    private val defaults = GuestContactPreferences.DEFAULTS
    private fun resolve(candidate: PublicAddress? = address, prefs: GuestContactPreferences = defaults,
        mime: String? = "text/plain") = internalGuestMailRecipient(email, candidate, prefs, mime)

    @Test fun resolvesExactPrimaryInternalRecipientFromKnownDefaults() {
        val selected = requireNotNull(resolve())
        assertEquals(email, selected.address)
        assertEquals(key.publicKey, selected.key)
        assertFalse(selected.toString().contains(email))
        assertFalse(selected.toString().contains(key.publicKey.key))
    }

    @Test fun unqualifiedContactIdentityOrKeyCannotFallBackToMail() {
        assertNull(resolve(null))
        assertNull(resolve(address.copy(email = "other@example.test")))
        assertNull(resolve(address.copy(recipientType = Recipient.External.value)))
        assertNull(resolve(address.copy(keys = emptyList())))
        assertNull(resolve(address.copy(keys = listOf(key, key))))
        for (invalid in listOf(key.copy(email = "other@example.test"), key.copy(flags = 1), key.copy(flags = 2),
            key.copy(flags = 3 or KeyFlags.EmailNoEncrypt), key.copy(flags = 3 or KeyFlags.EmailNoSign),
            key.copy(source = PublicAddressKeySource.Wkd),
            key.copy(publicKey = key.publicKey.copy(isActive = false)), key.copy(publicKey = key.publicKey.copy(canEncrypt = false)))) {
            assertNull(resolve(address.copy(keys = listOf(invalid))))
        }
        assertNull(resolve(prefs = GuestContactPreferences.UNRESOLVED))
        assertNull(resolve(prefs = GuestContactPreferences.CUSTOM))
        assertNull(resolve(mime = null))
    }

    @Test fun bothDirectoriesMustAgreeOnAnEligibleDirectPrimary() {
        val modern = PublicAddressInfo(email, PublicAddressKeyData(listOf(key)), warnings = emptyList(),
            protonMx = false, isProton = 0)
        val recipient = requireNotNull(agreedGuestMailKey(email, modern, address, "text/plain"))
        val resolved = ResolvedGuestMailRecipient(email, recipient)
        assertTrue(resolved.keyFingerprint.matches(Regex("[0-9a-f]{64}")))
        assertEquals(resolved.keyFingerprint, ResolvedGuestMailRecipient(email, recipient).keyFingerprint)
        assertFalse(resolved.toString().contains(email))
        for (info in listOf(modern.copy(email = "alias@example.test"), modern.copy(warnings = listOf("warning")),
            modern.copy(address = PublicAddressKeyData(emptyList())), modern.copy(catchAll = modern.address),
            modern.copy(unverified = modern.address), modern.copy(address = PublicAddressKeyData(listOf(
                key.copy(publicKey = key.publicKey.copy(key = "rotated"))))))) {
            assertNull(agreedGuestMailKey(email, info, address, "text/plain"))
        }
        assertNull(agreedGuestMailKey(email, modern, address.copy(recipientType = Recipient.External.value), "text/plain"))
    }

    @Test fun preferenceAndCanonicalRepliesAreStrictlyBound() {
        val canonical = """{"Code":1001,"Responses":[{"Email":"$email","Response":{"Code":1000,"CanonicalEmail":"canonical@example.test"}}]}"""
        assertEquals("canonical@example.test", canonicalGuestMailbox(email, canonical))
        for (bad in listOf(canonical.replace(email, "other@example.test"), canonical.replace("1001", "1000"),
            canonical.replace("canonical@example.test", "bad mailbox"),
            canonical.replace("\"Code\":1001", "\"Code\":1000,\"Code\":1001"))) {
            assertThrows(Exception::class.java) { canonicalGuestMailbox(email, bad) }
        }
        val settings = """{"Code":1000,"MailSettings":{"DraftMIMEType":"text/html","PGPScheme":1}}"""
        assertEquals("text/html", guestDraftMimeType(settings))
        assertThrows(Exception::class.java) { guestDraftMimeType(settings.replace("text/html", "unknown")) }
    }
}
