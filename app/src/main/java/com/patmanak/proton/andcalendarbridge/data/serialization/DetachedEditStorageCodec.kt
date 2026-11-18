// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.data.serialization

import com.patmanak.proton.andcalendarbridge.sync.*
import org.json.JSONArray
import org.json.JSONObject

/** The first entry is the master, followed by siblings in the profile's canonical event-ID order. */
internal object DetachedEditStorageCodec {
    fun encode(profile: DetachedEditProfile): String {
        val members = JSONArray()
        var size = 2
        for (member in listOf(profile.master) + profile.siblings) {
            val payload = PersonalUpdateAcknowledgementCodec.encodeChange(member)
            size += payload.toByteArray(Charsets.UTF_8).size + if (members.length() == 0) 0 else 1
            require(size <= PersonalEditPreparation.MAX_PAYLOAD_BYTES)
            members.put(JSONObject(payload))
        }
        return members.toString()
    }

    fun decode(payload: String): DetachedEditProfile {
        require(payload.length <= PersonalEditPreparation.MAX_PAYLOAD_BYTES)
        val members = JSONArray(payload)
        require(members.length() in 1..366)
        fun member(index: Int) = PersonalUpdateAcknowledgementCodec.decodeChange(members.getJSONObject(index).toString()) as RemoteChange.Upsert
        return DetachedEditProfile(member(0), (1 until members.length()).map(::member)).also { require(encode(it) == payload) }
    }
}
