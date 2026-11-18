// SPDX-License-Identifier: GPL-3.0-only
package com.patmanak.proton.andcalendarbridge.protonauth

import java.util.Locale

internal object ProtonEventLines {
    private const val MAX_LINES = 20_000
    data class Block(val start: Int, val end: Int, val logical: String, val folded: Boolean = false) {
        override fun toString() = "Block(REDACTED)"
    }

    /** Offsets and framing only: opaque values and components are never mapped or rewritten. */
    fun blocks(text: String): List<Block> {
        require(!text.startsWith('\uFEFF'))
        val result = mutableListOf<Block>()
        var offset = 0
        var lines = 0
        var start = 0
        var blockEnd = 0
        var folded = false
        val logical = StringBuilder()
        fun flush() {
            if (logical.isNotEmpty()) result += Block(start, blockEnd, logical.toString(), folded)
        }
        while (offset < text.length) {
            require(++lines <= MAX_LINES)
            val delimiter = text.indexOf("\r\n", offset)
            val end = if (delimiter < 0) text.length else delimiter
            require(end >= offset)
            val line = text.substring(offset, end)
            // Proton Web's wrapper omits only this final delimiter. Never normalize signed bytes.
            if (delimiter < 0) require(line.equals("END:VCALENDAR", ignoreCase = true))
            require(line.isNotEmpty() && line.none { it.isISOControl() && it != '\t' })
            if (line.first() == ' ' || line.first() == '\t') {
                require(logical.isNotEmpty())
                logical.append(line.substring(1))
                folded = true
            } else {
                flush()
                logical.setLength(0)
                logical.append(line)
                start = offset
                folded = false
            }
            blockEnd = if (delimiter < 0) end else end + 2
            offset = blockEnd
        }
        flush()
        return result
    }

    /** Locate the first value delimiter outside quoted parameters, keeping their bytes opaque. */
    fun property(line: String): Pair<String, String> {
        var quoted = false
        var delimiter = -1
        for (index in line.indices) {
            if (line[index] == '"') quoted = !quoted
            if (line[index] == ':' && !quoted) { delimiter = index; break }
        }
        require(delimiter > 0)
        val header = line.substring(0, delimiter)
        val name = header.substringBefore(';')
        require(name.matches(Regex("[A-Za-z0-9-]+")))
        return name.uppercase(Locale.ROOT) to header
    }
}
