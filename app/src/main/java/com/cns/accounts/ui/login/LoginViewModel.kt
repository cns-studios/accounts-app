package com.cns.accounts.ui.login

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cns.accounts.AppContainer
import com.cns.accounts.R
import com.cns.accounts.data.passkeys.NoPasskeyException
import com.cns.accounts.data.passkeys.PasskeyCancelledException
import com.cns.accounts.data.UserMessage
import com.cns.accounts.data.api.ApiException
import com.cns.accounts.data.api.ApprovalChallenge
import com.cns.accounts.data.api.ApprovalPoll
import com.cns.accounts.data.api.LoginResult
import com.cns.accounts.data.toUserMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class EmailRecoveryStage { Address, Code, Password }

@Immutable
data class LoginUiState(
    val username: String = "",
    val password: String = "",
    val code: String = "",
    // Non-null once the password was accepted and auth-v2 asked for a TOTP code.
    val loginToken: String? = null,
    val codePrefilled: Boolean = false,
    // Require Security App: the sign-in waits for the approver phone ([loginToken] is the TOTP
    // fallback). [usingFallback]: the user chose the code instead, which turns the requirement off.
    val awaitingApproval: Boolean = false,
    val usingFallback: Boolean = false,
    // false: the welcome page (Log In / Create Account); true: the username/password form.
    val showCredentials: Boolean = false,
    // A sign-in on a new device: a code from the account's email. Non-null while that step shows
    // ([loginToken] is the sign-in); [emailCodeSent] once the code went out.
    val emailCodeHint: String? = null,
    val emailCodeSent: Boolean = false,
    // "Sign in with a code by email": the account and its address, before the code.
    val emailSignIn: Boolean = false,
    // The code stands in for the password: "if it matches, we sent a code".
    val emailPasswordless: Boolean = false,
    // "Forgot your password?": the choices (code by email, recovery phrase, ask our team).
    val recoveryChoices: Boolean = false,
    // The recovery phrase form: username + recovery phrase + a new password.
    val recovering: Boolean = false,
    // "Get a code by email": the address, then the code, then a new password.
    val emailRecovery: EmailRecoveryStage? = null,
    val email: String = "",
    val recoverToken: String = "",
    val needsAuthenticator: Boolean = false,
    // "Ask our team for help": a few optional answers, then the request number.
    val supportRequest: Boolean = false,
    val accountAge: String = "",
    val lastSignIn: String = "",
    val apps: String = "",
    val message: String = "",
    val supportTicket: String? = null,
    val phrase: String = "",
    val newPassword: String = "",
    val newPasswordConfirm: String = "",
    val isBusy: Boolean = false,
    val error: UserMessage? = null,
)

/**
 * Password sign-in through auth-v2's mobile endpoints (`/api/auth/mobile/login` and `/login/2fa`),
 * which hand the refresh token back in the body for [com.cns.accounts.data.session.SessionManager]
 * to keep. When this device's authenticator holds the account's CNS key, the 2FA step is pre-filled.
 * With Require Security App on, the sign-in waits for the approver: when that is this phone, it
 * approves its own sign-in (after the screen-lock check); otherwise it waits, with the 2FA code as
 * the way out for a lost phone.
 */
class LoginViewModel(private val container: AppContainer) : ViewModel() {
    private val _uiState = MutableStateFlow(LoginUiState())
    val uiState: StateFlow<LoginUiState> = _uiState.asStateFlow()
    private var approvalJob: Job? = null

    fun updateUsername(value: String) = _uiState.update { it.copy(username = value, error = null) }
    fun updatePassword(value: String) = _uiState.update { it.copy(password = value, error = null) }
    fun updateCode(value: String) = _uiState.update { it.copy(code = value, codePrefilled = false, error = null) }
    fun updatePhrase(value: String) = _uiState.update { it.copy(phrase = value, error = null) }
    fun updateNewPassword(value: String) = _uiState.update { it.copy(newPassword = value, error = null) }
    fun updateNewPasswordConfirm(value: String) = _uiState.update { it.copy(newPasswordConfirm = value, error = null) }
    fun updateEmail(value: String) = _uiState.update { it.copy(email = value, error = null) }
    fun updateAccountAge(value: String) = _uiState.update { it.copy(accountAge = value, error = null) }
    fun updateLastSignIn(value: String) = _uiState.update { it.copy(lastSignIn = value, error = null) }
    fun updateApps(value: String) = _uiState.update { it.copy(apps = value, error = null) }
    fun updateMessage(value: String) = _uiState.update { it.copy(message = value, error = null) }

    /** "Forgot your password?" from the sign-in form or the 2FA step: the ways back in. */
    fun showRecovery() {
        if (_uiState.value.isBusy) return
        approvalJob?.cancel()
        _uiState.update { LoginUiState(username = it.username, showCredentials = true, recoveryChoices = true) }
    }

    fun chooseRecoveryPhrase() = _uiState.update { it.copy(recoveryChoices = false, recovering = true, error = null) }

    fun chooseEmailRecovery() = _uiState.update {
        val typed = it.username.trim()
        it.copy(recoveryChoices = false, emailRecovery = EmailRecoveryStage.Address, email = if ('@' in typed) typed else it.email, error = null)
    }

    fun chooseSupport() = _uiState.update {
        val typed = it.username.trim()
        it.copy(recoveryChoices = false, supportRequest = true, email = if ('@' in typed) typed else it.email, error = null)
    }

    /** Sends the recovery code. The answer is the same whether or not the address matched. */
    fun submitEmailRecoveryAddress() {
        val state = _uiState.value
        if (state.isBusy) return
        if (state.username.isBlank() || state.email.isBlank()) {
            _uiState.update { it.copy(error = UserMessage(resId = R.string.fill_all_fields)) }
            return
        }
        _uiState.update { it.copy(isBusy = true, error = null) }
        viewModelScope.launch {
            runCatching { container.api.recoverEmailStart(state.username.trim(), state.email.trim(), locale()) }
                .onSuccess { token -> _uiState.update { it.copy(isBusy = false, recoverToken = token, code = "", emailRecovery = EmailRecoveryStage.Code) } }
                .onFailure { error -> _uiState.update { it.copy(isBusy = false, error = recoveryMessage(error)) } }
        }
    }

    fun submitEmailRecoveryCode() {
        val state = _uiState.value
        if (state.isBusy) return
        if (state.code.length != 6) {
            _uiState.update { it.copy(error = UserMessage(resId = R.string.fill_all_fields)) }
            return
        }
        _uiState.update { it.copy(isBusy = true, error = null) }
        viewModelScope.launch {
            runCatching { container.api.recoverEmailVerify(state.recoverToken, state.code) }
                .onSuccess { needs ->
                    _uiState.update { it.copy(isBusy = false, needsAuthenticator = needs, code = "", emailRecovery = EmailRecoveryStage.Password) }
                }
                .onFailure { error -> _uiState.update { it.copy(isBusy = false, code = "", error = recoveryMessage(error)) } }
        }
    }

    /** The new password (plus the authenticator code when the account has one). Signs every device out. */
    fun submitEmailRecoveryPassword() {
        val state = _uiState.value
        if (state.isBusy) return
        val problem = when {
            state.newPassword.length < 12 -> R.string.password_too_short
            state.newPassword != state.newPasswordConfirm -> R.string.passwords_dont_match
            state.needsAuthenticator && state.code.length != 6 -> R.string.recover_email_authenticator_needed
            else -> null
        }
        if (problem != null) {
            _uiState.update { it.copy(error = UserMessage(resId = problem)) }
            return
        }
        _uiState.update { it.copy(isBusy = true, error = null) }
        viewModelScope.launch {
            runCatching { container.api.recoverEmailReset(state.recoverToken, state.newPassword, state.code) }
                .onSuccess {
                    _uiState.value = LoginUiState(username = state.username.trim(), showCredentials = true)
                    container.messages.show(R.string.recover_email_done)
                }
                .onFailure { error -> _uiState.update { it.copy(isBusy = false, error = recoveryMessage(error)) } }
        }
    }

    /** "Ask our team for help". */
    fun submitSupportRequest() {
        val state = _uiState.value
        if (state.isBusy) return
        if (state.username.isBlank() || state.email.isBlank()) {
            _uiState.update { it.copy(error = UserMessage(resId = R.string.fill_all_fields)) }
            return
        }
        _uiState.update { it.copy(isBusy = true, error = null) }
        viewModelScope.launch {
            runCatching {
                container.api.recoveryRequest(
                    username = state.username.trim(),
                    email = state.email.trim(),
                    accountAge = state.accountAge.trim(),
                    lastSignIn = state.lastSignIn.trim(),
                    apps = state.apps.trim(),
                    message = state.message.trim(),
                    locale = locale(),
                    requestId = requestId,
                )
            }
                .onSuccess { ticket -> _uiState.update { it.copy(isBusy = false, supportTicket = ticket) } }
                .onFailure { error -> _uiState.update { it.copy(isBusy = false, error = recoveryMessage(error)) } }
        }
    }

    // One request id per form, so a retry after a lost answer finds the same ticket.
    private val requestId = java.util.UUID.randomUUID().toString()

    /** "Sign in with a code by email" on the sign-in form. */
    fun chooseEmailSignIn() = _uiState.update {
        if (it.isBusy) return@update it
        val typed = it.username.trim()
        it.copy(emailSignIn = true, password = "", email = if ('@' in typed) "" else it.email, error = null)
    }

    /** Sends the code. The answer is the same whether or not the address matched. */
    fun submitEmailSignIn() {
        val state = _uiState.value
        if (state.isBusy) return
        val identifier = state.username.trim()
        val typedAddress = '@' in identifier
        if (identifier.isBlank() || (!typedAddress && state.email.isBlank())) {
            _uiState.update { it.copy(error = UserMessage(resId = R.string.fill_all_fields)) }
            return
        }
        _uiState.update { it.copy(isBusy = true, error = null) }
        viewModelScope.launch {
            runCatching { container.api.loginEmailStart(identifier, if (typedAddress) "" else state.email.trim(), locale()) }
                .onSuccess { started ->
                    _uiState.update {
                        it.copy(isBusy = false, loginToken = started.loginToken, emailCodeHint = started.hint, emailCodeSent = true, emailPasswordless = true, code = "")
                    }
                }
                .onFailure { error -> _uiState.update { it.copy(isBusy = false, error = recoveryMessage(error)) } }
        }
    }

    /** The sign-in code step: type the address first when the code did not go out yet. */
    fun sendEmailCode() {
        val state = _uiState.value
        val loginToken = state.loginToken ?: return
        if (state.isBusy) return
        if (state.email.isBlank()) {
            _uiState.update { it.copy(error = UserMessage(resId = R.string.fill_all_fields)) }
            return
        }
        _uiState.update { it.copy(isBusy = true, error = null) }
        viewModelScope.launch {
            runCatching { container.api.loginEmailSend(loginToken, state.email.trim(), locale()) }
                .onSuccess { _uiState.update { it.copy(isBusy = false, emailCodeSent = true, code = "") } }
                .onFailure { error -> _uiState.update { it.copy(isBusy = false, error = recoveryMessage(error)) } }
        }
    }

    fun submitEmailCode() {
        val state = _uiState.value
        val loginToken = state.loginToken ?: return
        if (state.isBusy) return
        if (state.code.length != 6) {
            _uiState.update { it.copy(error = UserMessage(resId = R.string.fill_all_fields)) }
            return
        }
        _uiState.update { it.copy(isBusy = true, error = null) }
        viewModelScope.launch {
            runCatching { container.api.loginEmailVerify(loginToken, state.code) }
                .onSuccess(::handleResult)
                .onFailure { error -> _uiState.update { it.copy(isBusy = false, code = "", error = recoveryMessage(error)) } }
        }
    }

    private fun locale(): String = java.util.Locale.getDefault().toLanguageTag()

    private fun recoveryMessage(error: Throwable): UserMessage = when ((error as? ApiException)?.code) {
        "invalid_email_code", "recover_email_invalid", "login_email_failed" -> UserMessage(resId = R.string.email_code_wrong)
        "email_code_limited", "too_many_attempts", "rate_limited" -> UserMessage(resId = R.string.email_code_wait)
        "invalid_email", "invalid_ticket" -> UserMessage(resId = R.string.email_invalid)
        "authenticator_required" -> UserMessage(resId = R.string.recover_email_authenticator_needed)
        "invalid_code" -> UserMessage(resId = R.string.two_factor_failed)
        "weak_password" -> UserMessage(resId = R.string.password_too_short)
        else -> error.toUserMessage()
    }

    /**
     * Redeems the recovery phrase: auth-v2 sets the new password, turns 2FA and Require Security
     * App off and signs every session out. The user then signs in with the new password.
     */
    fun submitRecovery() {
        val state = _uiState.value
        if (state.isBusy) return
        val check = container.recoveryWords.check(state.phrase)
        val problem = when {
            state.username.isBlank() || state.newPassword.isEmpty() -> R.string.fill_all_fields
            check.unknown.isNotEmpty() -> R.string.recovery_phrase_unknown_word
            !check.complete -> R.string.recovery_phrase_incomplete
            state.newPassword.length < 12 -> R.string.password_too_short
            state.newPassword != state.newPasswordConfirm -> R.string.passwords_dont_match
            else -> null
        }
        if (problem != null) {
            _uiState.update { it.copy(error = UserMessage(resId = problem)) }
            return
        }
        _uiState.update { it.copy(isBusy = true, error = null) }
        viewModelScope.launch {
            runCatching { container.api.recoverAccount(state.username.trim(), check.words.joinToString(" "), state.newPassword) }
                .onSuccess {
                    _uiState.value = LoginUiState(username = state.username.trim(), showCredentials = true)
                    container.messages.show(R.string.account_recovered)
                }
                .onFailure { error ->
                    val message = when ((error as? ApiException)?.code) {
                        "recovery_failed" -> UserMessage(resId = R.string.recovery_failed)
                        "invalid_phrase" -> UserMessage(resId = R.string.recovery_phrase_invalid)
                        "account_locked" -> UserMessage(resId = R.string.recovery_account_locked)
                        else -> error.toUserMessage()
                    }
                    _uiState.update { it.copy(isBusy = false, error = message) }
                }
        }
    }

    fun submitCredentials() {
        val state = _uiState.value
        if (state.isBusy) return
        if (state.username.isBlank() || state.password.isEmpty()) {
            _uiState.update { it.copy(error = UserMessage(resId = R.string.sign_in_missing_fields)) }
            return
        }
        _uiState.update { it.copy(isBusy = true, error = null) }
        viewModelScope.launch {
            runCatching { container.api.login(state.username.trim(), state.password) }
                .onSuccess(::handleResult)
                .onFailure { error -> fail(error, wrongCredentials = R.string.login_failed) }
        }
    }

    fun submitCode() {
        val state = _uiState.value
        val loginToken = state.loginToken ?: return
        if (state.isBusy) return
        if (state.code.length != 6) {
            _uiState.update { it.copy(error = UserMessage(resId = R.string.fill_all_fields)) }
            return
        }
        // A pre-filled code may have rolled over while the screen sat open; send a current one.
        val code = if (state.codePrefilled) deviceCode(state.username) ?: state.code else state.code
        _uiState.update { it.copy(isBusy = true, error = null) }
        viewModelScope.launch {
            runCatching { container.api.loginTwoFactor(loginToken, code) }
                .onSuccess(::handleResult)
                .onFailure { error -> fail(error, wrongCredentials = R.string.two_factor_failed) }
        }
    }

    /** "Continue" on the welcome page (after "Log In" split into Continue / Use Passkey). */
    fun showCredentials() = _uiState.update { it.copy(showCredentials = true, error = null) }

    /**
     * "Use Passkey": the phone's passkey for CNS Accounts stands in for the password. What the
     * account has on top (phone approval, a code on a new device) follows like after a password.
     */
    fun usePasskey() {
        if (_uiState.value.isBusy) return
        _uiState.update { it.copy(isBusy = true, error = null) }
        viewModelScope.launch {
            runCatching {
                val challenge = container.api.passkeyLoginStart()
                val credential = container.passkeys.get(challenge.options)
                container.api.passkeyLoginFinish(challenge.loginToken, credential)
            }.onSuccess(::handleResult).onFailure { error ->
                _uiState.update { it.copy(isBusy = false) }
                when {
                    error is PasskeyCancelledException -> Unit
                    error is NoPasskeyException -> container.messages.show(R.string.passkey_none, isError = true)
                    error is ApiException && error.code.startsWith("passkey") -> container.messages.show(R.string.passkey_failed, isError = true)
                    else -> container.messages.show(error)
                }
            }
        }
    }

    /** "Use a 2FA code instead" while waiting for the approver phone. */
    fun useCodeInstead() {
        val state = _uiState.value
        if (state.loginToken == null) return
        approvalJob?.cancel()
        val prefill = deviceCode(state.username)
        _uiState.update {
            it.copy(awaitingApproval = false, usingFallback = true, code = prefill.orEmpty(), codePrefilled = prefill != null, isBusy = false, error = null)
        }
    }

    /** Back: from the 2FA or approval step to the form, from the form to the welcome page. */
    fun back() {
        val state = _uiState.value
        if (state.awaitingApproval) approvalJob?.cancel() else if (state.isBusy) return
        _uiState.value = when {
            // From one of the ways back in to the list of them.
            state.recovering || state.supportRequest || state.emailRecovery == EmailRecoveryStage.Address ->
                LoginUiState(username = state.username, showCredentials = true, recoveryChoices = true)
            state.emailRecovery != null -> state.copy(emailRecovery = EmailRecoveryStage.Address, code = "", error = null)
            // From the code back to the address, from the address back to the password.
            state.emailPasswordless && state.emailCodeHint != null ->
                LoginUiState(username = state.username, email = state.email, showCredentials = true, emailSignIn = true)
            state.emailSignIn -> LoginUiState(username = state.username, showCredentials = true)
            state.recoveryChoices || state.loginToken != null || state.awaitingApproval -> LoginUiState(username = state.username, showCredentials = true)
            else -> LoginUiState(username = state.username)
        }
    }

    private fun handleResult(result: LoginResult) {
        when (result) {
            is LoginResult.SignedIn -> {
                container.account.onSignedIn(result.user)
                container.session.establish(result.tokens)
                _uiState.value = LoginUiState()
            }
            is LoginResult.TwoFactorRequired -> {
                val prefill = deviceCode(_uiState.value.username)
                _uiState.update {
                    it.copy(
                        // After a code by email: the authenticator step comes next.
                        emailCodeHint = null,
                        emailSignIn = false,
                        emailPasswordless = false,
                        loginToken = result.loginToken,
                        password = "",
                        code = prefill.orEmpty(),
                        codePrefilled = prefill != null,
                        isBusy = false,
                    )
                }
            }
            is LoginResult.ApprovalRequired -> awaitApproval(result.approval, result.loginToken)
            is LoginResult.EmailCodeRequired -> _uiState.update {
                val typed = it.username.trim()
                it.copy(
                    loginToken = result.loginToken,
                    emailCodeHint = result.emailHint,
                    emailCodeSent = result.codeSent,
                    email = if ('@' in typed) typed else "",
                    password = "",
                    code = "",
                    isBusy = false,
                )
            }
        }
    }

    private fun awaitApproval(approval: ApprovalChallenge, loginToken: String?) {
        val approvals = container.approvals
        val ownUserId = approvals.approverFor(_uiState.value.username)
        _uiState.update {
            it.copy(emailCodeHint = null, emailSignIn = false, emailPasswordless = false, password = "", loginToken = loginToken, awaitingApproval = ownUserId == null, isBusy = ownUserId != null, error = null)
        }
        approvalJob = viewModelScope.launch {
            try {
                // This phone is the approver: approve the sign-in it just started itself.
                if (ownUserId != null) approvals.approveOwnSignIn(ownUserId, approval)
                val done = approvals.awaitDecision(approval) as? ApprovalPoll.Completed
                    ?: throw ApiException(200, "bad_response", "The server did not return a session")
                handleResult(container.api.approvedSignIn(done.json, _uiState.value.username.trim()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _uiState.update { LoginUiState(username = it.username, showCredentials = true, error = e.toUserMessage()) }
            }
        }
    }

    // Only from a key this device holds for this very account.
    private fun deviceCode(username: String): String? =
        container.authenticator.entryForUsername(username)?.codeAt(System.currentTimeMillis())

    private fun fail(error: Throwable, wrongCredentials: Int) {
        // auth-v2's mobile endpoints answer every rejected sign-in with a generic 401.
        val message = if (error is ApiException && error.isUnauthorized) UserMessage(resId = wrongCredentials) else error.toUserMessage()
        _uiState.update { it.copy(isBusy = false, error = message) }
    }
}
