// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.sync

/** A frozen view of the other members. Only the child named by the edit can be updated. */
class DetachedEditProfile(master: RemoteChange.Upsert, siblings: List<RemoteChange.Upsert>) {
    val master = OccurrenceEditCandidate.freezeMaster(master)
    private val slots = generatedOccurrenceSlots(this.master.content)
    val siblings: List<RemoteChange.Upsert>

    init {
        require(siblings.size < slots.size)
        this.siblings = java.util.Collections.unmodifiableList(siblings.map(::freezeChild).sortedBy { it.eventId.value })
        require(this.siblings.map { it.eventId }.distinct().size == siblings.size)
        require(this.siblings.map { it.content.recurrence!!.original }.distinct().size == siblings.size)
    }

    fun freezeChild(child: RemoteChange.Upsert): RemoteChange.Upsert {
        require(child.eventId != master.eventId)
        boundedPersonalEdit(child.eventId.value, 4096)
        boundedPersonalEdit(child.revision.value, 4096)
        val recurrence = requireNotNull(child.content.recurrence)
        val slot = requireNotNull(recurrence.original)
        val canonical = EventRecurrence(master.content.recurrence!!.uid, original = slot)
        require(recurrence == canonical && slot in slots)
        return child.copy(content = freezePersonalEditContent(child.content).copy(recurrence = canonical))
    }

    internal fun requireCompatible(base: RemoteChange.Upsert, content: EventContent) {
        val child = freezeChild(base)
        require(content.recurrence == child.content.recurrence)
        require(content.description == child.content.description && content.location == child.content.location)
        require(siblings.none { it.eventId == base.eventId || it.content.recurrence == content.recurrence })
    }

    override fun equals(other: Any?) = other is DetachedEditProfile && master == other.master && siblings == other.siblings
    override fun hashCode() = 31 * master.hashCode() + siblings.hashCode()
    override fun toString() = "DetachedEditProfile(REDACTED)"
}

/** Use the master's calendar days in its zone, including across offset transitions. */
fun generatedOccurrenceSlots(content: EventContent): Set<RecurrencePoint> {
    val rule = CreateSeriesRule.parse(requireNotNull(content.recurrence?.rule))
    return (0 until rule.count).mapTo(linkedSetOf()) { index ->
        val days = index.toLong() * rule.interval
        when (val time = content.time) {
            is EventTime.AllDay -> RecurrencePoint.AllDay(time.start.plusDays(days))
            is EventTime.Timed -> RecurrencePoint.Timed(time.start.atZone(time.zone).plusDays(days).toInstant())
        }
    }
}

class DetachedEditCandidate(intent: LocalEditIntent) {
    private val profile = requireNotNull(intent.detachedProfile)
    private val flat = PersonalEditCandidate(intent.copy(detachedProfile = null,
        base = intent.base.copy(content = intent.base.content.copy(recurrence = null)),
        content = intent.content.copy(recurrence = null)))
    val changedFields get() = flat.changedFields
    private val child = profile.freezeChild(intent.base)
    val intent = flat.intent.copy(detachedProfile = profile, base = child,
        content = flat.intent.content.copy(recurrence = child.content.recurrence))
}
