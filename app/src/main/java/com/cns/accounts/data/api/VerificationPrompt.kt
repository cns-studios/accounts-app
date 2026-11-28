package com.cns.accounts.data.api

/**
 * "Confirm it's you": when an account change answers `verification_required`, [CnsApi] hands
 * the status here and retries the change once [confirm] returns true. The app's
 * [VerifyController][com.cns.accounts.data.approvals.VerifyController] sets [handler]; without
 * one nothing can be confirmed and the change fails with [VerificationCancelledException].
 */
class VerificationPrompt {
    @Volatile
    var handler: (suspend (VerificationStatus) -> Boolean)? = null

    suspend fun confirm(status: VerificationStatus): Boolean = handler?.invoke(status) ?: false
}

class VerificationCancelledException : Exception("Not confirmed")
