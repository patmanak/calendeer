// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.protonauth

import android.content.Context
import com.patmanak.proton.andcalendarbridge.auth.AuthenticationFlowPort
import com.patmanak.proton.andcalendarbridge.sync.*
import com.patmanak.proton.andcalendarbridge.sync.catalog.CalendarCatalogPort

/** The only public entry point: construction is cheap; storage/crypto work runs on IO. */
object ProtonAuthentication {
    val verification = HumanVerificationHost()
    @Volatile private var instance: SerializedAuthenticationPort? = null

    fun create(context: Context): AuthenticationFlowPort = shared(context)
    fun catalog(context: Context): CalendarCatalogPort = shared(context)
    fun events(context: Context): CalendarDeltaRemote = shared(context)
    fun createPreparations(context: Context): CalendarCreatePreparationPort = shared(context)
    fun createSubmissions(context: Context): CalendarCreateSubmissionPort = shared(context)
    fun localEditPreparations(context: Context): CalendarLocalEditPreparationPort = shared(context)
    fun localTextPreparations(context: Context): CalendarLocalTextPreparationPort = shared(context)
    fun personalPreparations(context: Context): CalendarPersonalPreparationPort = shared(context)
    fun personalUpdates(context: Context): CalendarPersonalUpdatePort = shared(context)
    fun guestDelivery(context: Context): CalendarGuestDeliveryPort = SerializedGuestDelivery(shared(context))
    fun localTimePreparations(context: Context): CalendarLocalTimePreparationPort = shared(context)
    fun titleUpdates(context: Context): CalendarTitleUpdateSubmissionPort = shared(context)
    fun textUpdates(context: Context): CalendarTextUpdateSubmissionPort = shared(context)
    fun timeUpdates(context: Context): CalendarTimeUpdateSubmissionPort = shared(context)
    /** Experimental typed deletion; no system worker or user-facing capability is implied. */
    fun deletions(context: Context): CalendarDeleteSubmissionPort = shared(context)
    /** Local display metadata only; unavailable or signed-out accounts return null. */
    suspend fun connectedAccountLabel(context: Context): String? = shared(context).connectedAccountLabel()
    internal suspend fun matchesIdentityHash(context: Context, account: AccountId, expectedHash: String): Boolean =
        shared(context).matchesIdentityHash(account, expectedHash)

    internal fun shared(context: Context): SerializedAuthenticationPort = instance ?: synchronized(this) {
        instance ?: SerializedAuthenticationPort(context.applicationContext, verification, enableDetachedEdits = true)
            .also { instance = it }
    }
}
