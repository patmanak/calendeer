// SPDX-License-Identifier: GPL-3.0-or-later
package com.patmanak.proton.andcalendarbridge.data.calendar

import com.patmanak.proton.andcalendarbridge.sync.*

internal suspend fun AndroidCalendarProjection.inspectCapturedHandoffBaseInternal(frame: CapturedCreateHandoffFrame): CapturedHandoffCleanWitness? {
    val ack = frame.receipt.acknowledgement
    val intent = ack.baseline.occurrenceIntent
    val clean = if (intent != null) applyOccurrenceReceipt(OccurrenceNativeReceipt(OccurrenceReceiptAction.INSPECT_CLEAN,
        intent, ack.baseline.receipt, ack, frame)) else operation {
        captureCapturedCurrent(ack.baseline, expectedAck = ack, clean = true, handoff = frame) is CapturedNativeObservation.Supported
    }
    return if (clean) CapturedHandoffCleanWitness(frame) else null
}

internal suspend fun AndroidCalendarProjection.captureCapturedHandoffCurrentInternal(frame: CapturedCreateHandoffFrame): CapturedHandoffCurrentObservation {
    if (frame.occurrenceMaster != null) return transferredOccurrenceEdit(frame)?.let { CapturedHandoffCurrentObservation.Supported(it) }
        ?: CapturedHandoffCurrentObservation.Unsupported
    return operation {
        val ack = frame.receipt.acknowledgement
        when (val observed = captureCapturedCurrent(ack.baseline, expectedAck = ack, handoff = frame)) {
            is CapturedNativeObservation.Supported -> CapturedHandoffCurrentObservation.Supported(
                CapturedHandoffCurrent(frame, observed.snapshot.content, observed.snapshot.deleted))
            CapturedNativeObservation.Unsupported -> CapturedHandoffCurrentObservation.Unsupported
            CapturedNativeObservation.Unresolved -> CapturedHandoffCurrentObservation.Unresolved
        }
    }
}

internal suspend fun AndroidCalendarProjection.applyCapturedHandoffProjectionInternal(plan: CapturedHandoffProjection): AppliedCapturedHandoffProjection? {
    val ack = plan.frame.receipt.acknowledgement
    val intent = ack.baseline.occurrenceIntent
    val applied = if (intent != null) applyOccurrenceReceipt(OccurrenceNativeReceipt(OccurrenceReceiptAction.PROJECT,
        intent, ack.baseline.receipt, ack, plan.frame, plan)) else operation {
        captureCapturedCurrent(ack.baseline, expectedAck = ack, clean = true, handoff = plan.frame,
            handoffProjection = plan) is CapturedNativeObservation.Supported
    }
    return if (applied) AppliedCapturedHandoffProjection(plan) else null
}
