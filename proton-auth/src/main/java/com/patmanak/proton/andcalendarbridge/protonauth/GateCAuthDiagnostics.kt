// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 Patmanak
// Adapted from Contako; see proton-auth/PROVENANCE.md.
package com.patmanak.proton.andcalendarbridge.protonauth

import android.database.SQLException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import me.proton.core.network.domain.ApiException
import me.proton.core.network.domain.ApiResult

internal enum class GateCAuthDiagnosticClass {
    API_HTTP,
    API_PARSE,
    API_CONNECTION,
    ILLEGAL_STATE,
    ILLEGAL_ARGUMENT,
    STACK_OVERFLOW,
    LINKAGE,
    SECURITY,
    DB,
    NO_SUCH_ELEMENT,
    OTHER,
}

internal enum class GateCAuthPhase {
    BEGIN_LOGIN,
    SECRET_ENCODING,
    AUTH_INFO,
    SRP,
    PERFORM_LOGIN,
    PERSIST,
    UNLOCK,
}

internal data class GateCAuthDiagnosticEvent(
    val diagnosticClass: GateCAuthDiagnosticClass,
    val httpCode: Int? = null,
    val protonCode: Int? = null,
) {
    init {
        require(httpCode == null || httpCode in MIN_HTTP_CODE..MAX_HTTP_CODE)
        require(protonCode == null || protonCode in MIN_PROTON_CODE..MAX_PROTON_CODE)
    }

    private companion object {
        const val MIN_HTTP_CODE = 100
        const val MAX_HTTP_CODE = 599
        const val MIN_PROTON_CODE = 0
        const val MAX_PROTON_CODE = 999_999
    }
}

internal interface GateCAuthDiagnostic {
    fun onPhase(phase: GateCAuthPhase)
    fun onFailure(event: GateCAuthDiagnosticEvent)

    data object Disabled : GateCAuthDiagnostic {
        override fun onPhase(phase: GateCAuthPhase) = Unit
        override fun onFailure(event: GateCAuthDiagnosticEvent) = Unit
    }
}

internal suspend fun <T> executeSanitized(
    diagnostic: GateCAuthDiagnostic = GateCAuthDiagnostic.Disabled,
    block: suspend () -> GatewayOutcome<T>,
): GatewayOutcome<T> = try {
    block()
} catch (cancellation: CancellationException) {
    throw cancellation
} catch (error: Exception) {
    emitGateCAuthDiagnostic(diagnostic, error)
    classifyGateCOutcomeFailure(error)
}

internal fun emitGateCAuthDiagnostic(diagnostic: GateCAuthDiagnostic, error: Throwable) {
    try {
        diagnostic.onFailure(error.toGateCAuthDiagnostic())
    } catch (_: Exception) {
        Unit
    }
}

internal fun emitGateCAuthPhase(diagnostic: GateCAuthDiagnostic, phase: GateCAuthPhase) {
    try {
        diagnostic.onPhase(phase)
    } catch (_: Exception) {
        Unit
    }
}

internal fun Throwable.toGateCAuthDiagnostic(): GateCAuthDiagnosticEvent {
    var current: Throwable? = this
    repeat(MAX_DIAGNOSTIC_CAUSE_DEPTH) {
        val inspected = current ?: return GateCAuthDiagnosticEvent(GateCAuthDiagnosticClass.OTHER)
        val aggregate = inspected.toDirectGateCAuthDiagnostic()
        if (aggregate.diagnosticClass != GateCAuthDiagnosticClass.OTHER) return aggregate
        val next = inspected.cause
        if (next == null || next === inspected) return aggregate
        current = next
    }
    return GateCAuthDiagnosticEvent(GateCAuthDiagnosticClass.OTHER)
}

private fun Throwable.toDirectGateCAuthDiagnostic(): GateCAuthDiagnosticEvent = when (this) {
    is ApiException -> when (val apiError = error) {
        is ApiResult.Error.Http -> GateCAuthDiagnosticEvent(
            diagnosticClass = GateCAuthDiagnosticClass.API_HTTP,
            httpCode = apiError.httpCode.takeIf { it in 100..599 },
            protonCode = apiError.proton?.code?.takeIf { it in 0..999_999 },
        )
        is ApiResult.Error.Parse -> GateCAuthDiagnosticEvent(GateCAuthDiagnosticClass.API_PARSE)
        is ApiResult.Error.Connection -> GateCAuthDiagnosticEvent(GateCAuthDiagnosticClass.API_CONNECTION)
    }
    is StackOverflowError -> GateCAuthDiagnosticEvent(GateCAuthDiagnosticClass.STACK_OVERFLOW)
    is LinkageError -> GateCAuthDiagnosticEvent(GateCAuthDiagnosticClass.LINKAGE)
    is SecurityException -> GateCAuthDiagnosticEvent(GateCAuthDiagnosticClass.SECURITY)
    is SQLException -> GateCAuthDiagnosticEvent(GateCAuthDiagnosticClass.DB)
    is NoSuchElementException -> GateCAuthDiagnosticEvent(GateCAuthDiagnosticClass.NO_SUCH_ELEMENT)
    is IllegalStateException -> GateCAuthDiagnosticEvent(GateCAuthDiagnosticClass.ILLEGAL_STATE)
    is IllegalArgumentException -> GateCAuthDiagnosticEvent(GateCAuthDiagnosticClass.ILLEGAL_ARGUMENT)
    else -> GateCAuthDiagnosticEvent(GateCAuthDiagnosticClass.OTHER)
}

private const val MAX_DIAGNOSTIC_CAUSE_DEPTH = 8

private fun classifyGateCOutcomeFailure(error: Throwable): GatewayOutcome.Failure {
    val retryAfterMillis = ((error as? ApiException)?.error as? ApiResult.Error.Http)
        ?.retryAfter
        ?.inWholeMilliseconds
        ?.coerceAtLeast(0)
    return GatewayOutcome.Failure(classifyGateCFailure(error), retryAfterMillis)
}

internal fun classifyGateCFailure(error: Throwable): GatewayFailureCategory =
    if (error.containsHumanVerificationRequirement()) {
        GatewayFailureCategory.HUMAN_VERIFICATION_REQUIRED
    } else if (error.containsLocalRequestBudgetStop()) {
        GatewayFailureCategory.LOCAL_REQUEST_BUDGET_EXHAUSTED
    } else when (error) {
        is AuthenticationCleanupFailure -> error.category
        is ProtonSessionIdentityMismatch -> GatewayFailureCategory.AUTHENTICATION_REQUIRED
        is ApiException -> when (val apiError = error.error) {
            is ApiResult.Error.NoInternet -> GatewayFailureCategory.NETWORK_UNAVAILABLE
            is ApiResult.Error.Timeout -> GatewayFailureCategory.TIMEOUT
            is ApiResult.Error.Parse -> GatewayFailureCategory.MALFORMED_RESPONSE
            is ApiResult.Error.Connection -> GatewayFailureCategory.NETWORK_UNAVAILABLE
            is ApiResult.Error.Http -> when (apiError.httpCode) {
                401 -> GatewayFailureCategory.AUTHENTICATION_REQUIRED
                403 -> GatewayFailureCategory.PERMISSION_OR_PLAN_DENIED
                409 -> GatewayFailureCategory.CONFLICT
                422 -> GatewayFailureCategory.VALIDATION_REJECTED
                429 -> GatewayFailureCategory.RATE_LIMITED
                in 500..599 -> GatewayFailureCategory.REMOTE_SERVICE_FAILURE
                else -> GatewayFailureCategory.UNKNOWN
            }
        }
        is IOException -> GatewayFailureCategory.NETWORK_UNAVAILABLE
        is IllegalArgumentException -> GatewayFailureCategory.VALIDATION_REJECTED
        else -> GatewayFailureCategory.UNKNOWN
    }

private fun Throwable.containsLocalRequestBudgetStop(): Boolean {
    var current: Throwable? = this
    repeat(MAX_DIAGNOSTIC_CAUSE_DEPTH) {
        val inspected = current ?: return false
        if (inspected is GateCLocalRequestBudgetExceeded) return true
        current = inspected.cause?.takeUnless { it === inspected }
    }
    return false
}

internal class AuthenticationCleanupFailure(val category: GatewayFailureCategory) :
    IllegalStateException("AUTHENTICATION_CLEANUP_FAILED")

private fun Throwable.containsHumanVerificationRequirement(): Boolean {
    var current: Throwable? = this
    repeat(MAX_DIAGNOSTIC_CAUSE_DEPTH) {
        val inspected = current ?: return false
        if (inspected is GateCHumanVerificationRequired) return true
        val next = inspected.cause
        if (next == null || next === inspected) return false
        current = next
    }
    return false
}
