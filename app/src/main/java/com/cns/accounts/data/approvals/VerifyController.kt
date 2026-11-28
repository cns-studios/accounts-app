package com.cns.accounts.data.approvals

import androidx.compose.runtime.Immutable
import com.cns.accounts.R
import com.cns.accounts.data.UserMessage
import com.cns.accounts.data.api.ApiException
import com.cns.accounts.data.api.CnsApi
import com.cns.accounts.data.api.VerificationPrompt
import com.cns.accounts.data.api.VerificationStatus
import com.cns.accounts.data.api.VerifyResult
import com.cns.accounts.data.authenticator.TwoFactorManager
import com.cns.accounts.data.passkeys.NoPasskeyException
import com.cns.accounts.data.passkeys.PasskeyCancelledException
import com.cns.accounts.data.passkeys.PasskeyClient
import com.cns.accounts.data.authenticator.TwoFactorState
import com.cns.accounts.data.toUserMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The "Confirm it's you" dialog: one way at a time. */
@Immutable
data class VerifyUiState(
    val status: VerificationStatus,
    /** `password`, `email`, `totp`, `app` or `passkey`. */
    val factor: String,
    /** The account's email hint, for the email way. */
    val emailHint: String? = null,
    /** Set once the email code went out: the dialog then asks for the code. */
    val codeSentTo: String? = null,
    val value: String = "",
    val busy: Boolean = false,
    val waitingForPhone: Boolean = false,
    val error: UserMessage? = null,
) {
    /** Other ways that are still open, for "Use another way". */
    val canSwitch: Boolean get() = status.options.count { !it.done && it.factor != factor } > 0
    /** How many ways this change needs in all, and how many are done (for "1 of 2"). */
    val doneCount: Int get() = status.options.count { it.done }
}

/**
 * Answers `verification_required` (see [VerificationPrompt]): shows the next way the account
 * can prove who is there, sends each step to `/api/me/verify` and returns once the change has
 * what it needs. The authenticator code comes from this device when the app is the
 * authenticator, and the phone approval from this device when it is the approver, without
 * asking.
 */
class VerifyController(
    private val api: CnsApi,
    private val approvals: Approvals,
    private val twoFactor: TwoFactorManager,
    private val passkeys: PasskeyClient,
    private val scope: CoroutineScope,
    prompt: VerificationPrompt,
) {
    private val _state = MutableStateFlow<VerifyUiState?>(null)
    val state: StateFlow<VerifyUiState?> = _state.asStateFlow()

    private val oneAtATime = Mutex()
    private var result: CompletableDeferred<Boolean>? = null

    init {
        prompt.handler = { status -> oneAtATime.withLock { run(status) } }
    }

    private suspend fun run(status: VerificationStatus): Boolean {
        val done = CompletableDeferred<Boolean>()
        result = done
        scope.launch { show(status) }
        return done.await().also { _state.value = null }
    }

    /** Moves on to the next way, or finishes when the change has enough. */
    private suspend fun show(status: VerificationStatus, preferred: String? = null) {
        if (status.satisfied) return finish(true)
        val option = status.options.firstOrNull { it.factor == preferred && !it.done } ?: status.next ?: return finish(true)
        val emailHint = status.options.firstOrNull { it.factor == "email" }?.hint
        _state.value = VerifyUiState(status, option.factor, emailHint = emailHint)
        // The authenticator lives in this app: no need to type its code.
        if (option.factor == "totp" && twoFactor.state.value is TwoFactorState.Active) {
            twoFactor.currentCode()?.let { code -> return step { api.verify(status.action, "totp", value = code) } }
        }
    }

    fun setValue(value: String) = _state.update { it?.copy(value = value, error = null) }

    /** The dialog's main button for the current way. */
    fun submit() {
        val current = _state.value ?: return
        if (current.busy) return
        val action = current.status.action
        val value = current.value.trim()
        scope.launch {
            when {
                current.factor == "app" -> step(waiting = true) { approveOnPhone(action) }
                current.factor == "passkey" -> step { withPasskey(action) }
                current.factor == "email" && current.codeSentTo == null -> step { api.verify(action, "email", email = value, locale = locale()) }
                current.factor == "password" -> step { api.verify(action, "password", value = current.value) }
                else -> step { api.verify(action, current.factor, value = value) }
            }
        }
    }

    /** "Use another way": the next open way after the current one. */
    fun switchWay() {
        val current = _state.value ?: return
        if (current.busy) return
        val open = current.status.options.filter { !it.done }
        val next = open.getOrNull((open.indexOfFirst { it.factor == current.factor } + 1) % open.size) ?: return
        scope.launch { show(current.status, preferred = next.factor) }
    }

    fun cancel() {
        if (_state.value?.busy == true && _state.value?.waitingForPhone != true) return
        finish(false)
    }

    /** The passkey: a challenge from the server, answered by the phone's passkey, then checked. */
    private suspend fun withPasskey(action: String): VerifyResult {
        val challenge = api.verify(action, "passkey").passkeyChallenge ?: throw NoPasskeyException()
        return api.verify(action, "passkey", credential = passkeys.get(challenge))
    }

    private suspend fun approveOnPhone(action: String): VerifyResult = try {
        api.verify(action, "app")
    } catch (e: ApiException) {
        val challenge = e.approval?.takeIf { e.code == "approval_required" } ?: throw e
        approvals.approveOrAwait(challenge)
        api.verify(action, "app", approvalId = challenge.id)
    }

    private suspend fun step(waiting: Boolean = false, request: suspend () -> VerifyResult) {
        _state.update { it?.copy(busy = true, waitingForPhone = waiting, error = null) }
        val outcome = runCatching { request() }
        val current = _state.value ?: return
        outcome.onSuccess { res ->
            val sentTo = res.codeSentHint
            if (sentTo != null) {
                _state.value = current.copy(codeSentTo = sentTo, value = "", busy = false, waitingForPhone = false)
            } else {
                show(res.status)
            }
        }.onFailure { e ->
            val message = when {
                e is PasskeyCancelledException -> null
                e is NoPasskeyException -> UserMessage(resId = R.string.passkey_none)
                e is ApiException && e.code.startsWith("passkey") -> UserMessage(resId = R.string.passkey_failed)
                else -> e.toUserMessage()
            }
            _state.value = current.copy(busy = false, waitingForPhone = false, value = "", error = message)
        }
    }

    private fun finish(ok: Boolean) {
        result?.complete(ok)
        result = null
    }

    private fun locale(): String = java.util.Locale.getDefault().toLanguageTag()
}
