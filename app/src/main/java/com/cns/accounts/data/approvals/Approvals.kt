package com.cns.accounts.data.approvals

import android.os.Build
import android.util.Base64
import com.cns.accounts.data.AccountRepository
import com.cns.accounts.data.AppPreferences
import com.cns.accounts.data.api.AccountUser
import com.cns.accounts.data.api.ApiException
import com.cns.accounts.data.api.ApprovalChallenge
import com.cns.accounts.data.api.ApprovalPoll
import com.cns.accounts.data.api.CnsApi
import com.cns.accounts.data.api.PendingApproval
import com.cns.accounts.data.push.Notifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Require Security App on this device (auth-v2 `docs/APPROVALS.md`): turning it on makes this
 * phone the account's approver, after which sign-ins and sensitive changes anywhere wait for a
 * decision signed here. This class lists the requests waiting for that decision (the Home
 * request card), signs them, approves the app's own sign-in and account changes, and turns the
 * requirement on and off.
 */
class Approvals(
    private val api: CnsApi,
    private val account: AccountRepository,
    private val keys: ApproverKeys,
    private val verification: UserVerification,
    private val preferences: AppPreferences,
    private val notifier: Notifier,
    private val scope: CoroutineScope,
) {
    private val keyChanges = MutableStateFlow(0)
    private val _pending = MutableStateFlow<List<PendingApproval>>(emptyList())
    private val _approverElsewhere = MutableStateFlow<String?>(null)
    private var expiryJob: Job? = null

    // The account the waiting requests belong to: switching accounts must not show (or let the
    // person answer) a request of the one before.
    @Volatile private var pendingOwner: Long? = null

    // Requests this device raised and decides itself (gated): never a card or a notification.
    private val decidedHere: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // Gated calls of this device in flight. The request one raises can be pushed before the
    // response names it, so meanwhile new requests are held back (no card, no notification);
    // anything held back is shown once the calls are done.
    private val ownRequestsInFlight = AtomicInteger(0)
    @Volatile private var heldBack = false

    /** Requests waiting for this device, oldest first. */
    val pending: StateFlow<List<PendingApproval>> = _pending.asStateFlow()

    /**
     * The approver's device name when Require Security App is on but another device (or an
     * earlier install of this app) holds the key: requests go there, not to this app.
     */
    val approverElsewhere: StateFlow<String?> = _approverElsewhere.asStateFlow()

    /** Whether this device is the signed-in account's approver. */
    val isApprover: StateFlow<Boolean> = combine(account.user, keyChanges) { user, _ -> isApproverFor(user) }
        .stateIn(scope, SharingStarted.Eagerly, isApproverFor(account.user.value))

    init {
        scope.launch { account.user.collect(::reconcile) }
    }

    /** Reloads the waiting requests; also notices when this device stopped being the approver. */
    suspend fun refresh() {
        val user = account.user.value
        val since = System.currentTimeMillis()
        if (user == null || !isApproverFor(user)) {
            _pending.value = emptyList()
            notifier.dismissApprovalsExcept(emptySet(), since)
            _approverElsewhere.value = if (user?.requireAppApproval == true && !keys.has(user.id)) {
                runCatching { api.approverFor(user.id).deviceName.orEmpty() }.getOrNull()
            } else {
                null
            }
            if (user != null && keys.has(user.id)) checkKeyStillWanted(user.id)
            return
        }
        _approverElsewhere.value = null
        if (!checkKeyStillWanted(user.id)) return
        val pending = api.pendingApprovals()
        // Answered after the app switched accounts: they are the other account's requests.
        if (account.user.value?.id != user.id) return
        pendingOwner = user.id
        setPending(pending)
        // Decided on the web or another way, withdrawn, or expired: its notification goes too.
        notifier.dismissApprovalsExcept(pending.mapTo(HashSet()) { it.id }, since)
    }

    /**
     * Asks the server whether [userId]'s approval phone is still this one, as that account, and
     * forgets the local key only on a clear answer for that same account: turned off, or another
     * phone. A failed call, an answer for another account, an older server that doesn't say whose
     * the answer is, and phone approval switched off on the server all keep the key. Before this,
     * a stale profile or a server error deleted keys, and the phone stopped being the approver.
     * Returns whether the key is still in use.
     */
    private suspend fun checkKeyStillWanted(userId: Long): Boolean {
        val server = try {
            api.approverFor(userId)
        } catch (e: Exception) {
            return keys.has(userId)
        }
        if (server.userId != userId || !server.available) return keys.has(userId)
        val gone = !server.enabled || server.deviceId != keys.deviceId(userId)
        if (gone) forget(userId)
        return !gone
    }

    /**
     * Whether a pushed request [id] is one for this device to show: this phone holds the key of
     * the account it is for ([userId], from the push; the open account when an older server
     * doesn't say), and didn't raise it itself.
     */
    fun shouldNotify(id: String, userId: Long? = null): Boolean {
        val approver = if (userId != null) keys.has(userId) else isApprover.value
        if (!approver || id in decidedHere) return false
        if (ownRequestsInFlight.get() > 0) {
            heldBack = true
            return false
        }
        return true
    }

    /** Allow or Deny on the request card. */
    suspend fun respond(request: PendingApproval, approve: Boolean) {
        val user = account.user.value ?: return
        try {
            decide(user.id, request.id, request.action, request.nonce, request.expiresAtUnix, approve)
        } catch (e: ApiException) {
            // 409: expired or already decided, so it's gone too. Other failures keep the card.
            if (e.status == 409 || e.status == 404) drop(request.id)
            throw e
        }
        drop(request.id)
    }

    private fun drop(id: String) {
        setPending(_pending.value.filterNot { it.id == id })
        notifier.cancel(id)
    }

    /**
     * Runs an account change that Require Security App may hold back: [action] is tried without
     * an approval; if auth-v2 asks for one, this device approves it itself when it is the
     * approver (after the user check), or else waits for the approver; then [action] runs again
     * with the approval. [onWaiting] is called when the decision has to come from another device.
     */
    suspend fun <T> gated(onWaiting: () -> Unit = {}, action: suspend (approvalId: String?) -> T): T {
        val challenge = raisingOwnRequest {
            val challenge = try {
                return action(null)
            } catch (e: ApiException) {
                e.approval?.takeIf { e.code == "approval_required" } ?: throw e
            }
            // Ours, decided right here: never a card or a notification, even if its push is late.
            account.user.value?.let { if (keys.has(it.id)) decidedHere += challenge.id }
            challenge
        }
        approveOrAwait(challenge, onWaiting)
        return action(challenge.id)
    }

    private inline fun <R> raisingOwnRequest(block: () -> R): R {
        ownRequestsInFlight.incrementAndGet()
        try {
            return block()
        } finally {
            if (ownRequestsInFlight.decrementAndGet() == 0 && heldBack) {
                heldBack = false
                scope.launch {
                    runCatching { refresh() }
                    _pending.value.filter { shouldNotify(it.id) }.forEach { notifier.approvalRequest(it.id) }
                }
            }
        }
    }

    /**
     * Gets [challenge] (an action of the signed-in account) approved: by this device itself when it
     * is the approver, otherwise by waiting for the approver ([onWaiting] first). Returns the poll
     * result, which for a single sign-on carries the code.
     */
    suspend fun approveOrAwait(challenge: ApprovalChallenge, onWaiting: () -> Unit = {}): ApprovalPoll {
        val user = account.user.value
        if (user != null && keys.has(user.id)) {
            // The user is right here asking for it: approve in place, no card or notification.
            decidedHere += challenge.id
            try {
                decide(user.id, challenge.id, challenge.action, challenge.nonce, challenge.expiresAtUnix, approve = true)
            } finally {
                drop(challenge.id)
            }
        } else {
            onWaiting()
        }
        return awaitDecision(challenge)
    }

    /** The account id this device can approve a sign-in of [username] for, if it holds that key. */
    fun approverFor(username: String): Long? = keys.userIdFor(username.trim())

    /** Approves this app's own sign-in for [userId] (no session yet: the signature is enough). */
    suspend fun approveOwnSignIn(userId: Long, challenge: ApprovalChallenge) =
        decide(userId, challenge.id, challenge.action, challenge.nonce, challenge.expiresAtUnix, approve = true)

    /** Polls [challenge] until it is decided: returns on approval, throws on deny or expiry. */
    suspend fun awaitDecision(challenge: ApprovalChallenge): ApprovalPoll {
        while (true) {
            when (val result = api.pollApproval(challenge, wait = true)) {
                ApprovalPoll.Pending -> if (System.currentTimeMillis() / 1000 > challenge.expiresAtUnix) throw ApprovalExpiredException()
                ApprovalPoll.Approved, is ApprovalPoll.Completed -> return result
                ApprovalPoll.Denied -> throw ApprovalDeniedException()
                ApprovalPoll.Gone -> throw ApprovalExpiredException()
            }
        }
    }

    /**
     * Turns Require Security App on with this device as the approver. auth-v2 wants the password
     * and a current 2FA code (2FA must be on: it is the way back in if this phone is lost).
     */
    suspend fun enable(password: String, code: String, replace: Boolean = false) {
        val user = account.user.value ?: account.refreshProfile()
        val challenge = api.approverChallenge()
        // Bound to the screen lock when the app lock is on, so a decision needs the owner too.
        val userAuth = preferences.biometricUnlock.value
        val key = withContext(Dispatchers.Default) { keys.create(user.id, Base64.decode(challenge, Base64.NO_WRAP), userAuth) }
        try {
            if (userAuth) confirmUser()
            val signature = withContext(Dispatchers.Default) { keys.sign(user.id, enrollMessage(user.id, challenge)) }
            val info = api.enableApprover(key.publicKey, key.attestation, deviceName(), password, code, signature, replace)
            keys.saveEnrollment(user.id, user.username, info.deviceId.orEmpty())
        } catch (e: Throwable) {
            keys.remove(user.id)
            throw e
        }
        keyChanges.update { it + 1 }
        _approverElsewhere.value = null
        runCatching { account.refreshProfile() }
        onEnrolled(user.id)
    }

    /** Called after this phone became [userId]'s approval phone (the push token is sent then). */
    @Volatile var onEnrolled: (Long) -> Unit = {}

    /** Turns it off; the server wants that approved too, which this device does itself. */
    suspend fun disable(onWaiting: () -> Unit = {}) {
        val user = account.user.value ?: return
        gated(onWaiting) { approvalId -> api.disableApprover(approvalId) }
        forget(user.id)
        runCatching { account.refreshProfile() }
    }

    private suspend fun decide(userId: Long, id: String, action: String, nonce: String, expiresAtUnix: Long, approve: Boolean) {
        // The key may demand it; the app lock setting asks for it either way.
        if (keys.requiresUserAuth(userId) || preferences.biometricUnlock.value) confirmUser()
        val message = approvalMessage(id, userId, action, nonce, approve, expiresAtUnix)
        val signature = withContext(Dispatchers.Default) { keys.sign(userId, message) }
        api.decideApproval(id, approve, signature)
    }

    private suspend fun confirmUser() {
        if (!verification.confirm()) throw ApprovalCancelledException()
    }

    private fun setPending(list: List<PendingApproval>) {
        val now = System.currentTimeMillis() / 1000
        val shown = _pending.value.mapTo(HashSet()) { it.id }
        val live = list.filter { it.expiresAtUnix > now && it.id !in decidedHere }
            .filter { request ->
                // A new request while this device raises its own may be that one: wait and see.
                (ownRequestsInFlight.get() == 0 || request.id in shown).also { if (!it) heldBack = true }
            }
            .sortedBy { it.expiresAtUnix }
        _pending.value = live
        // Drop each card when its request expires.
        expiryJob?.cancel()
        val next = live.firstOrNull() ?: return
        expiryJob = scope.launch {
            delay((next.expiresAtUnix - now).coerceAtLeast(1) * 1000)
            setPending(_pending.value)
        }
    }

    private fun forget(userId: Long) {
        keys.remove(userId)
        keyChanges.update { it + 1 }
        setPending(emptyList())
        notifier.dismissApprovalsExcept(emptySet(), since = Long.MAX_VALUE)
    }

    /** Keeps the local key in step with the account: renamed, or retired once it was turned off. */
    private fun reconcile(user: AccountUser?) {
        if (user == null) {
            pendingOwner = null
            _approverElsewhere.value = null
            return setPending(emptyList())
        }
        if (pendingOwner != user.id) {
            pendingOwner = user.id
            _approverElsewhere.value = null
            setPending(emptyList())
        }
        if (!keys.has(user.id)) return
        keys.rename(user.id, user.username)
        // A cached profile is no proof that phone approval was turned off (sign-in answers used
        // to say "off" for everyone): only the server's own answer can retire the key.
        if (!user.requireAppApproval) scope.launch { checkKeyStillWanted(user.id); keyChanges.update { it + 1 } }
    }

    /** Whether this phone holds [userId]'s approval key. */
    fun hasKey(userId: Long): Boolean = keys.has(userId)

    private fun isApproverFor(user: AccountUser?): Boolean = user != null && user.requireAppApproval && keys.has(user.id)

    private fun deviceName(): String {
        val model = if (Build.MODEL.startsWith(Build.MANUFACTURER, ignoreCase = true)) Build.MODEL else "${Build.MANUFACTURER} ${Build.MODEL}"
        return model.replaceFirstChar { it.uppercase() }
    }

}

/**
 * Asks whoever holds the phone to prove it's the owner (strong biometric or the screen lock)
 * before the approver key signs. [MainActivity][com.cns.accounts.MainActivity] provides the
 * prompt while it exists; without it nothing can be confirmed.
 */
class UserVerification {
    @Volatile
    var prompt: (suspend () -> Boolean)? = null

    suspend fun confirm(): Boolean = prompt?.invoke() ?: false
}

class ApprovalDeniedException : Exception("The request was denied in the CNS Accounts app")
class ApprovalExpiredException : Exception("The request expired before it was approved")
class ApprovalCancelledException : Exception("Not confirmed")
