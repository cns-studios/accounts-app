package com.cns.accounts.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cns.accounts.R
import com.cns.accounts.data.approvals.VerifyController
import com.cns.accounts.data.approvals.VerifyUiState

/**
 * "Confirm it's you" over whatever screen asked for an account change (see [VerifyController]).
 * One way at a time: the password, a code by email (first the address, then the code), a code
 * from the authenticator app, or approving on the phone. "Use another way" moves to the next
 * one the account has.
 */
@Composable
fun VerifyDialogHost(controller: VerifyController) {
    val state by controller.state.collectAsStateWithLifecycle()
    val current = state ?: return
    VerifyDialog(
        state = current,
        onValueChange = controller::setValue,
        onSubmit = controller::submit,
        onSwitch = controller::switchWay,
        onCancel = controller::cancel,
    )
}

@Composable
fun VerifyDialog(
    state: VerifyUiState,
    onValueChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onSwitch: () -> Unit,
    onCancel: () -> Unit,
) {
    val context = LocalContext.current
    val hint = state.emailHint.orEmpty()
    val (subtitle, field) = when {
        state.factor == "password" -> stringResource(R.string.verify_password_text) to DialogField(stringResource(R.string.password_placeholder), state.value, FieldKind.Password)
        state.factor == "email" && state.codeSentTo == null ->
            stringResource(R.string.verify_email_text, hint) to DialogField(stringResource(R.string.email_placeholder), state.value, FieldKind.Email)
        state.factor == "email" -> stringResource(R.string.verify_email_code_text, state.codeSentTo.orEmpty()) to DialogField(stringResource(R.string.code_placeholder), state.value, FieldKind.Code)
        state.factor == "totp" -> stringResource(R.string.verify_totp_text) to DialogField(stringResource(R.string.code_placeholder), state.value, FieldKind.Code)
        state.factor == "passkey" -> stringResource(R.string.verify_passkey_text) to null
        else -> stringResource(if (state.waitingForPhone) R.string.verify_app_waiting else R.string.verify_app_text) to null
    }
    val primary = when {
        state.factor == "email" && state.codeSentTo == null -> stringResource(R.string.verify_send_code)
        state.factor == "app" -> stringResource(R.string.verify_approve)
        state.factor == "passkey" -> stringResource(R.string.verify_use_passkey)
        else -> stringResource(R.string.verify_confirm)
    }
    ActionDialog(
        title = stringResource(R.string.verify_title),
        subtitle = subtitle,
        note = if (state.doneCount > 0) stringResource(R.string.verify_one_more) else null,
        primaryButtonLabel = primary,
        onDismissRequest = onCancel,
        onPrimaryAction = onSubmit,
        fields = listOfNotNull(field),
        onFieldChange = { _, value -> onValueChange(value) },
        errorText = state.error?.resolve(context),
        isBusy = state.busy && !state.waitingForPhone,
        showProgress = state.waitingForPhone,
        secondaryButtonLabel = if (state.canSwitch && !state.busy) stringResource(R.string.verify_other_way) else null,
        onSecondaryAction = onSwitch,
    )
}
