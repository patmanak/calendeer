// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.patmanak.proton.andcalendarbridge.protonauth.ProtonEventPreparationCryptoProbe
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GuestCalendarCryptoDeviceTest {
    @Test fun organizerSignsAnAdditionAndRemovalAndGuestOpensItsOwnKeyPacket() = runBlocking {
        assertEquals("VERIFIED", ProtonEventPreparationCryptoProbe.runGuestChanges())
    }
}
