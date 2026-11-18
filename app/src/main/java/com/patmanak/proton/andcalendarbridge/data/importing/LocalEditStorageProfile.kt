// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.data.importing

import android.database.Cursor
import com.patmanak.proton.andcalendarbridge.data.serialization.DetachedEditStorageCodec
import com.patmanak.proton.andcalendarbridge.sync.*

/** Preserve SQL NULL for historical observations. Invalid storage never becomes an absent profile. */
internal val detachedFamilyColumn = "CASE WHEN detached_family IS NULL THEN NULL " +
    "WHEN typeof(detached_family)='text' AND length(CAST(detached_family AS BLOB))<=${PersonalEditPreparation.MAX_PAYLOAD_BYTES} " +
    "THEN CAST(detached_family AS BLOB) ELSE 0 END"

internal fun readDetachedFamily(row: Cursor, column: Int): DetachedEditProfile? =
    if (row.isNull(column)) null else DetachedEditStorageCodec.decode(ImportSqlValues.archiveString(row, column))

/** Explicit observation formats, not preparation or submission capabilities. */
internal fun readLocalEditProfile(row: Cursor, column: Int, base: RemoteChange.Upsert,
    replacement: RemoteChange.Upsert): SeriesEditProfile? {
    require(row.getType(column) == Cursor.FIELD_TYPE_INTEGER)
    return when (row.getLong(column)) {
        1L -> null // Frozen historical simple observations.
        2L -> SeriesEditProfile(CreateSeriesRule.parse(requireNotNull(base.content.recurrence?.rule)),
            CreateSeriesRule.parse(requireNotNull(replacement.content.recurrence?.rule)))
        else -> throw IllegalArgumentException("Unsupported local edit profile")
    }
}
