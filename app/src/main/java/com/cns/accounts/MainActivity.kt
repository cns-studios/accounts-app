package com.cns.accounts

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import com.cns.accounts.data.AppLanguage
import com.cns.accounts.data.push.Notifier
import com.cns.accounts.navigation.AppRoot
import com.cns.accounts.ui.lock.Biometrics
import com.cns.accounts.ui.theme.CNSAccountsTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

// A FragmentActivity (not just ComponentActivity) because androidx.biometric's prompt needs one.
class MainActivity : FragmentActivity() {
    private val container get() = (application as CnsApplication).container

    // The app's own language setting (see AppLanguage); changing it recreates this activity.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // The approver key signs only after this prompt (Require Security App, see data/approvals).
        val prompt: suspend () -> Boolean = {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine { cont ->
                    Biometrics.authenticate(
                        this@MainActivity,
                        getString(R.string.approval_prompt_title),
                        getString(R.string.biometric_prompt_subtitle),
                        unlocksKey = true,
                        onSuccess = { if (cont.isActive) cont.resume(true) },
                        onFailure = { if (cont.isActive) cont.resume(false) },
                    )
                }
            }
        }
        container.verification.prompt = prompt
        container.passkeys.activity = this
        verificationPrompt = prompt
        // Recreated (a language change): the link was already taken.
        if (savedInstanceState == null) openLink(intent)
        setContent {
            CNSAccountsTheme {
                AppRoot(container)
            }
        }
    }

    private var verificationPrompt: (suspend () -> Boolean)? = null

    // singleTask: a link opened while the app runs arrives here.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openLink(intent)
    }

    /** A login QR code the camera app (or the accounts site) opened here; Home shows it. */
    private fun openLink(intent: Intent?) {
        // An approval request for another account signed in here: open that account.
        val account = intent?.getLongExtra(Notifier.AccountExtra, 0L) ?: 0L
        if (account != 0L && container.session.accounts.value.any { it.userId == account }) {
            intent?.removeExtra(Notifier.AccountExtra)
            container.session.switchTo(account)
        }
        if (intent?.action != Intent.ACTION_VIEW) return
        val link = intent.dataString ?: return
        if (!container.qrLogins.offer(link)) container.messages.show(R.string.qr_login_not_ours)
    }

    override fun onStart() {
        super.onStart()
        container.appLock.onForeground(SystemClock.elapsedRealtime())
        container.onForeground()
    }

    override fun onDestroy() {
        if (container.verification.prompt === verificationPrompt) container.verification.prompt = null
        if (container.passkeys.activity === this) container.passkeys.activity = null
        super.onDestroy()
    }

    override fun onStop() {
        super.onStop()
        container.appLock.onBackground(SystemClock.elapsedRealtime())
    }
}
