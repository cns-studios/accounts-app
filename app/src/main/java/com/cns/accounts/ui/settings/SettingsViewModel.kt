package com.cns.accounts.ui.settings

import android.app.Application
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.cns.accounts.AppContainer
import com.cns.accounts.BuildConfig
import com.cns.accounts.R
import com.cns.accounts.data.Profile
import com.cns.accounts.data.SettingsData
import com.cns.accounts.data.SettingsToggles
import com.cns.accounts.data.UserMessage
import com.cns.accounts.data.api.AccountUser
import com.cns.accounts.data.api.ApiException
import com.cns.accounts.data.api.PasskeyInfo
import com.cns.accounts.data.api.VerificationCancelledException
import com.cns.accounts.data.authenticator.TwoFactorState
import com.cns.accounts.data.passkeys.PasskeyCancelledException
import com.cns.accounts.data.securityStatus
import com.cns.accounts.data.toUserMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * "Your Account": profile edits, 2FA (through [AppContainer.twoFactor]), Require Security App
 * (through [AppContainer.approvals]), password, avatar and deletion against auth-v2 (device
 * settings and sign-out are [AppSettingsViewModel]'s; the recovery phrase has its own page,
 * [RecoveryPhraseViewModel]). While Require Security App is on, the password, username and
 * deletion requests wait for an approval, which this device gives itself when it is the approver.
 */
class SettingsViewModel(
    private val container: AppContainer,
    private val application: Application,
) : ViewModel() {
    private val account = container.account
    private val twoFactorManager = container.twoFactor
    private val messages = container.messages
    private val dialog = MutableStateFlow<SettingsDialog?>(null)
    private val enablingTwoFactor = MutableStateFlow(false)
    private val switchingRequireApp = MutableStateFlow<Boolean?>(null)

    val uiState: StateFlow<SettingsUiState> = combine(
        account.user,
        container.securityMilestones.celebrated,
        dialog,
        enablingTwoFactor,
        switchingRequireApp,
        container.approvals.approverElsewhere,
    ) { values ->
        val user = values[0] as AccountUser?
        @Suppress("UNCHECKED_CAST")
        val celebrated = values[1] as Set<String>?
        val dialog = values[2] as SettingsDialog?
        val enabling = values[3] as Boolean
        val switchingRequireApp = values[4] as Boolean?
        val approverElsewhere = values[5] as String?
        val twoFactor = user?.totpEnabled == true
        val security = securityStatus(
            twoFactorEnabled = twoFactor,
            securityApp = user?.requireAppApproval == true,
            recoveryPhrase = user?.recoveryPhraseEnabled == true,
            email = user?.emailHint != null,
        )
        SettingsUiState(
            data = SettingsData(
                profile = Profile(user?.username.orEmpty(), twoFactor, user?.avatarUrl),
                security = security,
                // Shown on while it is being turned on, so the toggle doesn't bounce back meanwhile.
                toggles = SettingsToggles(
                    twoFactorAuthentication = twoFactor || enabling,
                    requireSecurityApp = switchingRequireApp ?: (user?.requireAppApproval == true),
                    approverElsewhere = approverElsewhere.takeIf { user?.requireAppApproval == true },
                    recoveryPhrase = user?.recoveryPhraseEnabled == true,
                    emailHint = user?.emailHint,
                    passkeys = user?.passkeys ?: 0,
                ),
                newlyCompletedFactors = if (user == null || celebrated == null) {
                    emptySet()
                } else {
                    security.factors.filter { it.achieved && it.id !in celebrated }.mapTo(HashSet()) { it.id }
                },
            ),
            dialog = dialog,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    /** The security center showed a factor's completion; don't show it again. */
    fun onSecurityFactorCelebrated(factorId: String) = container.securityMilestones.markCelebrated(factorId)

    /** Whether 2FA codes can come from this device, so dialogs needn't ask for one. */
    private val codeOnDevice get() = twoFactorManager.state.value is TwoFactorState.Active

    private val requireAppOn get() = account.user.value?.requireAppApproval == true

    private val approvals get() = container.approvals

    private fun showApprovalWaiting() = messages.show(R.string.approval_waiting)

    init {
        viewModelScope.launch { runCatching { account.refreshProfile() } }
    }

    // --- toggles ---

    fun setTwoFactorAuthentication(enabled: Boolean) {
        when {
            enabled -> enableTwoFactor()
            // auth-v2 refuses it (409): the 2FA code is the way back in if the phone is lost.
            requireAppOn -> messages.show(R.string.require_app_blocks_2fa_off)
            else -> openDialog(SettingsDialogKind.DisableTwoFactor)
        }
    }

    /** On: asks for the password (and a code if needed) first. Off: approved by the approver, usually this device. */
    fun setRequireSecurityApp(enabled: Boolean) {
        if (switchingRequireApp.value != null) return
        when {
            enabled && !uiState.value.data.profile.twoFactorEnabled -> messages.show(R.string.require_app_needs_2fa)
            enabled -> openDialog(SettingsDialogKind.EnableSecurityApp)
            else -> {
                switchingRequireApp.value = false
                viewModelScope.launch {
                    runCatching { container.approvals.disable(onWaiting = ::showApprovalWaiting) }
                        .onSuccess { messages.show(R.string.require_app_off) }
                        .onFailure(messages::show)
                    switchingRequireApp.value = null
                }
            }
        }
    }
    /** The Passkeys row: lists them (names and dates) with a button to add one. */
    fun managePasskeys() {
        dialog.value = SettingsDialog(SettingsDialogKind.Passkeys, isBusy = true)
        viewModelScope.launch {
            val list = runCatching { container.api.passkeys() }.getOrNull()
            dialog.update { current ->
                if (current?.kind != SettingsDialogKind.Passkeys) current else current.copy(isBusy = false, hint = list?.let(::describePasskeys))
            }
        }
    }

    private fun describePasskeys(list: List<PasskeyInfo>): String? {
        if (list.isEmpty()) return null
        val date = java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
            .withZone(java.time.ZoneId.systemDefault())
        val unnamed = application.getString(R.string.passkey_default_name)
        return list.joinToString("\n") { pk ->
            val added = pk.createdAt?.let { application.getString(R.string.passkey_added_on, date.format(it)) }
            listOfNotNull(pk.name.ifBlank { unnamed }, added).joinToString(" · ")
        }
    }

    /** Makes a passkey on this phone for the account; "confirm it's you" comes first. */
    private fun addPasskey() {
        dialog.update { it?.copy(isBusy = true, error = null) }
        viewModelScope.launch {
            runCatching {
                val options = container.api.passkeyRegisterStart()
                val credential = container.passkeys.create(options)
                container.api.passkeyRegisterFinish(credential)
                account.refreshProfile()
            }.onSuccess {
                dialog.value = null
                messages.show(R.string.passkey_added)
            }.onFailure { error ->
                when {
                    error is PasskeyCancelledException || error is VerificationCancelledException -> dialog.update { it?.copy(isBusy = false) }
                    error is ApiException && error.code == "passkey_exists" -> fail(UserMessage(resId = R.string.passkey_exists))
                    error is ApiException && error.code == "passkey_limit" -> fail(UserMessage(resId = R.string.passkey_limit))
                    error is ApiException && error.code.startsWith("passkey") -> fail(UserMessage(resId = R.string.passkey_add_failed))
                    else -> fail(error.toUserMessage())
                }
            }
        }
    }

    /** "Use this phone for approvals": phone approval is on, but its key is on another phone (or was lost). */
    fun useThisPhoneForApprovals() {
        if (!uiState.value.data.profile.twoFactorEnabled) messages.show(R.string.require_app_needs_2fa) else openDialog(SettingsDialogKind.ReplaceSecurityApp)
    }

    // --- dialogs ---

    fun openDialog(kind: SettingsDialogKind) {
        // A code field only when the account needs one and this device can't supply it.
        val askForCode = uiState.value.data.profile.twoFactorEnabled && !codeOnDevice
        val values = when (kind) {
            SettingsDialogKind.EditUsername -> listOf(uiState.value.data.profile.name, "")
            SettingsDialogKind.DisableTwoFactor, SettingsDialogKind.EnableSecurityApp, SettingsDialogKind.ReplaceSecurityApp -> if (askForCode) listOf("", "") else listOf("")
            // With Require Security App on, the approval replaces the code.
            SettingsDialogKind.DeleteAccount -> if (askForCode && !requireAppOn) listOf("", "") else listOf("")
            SettingsDialogKind.ChangePassword -> listOf("", "", "")
            SettingsDialogKind.AddEmail, SettingsDialogKind.ConfirmEmail -> listOf("")
            else -> emptyList()
        }
        dialog.value = SettingsDialog(kind, values)
    }

    /** "Configure 2FA" in the profile menu: set it up when off, turn it off (same checks as the toggle) when on. */
    fun configureTwoFactor() {
        if (uiState.value.data.toggles.twoFactorAuthentication) setTwoFactorAuthentication(false) else openDialog(SettingsDialogKind.ConfigureTwoFactor)
    }

    /** The Email row: add one, or change it (the dialog also offers to remove it). */
    fun manageEmail() = openDialog(SettingsDialogKind.AddEmail)

    /** A dialog's second button: "Remove email" in the email dialog. */
    fun secondaryDialogAction() {
        val current = dialog.value ?: return
        if (current.isBusy) return
        when (current.kind) {
            SettingsDialogKind.AddEmail -> openDialog(SettingsDialogKind.RemoveEmail)
            SettingsDialogKind.ConfirmEmail -> openDialog(SettingsDialogKind.AddEmail)
            // Removing goes through the website, which lists each passkey with its own button.
            SettingsDialogKind.Passkeys -> {
                dialog.value = null
                val page = android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse("${BuildConfig.CNS_ACCOUNTS_WEB_URL}/dashboard/security#passkeys"))
                runCatching { application.startActivity(page.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            else -> Unit
        }
    }

    fun updateField(index: Int, value: String) = dialog.update { current ->
        current?.copy(values = current.values.toMutableList().also { if (index in it.indices) it[index] = value }, error = null)
    }

    fun dismissDialog() = dialog.update { if (it?.isBusy == true) it else null }

    fun confirmDialog() {
        val current = dialog.value ?: return
        if (current.isBusy) return
        val values = current.values.map { it.trim() }
        when (current.kind) {
            SettingsDialogKind.EditUsername -> requireFilled(values) {
                run(R.string.username_changed) {
                    approvals.gated(::showApprovalWaiting) { approvalId ->
                        account.changeUsername(password = current.values[1], newUsername = values[0], approvalId = approvalId)
                    }
                }
            }
            SettingsDialogKind.ChangePassword -> requireFilled(current.values) {
                if (current.values[1] != current.values[2]) {
                    fail(UserMessage(resId = R.string.passwords_dont_match))
                } else {
                    run(R.string.password_changed) {
                        approvals.gated(::showApprovalWaiting) { approvalId -> account.changePassword(current.values[0], current.values[1], approvalId) }
                    }
                }
            }
            SettingsDialogKind.RemoveAvatar -> run(R.string.avatar_removed) { account.deleteAvatar() }
            SettingsDialogKind.ConfigureTwoFactor -> run(R.string.two_factor_on) { twoFactorManager.enable() }
            SettingsDialogKind.DisableTwoFactor -> requireFilled(values) {
                run(R.string.two_factor_off) { twoFactorManager.disable(password = current.values[0], code = values.getOrElse(1) { "" }) }
            }
            SettingsDialogKind.DeleteAccount -> requireFilled(values) {
                run(successMessage = null) {
                    val code = values.getOrNull(1) ?: twoFactorManager.currentCode().orEmpty()
                    approvals.gated(::showApprovalWaiting) { approvalId -> account.deleteAccount(current.values[0], code, approvalId) }
                }
            }
            SettingsDialogKind.EnableSecurityApp -> requireFilled(values) {
                switchingRequireApp.value = true
                run(R.string.require_app_on, onDone = { switchingRequireApp.value = null }) {
                    approvals.enable(password = current.values[0], code = values.getOrNull(1) ?: twoFactorManager.currentCode().orEmpty())
                }
            }
            SettingsDialogKind.Passkeys -> addPasskey()
            SettingsDialogKind.ReplaceSecurityApp -> requireFilled(values) {
                switchingRequireApp.value = true
                run(R.string.require_app_moved, onDone = { switchingRequireApp.value = null }) {
                    approvals.enable(password = current.values[0], code = values.getOrNull(1) ?: twoFactorManager.currentCode().orEmpty(), replace = true)
                }
            }
            // "Confirm it's you" comes up on its own when the change needs it.
            SettingsDialogKind.AddEmail -> requireFilled(values) {
                dialog.update { it?.copy(isBusy = true, error = null) }
                viewModelScope.launch {
                    runCatching { container.api.startEmailChange(values[0], java.util.Locale.getDefault().toLanguageTag()) }
                        .onSuccess { hint -> dialog.value = SettingsDialog(SettingsDialogKind.ConfirmEmail, listOf(""), hint = hint ?: values[0]) }
                        .onFailure { fail(it.toUserMessage()) }
                }
            }
            SettingsDialogKind.ConfirmEmail -> requireFilled(values) {
                run(R.string.email_saved) {
                    container.api.confirmEmailChange(values[0])
                    account.refreshProfile()
                }
            }
            SettingsDialogKind.RemoveEmail -> run(R.string.email_removed) {
                container.api.removeEmail()
                account.refreshProfile()
            }
            // The "Choose Photo" button launches the system photo picker from the screen; the
            // result comes back through uploadAvatar().
            SettingsDialogKind.ChangeAvatar -> Unit
        }
    }

    // --- 2FA ---

    /** The toggle: turn 2FA on right away, with this app as the authenticator. */
    private fun enableTwoFactor() {
        if (enablingTwoFactor.value) return
        enablingTwoFactor.value = true
        viewModelScope.launch {
            runCatching { twoFactorManager.enable() }
                .onSuccess { messages.show(R.string.two_factor_on) }
                .onFailure(messages::show)
            enablingTwoFactor.value = false
        }
    }

    // --- avatar ---

    fun uploadAvatar(uri: Uri) {
        dialog.update { it?.copy(isBusy = true, error = null) ?: SettingsDialog(SettingsDialogKind.ChangeAvatar, isBusy = true) }
        viewModelScope.launch {
            val jpeg = runCatching { withContext(Dispatchers.IO) { encodeAvatar(uri) } }.getOrNull()
            if (jpeg == null) {
                fail(UserMessage(resId = R.string.avatar_invalid))
                return@launch
            }
            runCatching { account.uploadAvatar(jpeg, "image/jpeg") }
                .onSuccess {
                    dialog.value = null
                    messages.show(R.string.avatar_updated)
                }
                .onFailure { fail(it.toUserMessage()) }
        }
    }

    /**
     * Re-encodes the picked photo as a JPEG of at most [MaxAvatarEdge]px: auth-v2 accepts only
     * JPEG/PNG/WebP up to 5 MB, and phone photos are often HEIC and far larger than that.
     */
    private fun encodeAvatar(uri: Uri): ByteArray {
        val source = ImageDecoder.createSource(application.contentResolver, uri)
        val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > MaxAvatarEdge) {
                val scale = MaxAvatarEdge.toFloat() / longest
                decoder.setTargetSize((info.size.width * scale).toInt(), (info.size.height * scale).toInt())
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            out.toByteArray()
        }
    }

    // --- plumbing ---

    private inline fun requireFilled(values: List<String>, action: () -> Unit) {
        if (values.any { it.isBlank() }) fail(UserMessage(resId = R.string.fill_all_fields)) else action()
    }

    /** Runs a dialog's request with the busy spinner; closes on success, shows the error inline on failure. */
    private fun run(successMessage: Int?, onDone: () -> Unit = {}, request: suspend () -> Unit) {
        dialog.update { it?.copy(isBusy = true, error = null) }
        viewModelScope.launch {
            runCatching { request() }
                .onSuccess {
                    dialog.value = null
                    successMessage?.let(messages::show)
                }
                .onFailure { fail(it.toUserMessage()) }
            onDone()
        }
    }

    private fun fail(message: UserMessage) = dialog.update { it?.copy(isBusy = false, error = message) }

    private companion object {
        const val MaxAvatarEdge = 1024
    }
}
