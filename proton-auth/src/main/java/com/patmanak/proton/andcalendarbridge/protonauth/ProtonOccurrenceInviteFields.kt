// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import com.patmanak.proton.andcalendarbridge.sync.*
import java.time.Instant
import java.time.ZoneOffset

internal object ProtonOccurrenceInviteFields {
    /** Plain-text subset of Web's invite-data comparison; rich-title transformations stay held. */
    fun personalOnly(before: EventContent, after: EventContent): Boolean {
        fun plain(value: String) = value.replace("\r\n", "\n")
        val oldTitle = plain(before.title); val newTitle = plain(after.title)
        if (oldTitle != newTitle && listOf(oldTitle, newTitle).any { title -> title.any { it in "<>&" } })
            throw ProtonPersonalPatchException()
        fun trim(value: String) = value.trim { it in '\u0009'..'\u000d' || it in '\u2000'..'\u200a' ||
            it in " \u00a0\u1680\u2028\u2029\u202f\u205f\u3000\ufeff" }
        return trim(oldTitle) == trim(newTitle) && occurrenceBounds(before.time) == occurrenceBounds(after.time)
    }

    fun occurrenceBounds(time: EventTime): Pair<Instant, Instant> = when (time) {
        is EventTime.AllDay -> time.start.atStartOfDay(ZoneOffset.UTC).toInstant() to time.endExclusive.atStartOfDay(ZoneOffset.UTC).toInstant()
        is EventTime.Timed -> time.start to time.end
    }
}
