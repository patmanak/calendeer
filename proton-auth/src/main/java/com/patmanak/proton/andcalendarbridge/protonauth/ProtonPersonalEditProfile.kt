// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*
import java.time.Instant
import java.time.ZoneOffset

internal enum class ProtonPersonalEditProfile(val kind: String, val version: Int) {
    PERSONAL("personal-edit-v2", 2), SERIES("personal-series-v3", 3), DETACHED("personal-detached-v4", 4);

    val preparationFormat = AdapterFormat("proton-calendar-offline-personal-edit-preparation", version)
    val requestFormat = AdapterFormat("proton-calendar-personal-edit-request", version)

    fun freeze(intent: LocalEditIntent, timestamp: Instant): LocalEditIntent = when (this) {
        PERSONAL -> freezePersonalRequest(intent, timestamp)
        SERIES -> freezeSeriesRequest(intent, timestamp)
        DETACHED -> {
            if (intent.format != EVENT_FORMAT || timestamp.nano != 0 || timestamp.atOffset(ZoneOffset.UTC).year !in 1970..9999)
                localEditUnavailable(LocalEditPreparationFailure.UNSUPPORTED)
            try { DetachedEditCandidate(intent).intent }
            catch (_: IllegalArgumentException) { localEditUnavailable(LocalEditPreparationFailure.UNSUPPORTED) }
        }
    }

    fun preparationCapability(port: CalendarPersonalPreparationPort): AdapterFormat? = when (this) {
        PERSONAL -> port.personalFormat
        SERIES -> port.seriesFormat
        DETACHED -> port.detachedFormat
    }
    fun updateCapability(port: CalendarPersonalUpdatePort): AdapterFormat? = when (this) {
        PERSONAL -> port.personalUpdateFormat
        SERIES -> port.seriesUpdateFormat
        DETACHED -> port.detachedUpdateFormat
    }
    suspend fun prepare(port: CalendarPersonalPreparationPort, intent: LocalEditIntent, timestamp: Instant,
        admit: (CalendarScope) -> Boolean) = when (this) {
        PERSONAL -> port.preparePersonal(intent, timestamp, admit)
        SERIES -> port.prepareSeries(intent, timestamp, admit)
        DETACHED -> port.prepareDetached(intent, timestamp, admit)
    }
}

internal val PersonalEditPreparation.protonProfile: ProtonPersonalEditProfile get() = when {
    isDetached -> ProtonPersonalEditProfile.DETACHED
    isSeries -> ProtonPersonalEditProfile.SERIES
    else -> ProtonPersonalEditProfile.PERSONAL
}
