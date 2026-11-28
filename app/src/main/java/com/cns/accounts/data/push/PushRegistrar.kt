package com.cns.accounts.data.push

import android.content.Context
import android.util.Log
import com.cns.accounts.BuildConfig
import com.cns.accounts.data.AppPreferences
import com.cns.accounts.data.api.CnsApi
import com.cns.accounts.data.session.AuthState
import com.cns.accounts.data.session.SessionManager
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A data push from auth-v2: ids only; the details are loaded over the API. */
data class PushEvent(val data: Map<String, String>) {
    val type: String get() = data["type"].orEmpty()
}

/**
 * Keeps auth-v2 told where to push the active account's session (`PUT /api/me/push`): auth
 * keeps one account per device token, so with several accounts signed in only the one the app
 * shows gets pushes, and switching registers the device for the new one. Push is Firebase Cloud
 * Messaging, set up from build properties instead of google-services.json (see
 * app/build.gradle.kts); a build without them simply has no push. Account-event pushes follow
 * the Notifications setting; sign-in approval pushes always come.
 */
class PushRegistrar(
    private val context: Context,
    private val api: CnsApi,
    private val session: SessionManager,
    private val preferences: AppPreferences,
    private val scope: CoroutineScope,
) {
    /** The signed-in accounts this phone is the approval phone of; set by the app container. */
    @Volatile var approverAccounts: () -> List<Long> = { emptyList() }

    // What was last told to auth, so a start of the app (often in the background, for a push)
    // does not spend a refresh token just to say the same again.
    private val synced = context.getSharedPreferences("cns_push_sync", Context.MODE_PRIVATE)

    val isConfigured: Boolean = listOf(
        BuildConfig.FIREBASE_APP_ID, BuildConfig.FIREBASE_API_KEY, BuildConfig.FIREBASE_PROJECT_ID, BuildConfig.FIREBASE_SENDER_ID,
    ).all { it.isNotBlank() }

    private val _events = MutableSharedFlow<PushEvent>(extraBufferCapacity = 8)

    /** Pushes received while the app process runs, for screens that want to refresh. */
    val events: SharedFlow<PushEvent> = _events.asSharedFlow()

    fun start() {
        if (!isConfigured) {
            Log.w(Tag, "push not configured: no Firebase values at build time (app/google-services.json)")
            return
        }
        if (FirebaseApp.getApps(context).isEmpty()) {
            FirebaseApp.initializeApp(
                context,
                FirebaseOptions.Builder()
                    .setApplicationId(BuildConfig.FIREBASE_APP_ID)
                    .setApiKey(BuildConfig.FIREBASE_API_KEY)
                    .setProjectId(BuildConfig.FIREBASE_PROJECT_ID)
                    .setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID)
                    .build(),
            )
        }
        scope.launch {
            // Pushes go to the account in use: another one taking over registers this device for it.
            combine(session.authState, session.activeAccountId, preferences.notifications) { auth, id, events -> Triple(auth, id, events) }
                .distinctUntilChanged()
                .collect { (auth, _, _) -> if (auth == AuthState.SignedIn) sync() }
        }
    }

    fun onNewToken(token: String) {
        scope.launch { sync(token) }
    }

    fun onMessage(data: Map<String, String>) {
        Log.i(Tag, "push received: type=${data["type"]} event=${data["event"]}")
        _events.tryEmit(PushEvent(data))
    }

    private suspend fun sync(knownToken: String? = null) {
        if (session.authState.value != AuthState.SignedIn) return
        runCatching {
            val token = knownToken ?: currentToken()
            val approvers = approverAccounts().sorted()
            val state = listOf(token, session.activeAccountId.value, preferences.notifications.value, approvers).joinToString("|")
            val fresh = System.currentTimeMillis() - synced.getLong(SyncedAt, 0L) < ResyncMillis
            if (knownToken == null && fresh && synced.getString(SyncedState, null) == state) return
            api.registerPush(token, accountEvents = preferences.notifications.value)
            // Approval requests reach this phone for each account it approves for, whichever one is open.
            approvers.forEach { userId -> runCatching { api.setApproverPush(userId, token) } }
            synced.edit().putString(SyncedState, state).putLong(SyncedAt, System.currentTimeMillis()).apply()
            Log.i(Tag, "push registered with auth: token …${token.takeLast(8)}, account events ${preferences.notifications.value}, approves for ${approvers.size}")
        }.onFailure { Log.w(Tag, "push registration failed: ${it.message}") }
    }

    /** This phone just became [userId]'s approval phone: tell auth where its requests go. */
    fun syncApprover(userId: Long) {
        scope.launch { runCatching { api.setApproverPush(userId, currentToken()) } }
    }

    // firebase-messaging 26 deprecates registration tokens in favour of installation-ID messaging
    // (register()/onRegistered), which auth's FCM HTTP v1 sender doesn't target. Tokens stay the
    // default mode, so keep them until auth moves.
    @Suppress("DEPRECATION")
    private suspend fun currentToken(): String = suspendCancellableCoroutine { cont ->
        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { cont.resume(it) }
            .addOnFailureListener { cont.resumeWithException(it) }
    }

    private companion object {
        const val Tag = "CnsPush"
        const val SyncedState = "state"
        const val SyncedAt = "at"
        // Told again at least once a day, in case auth forgot (a token it could not reach).
        const val ResyncMillis = 24 * 60 * 60 * 1000L
    }
}
