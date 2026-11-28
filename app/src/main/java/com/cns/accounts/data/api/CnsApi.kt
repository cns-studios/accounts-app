package com.cns.accounts.data.api

import com.cns.accounts.data.session.DeviceTokens
import com.cns.accounts.data.session.SessionManager
import org.json.JSONObject

/**
 * The auth-v2 endpoints the app uses. Sign-in goes through the `/api/auth/mobile/...` variants,
 * which return the refresh token in the body instead of a cookie; everything else is the
 * bearer-authenticated `/api/me/...` self-service surface the web dashboard uses too.
 */
class CnsApi(
    private val transport: HttpTransport,
    private val session: SessionManager,
    private val deviceTokens: DeviceTokens,
    private val verification: VerificationPrompt = VerificationPrompt(),
) {
    // --- sign-in (no bearer) ---

    /**
     * Sign in with a code by email instead of the password: sends the code when [email] is the
     * account's ([email] may be blank when [identifier] is the address). Returns the sign-in token;
     * the answer is the same either way, a miss fails at [loginEmailVerify] like a wrong code.
     */
    suspend fun loginEmailStart(identifier: String, email: String, locale: String): LoginEmailStarted {
        val headers = buildMap { deviceTokens.forIdentifier(identifier)?.let { put("X-CNS-Device", it) } }
        val body = JSONObject().put("identifier", identifier).put("email", email).put("locale", locale)
        val json = call("POST", "/api/auth/mobile/login/email/start", body, headers)
        return LoginEmailStarted(json.optString("login_token"), json.optString("hint"))
    }

    /** [identifier]: a username or an email. */
    suspend fun login(identifier: String, password: String): LoginResult {
        val body = JSONObject().put("username", identifier).put("password", password)
        val headers = buildMap {
            // The app can show the email code step of a sign-in (see LoginResult.EmailCodeRequired).
            put("X-CNS-Capabilities", "email_code")
            deviceTokens.forIdentifier(identifier)?.let { put("X-CNS-Device", it) }
        }
        return signIn(call("POST", "/api/auth/mobile/login", body, headers), identifier)
    }

    suspend fun loginTwoFactor(loginToken: String, code: String): LoginResult {
        val body = JSONObject().put("login_token", loginToken).put("code", code)
        return signIn(call("POST", "/api/auth/mobile/login/2fa", body))
    }

    /** Sends the sign-in code to [email] if it is the account's; the answer is the same either way. */
    suspend fun loginEmailSend(loginToken: String, email: String, locale: String) {
        call("POST", "/api/auth/mobile/login/email", JSONObject().put("login_token", loginToken).put("email", email).put("locale", locale))
    }

    suspend fun loginEmailVerify(loginToken: String, code: String): LoginResult =
        signIn(call("POST", "/api/auth/mobile/login/email/verify", JSONObject().put("login_token", loginToken).put("code", code)))

    // --- passkeys ---

    /** A passkey sign-in challenge: its token and the `publicKey` options for Credential Manager. */
    suspend fun passkeyLoginStart(): PasskeyChallenge {
        val json = call("POST", "/api/auth/mobile/passkey/start", JSONObject())
        return PasskeyChallenge(json.optString("login_token"), json.getJSONObject("options").getJSONObject("publicKey"))
    }

    /** Finishes a passkey sign-in; what the account has on top (approval, a code) still follows. */
    suspend fun passkeyLoginFinish(loginToken: String, credential: JSONObject): LoginResult {
        val headers = buildMap {
            put("X-CNS-Capabilities", "email_code")
            deviceTokens.latest()?.let { put("X-CNS-Device", it) }
        }
        return signIn(call("POST", "/api/auth/mobile/passkey/finish", JSONObject().put("login_token", loginToken).put("credential", credential), headers))
    }

    suspend fun passkeys(): List<PasskeyInfo> {
        val list = authed("GET", "/api/me/passkeys").optJSONArray("passkeys") ?: return emptyList()
        return (0 until list.length()).map { PasskeyInfo.fromJson(list.getJSONObject(it)) }
    }

    /** The `publicKey` options to make a new passkey. Asks "confirm it's you" first. */
    suspend fun passkeyRegisterStart(): JSONObject =
        authed("POST", "/api/me/passkeys/register/start", JSONObject()).getJSONObject("options").getJSONObject("publicKey")

    suspend fun passkeyRegisterFinish(credential: JSONObject): PasskeyInfo =
        PasskeyInfo.fromJson(authed("POST", "/api/me/passkeys/register/finish", JSONObject().put("credential", credential)))

    /** Removes a passkey. Asks "confirm it's you" first. */
    suspend fun removePasskey(id: String) {
        authed("DELETE", "/api/me/passkeys/${encodePath(id)}", JSONObject())
    }

    /** A sign-in approved on the phone, finished by polling: keeps its device token like any other. */
    fun approvedSignIn(json: JSONObject, identifier: String?): LoginResult = signIn(json, identifier)

    /** Keeps the device token of a finished sign-in for the account (and the typed [identifier]). */
    private fun signIn(json: JSONObject, identifier: String? = null): LoginResult {
        val result = LoginResult.fromJson(json)
        if (result is LoginResult.SignedIn) {
            deviceTokens.remember(json.optStringOrNull("device_token"), result.user?.username, identifier)
        }
        return result
    }

    // --- getting back in without the password ---

    /** Sends a code if [email] belongs to the account; returns the request token either way. */
    suspend fun recoverEmailStart(identifier: String, email: String, locale: String): String =
        call("POST", "/api/auth/recover/email", JSONObject().put("identifier", identifier).put("email", email).put("locale", locale)).optString("token")

    /** Returns whether the account also needs its authenticator code. */
    suspend fun recoverEmailVerify(token: String, code: String): Boolean =
        call("POST", "/api/auth/recover/email/verify", JSONObject().put("token", token).put("code", code)).optBoolean("needs_authenticator")

    suspend fun recoverEmailReset(token: String, newPassword: String, authenticatorCode: String) {
        val body = JSONObject().put("token", token).put("new_password", newPassword).put("authenticator_code", authenticatorCode)
        call("POST", "/api/auth/recover/email/reset", body)
    }

    /** "Ask our team for help": a support ticket the team can check against the account. Returns its number. */
    suspend fun recoveryRequest(
        username: String,
        email: String,
        accountAge: String,
        lastSignIn: String,
        apps: String,
        message: String,
        locale: String,
        requestId: String,
    ): String {
        val body = JSONObject()
            .put("username", username)
            .put("email", email)
            .put("account_age", accountAge)
            .put("last_sign_in", lastSignIn)
            .put("apps", apps)
            .put("message", message)
            .put("locale", locale)
            .put("request_id", requestId)
        return call("POST", "/api/support/recovery-requests", body).optString("ticket_id")
    }

    /**
     * Redeems a recovery phrase: auth-v2 sets [newPassword], turns 2FA and Require Security App off
     * and signs out every session. The user signs in normally afterwards.
     */
    suspend fun recoverAccount(username: String, phrase: String, newPassword: String) {
        val body = JSONObject().put("username", username).put("phrase", phrase).put("new_password", newPassword)
        call("POST", "/api/auth/recover", body)
    }

    // --- account ---

    suspend fun me(): AccountUser = AccountUser.fromJson(authed("GET", "/api/me"))

    suspend fun activity(cursor: Long? = null): ActivityPage =
        ActivityPage.fromJson(authed("GET", "/api/me/activity" + (cursor?.let { "?cursor=$it" } ?: "")))

    suspend fun connectedApps(): List<ConnectedApp> = ConnectedApp.listFromJson(authed("GET", "/api/me/connected-apps"))

    suspend fun disconnectApp(clientId: String) {
        authed("POST", "/api/me/connected-apps/${encodePath(clientId)}/disconnect")
    }

    // [approvalId]: the approved request, when Require Security App made the first try wait for
    // one (ApiException "approval_required", see data/approvals).

    /** Returns the fresh token pair: auth-v2 revokes the current session when the username changes. */
    suspend fun changeUsername(password: String, newUsername: String, approvalId: String? = null): TokenPair {
        val body = JSONObject().put("password", password).put("new_username", newUsername).putOpt("approval_id", approvalId)
        val json = authed("POST", "/api/me/username", body)
        return TokenPair.fromJson(json.optJSONObject("tokens") ?: JSONObject())
    }

    suspend fun changePassword(currentPassword: String, newPassword: String, approvalId: String? = null) {
        val body = JSONObject().put("current_password", currentPassword).put("new_password", newPassword).putOpt("approval_id", approvalId)
        authed("POST", "/api/me/password", body)
    }

    suspend fun deleteAccount(password: String, code: String, approvalId: String? = null) {
        authed("POST", "/api/me/delete", JSONObject().put("password", password).put("code", code).putOpt("approval_id", approvalId))
    }

    /**
     * Confirms the newest version of the given legal documents (an accept for a material change,
     * an acknowledgement for a notice). Returns what is still open, null when nothing is.
     */
    suspend fun acceptLegal(documents: List<LegalDocument>): LegalState? {
        val list = org.json.JSONArray(documents.map { JSONObject().put("kind", it.kind).put("version", it.version) })
        return LegalState.fromJson(authed("POST", "/api/me/legal/accept", JSONObject().put("documents", list)).optJSONObject("legal"))
    }

    // --- recovery phrase (gated like the account changes above: password, plus the 2FA code or an approval) ---

    suspend fun setupRecoveryPhrase(password: String, code: String?, approvalId: String? = null): RecoveryPhraseDraft {
        val body = JSONObject().put("password", password).putOpt("code", code).putOpt("approval_id", approvalId)
        return RecoveryPhraseDraft.fromJson(authed("POST", "/api/me/recovery-phrase/setup", body))
    }

    /** [words]: the words at the draft's confirm positions, in that order. Returns when it was saved. */
    suspend fun confirmRecoveryPhrase(setupToken: String, words: List<String>): java.time.Instant? {
        val body = JSONObject().put("setup_token", setupToken).put("words", org.json.JSONArray(words))
        return authed("POST", "/api/me/recovery-phrase/confirm", body).optInstant("created_at")
    }

    suspend fun removeRecoveryPhrase(password: String, code: String?, approvalId: String? = null) {
        authed("POST", "/api/me/recovery-phrase/remove", JSONObject().put("password", password).putOpt("code", code).putOpt("approval_id", approvalId))
    }

    // --- 2FA ---

    suspend fun setupTwoFactor(): MfaSetup {
        val json = authed("POST", "/api/me/mfa/setup")
        return MfaSetup(secret = json.optString("secret"), otpauthUri = json.optString("otpauth_uri"))
    }

    /** Returns the server's time of the confirmation (falls back to the device clock). */
    suspend fun confirmTwoFactor(code: String): Long {
        val response = authedResponse("POST", "/api/me/mfa/confirm", RequestBody.Json(JSONObject().put("code", code)))
        return response.serverTimeMillis ?: System.currentTimeMillis()
    }

    suspend fun disableTwoFactor(password: String, code: String) {
        authed("POST", "/api/me/mfa/disable", JSONObject().put("password", password).put("code", code))
    }

    // --- push ---

    /** Binds this session to its FCM token; [accountEvents] false keeps only approval pushes. */
    suspend fun registerPush(token: String, accountEvents: Boolean) {
        authed("PUT", "/api/me/push", JSONObject().put("token", token).put("platform", "android").put("account_events", accountEvents))
    }

    // --- Require Security App (approvals) ---

    /**
     * Follows an approval this client started. [wait] long-polls (the server holds the request up
     * to 25s while it is pending). An approved sign-in is completed in this response, once.
     */
    suspend fun pollApproval(approval: ApprovalChallenge, wait: Boolean): ApprovalPoll {
        val body = JSONObject().put("poll_token", approval.pollToken).put("wait", wait)
        val response = transport.execute(
            "POST", "/api/auth/approvals/${encodePath(approval.id)}/poll", RequestBody.Json(body),
            timeoutMillis = if (wait) LongPollTimeoutMillis else HttpTransport.TimeoutMillis,
        )
        return when {
            response.status == 202 -> ApprovalPoll.Pending
            response.isSuccessful -> {
                val json = response.json()
                if (json.has("access_token") || json.has("code")) ApprovalPoll.Completed(json) else ApprovalPoll.Approved
            }
            response.status == 403 -> ApprovalPoll.Denied
            response.status == 404 || response.status == 410 -> ApprovalPoll.Gone
            else -> throw ApiException.from(response)
        }
    }

    /** The approver's signed decision. No session: the device signature is the authentication. */
    suspend fun decideApproval(id: String, approve: Boolean, signature: String) {
        val body = JSONObject().put("decision", if (approve) "approve" else "deny").put("signature", signature)
        call("POST", "/api/auth/approvals/${encodePath(id)}/decision", body)
    }

    suspend fun pendingApprovals(): List<PendingApproval> = PendingApproval.listFromJson(authed("GET", "/api/me/approvals"))

    suspend fun approver(): ApproverInfo = ApproverInfo.fromJson(authed("GET", "/api/me/approver"))

    /** The approval phone of [userId], asked as that account even when another one is open. */
    suspend fun approverFor(userId: Long): ApproverInfo = ApproverInfo.fromJson(authedAs(userId, "GET", "/api/me/approver").json())

    /** Tells [userId]'s approval phone (this one) where approval requests go, whichever account is open. */
    suspend fun setApproverPush(userId: Long, token: String) {
        authedAs(userId, "PUT", "/api/me/approver/push", RequestBody.Json(JSONObject().put("token", token)))
    }

    /** A single-use enrollment challenge (base64) for this session. */
    suspend fun approverChallenge(): String = authed("POST", "/api/me/approver/challenge").optString("challenge")

    suspend fun enableApprover(
        publicKey: String,
        attestation: List<String>,
        name: String,
        password: String,
        code: String,
        signature: String,
        replace: Boolean = false,
    ): ApproverInfo {
        val body = JSONObject()
            .put("public_key", publicKey)
            .put("attestation", org.json.JSONArray(attestation))
            .put("name", name)
            .put("password", password)
            .put("code", code)
            .put("signature", signature)
            .put("replace", replace)
        return ApproverInfo.fromJson(authed("POST", "/api/me/approver", body))
    }

    suspend fun disableApprover(approvalId: String? = null) {
        authed("DELETE", "/api/me/approver", JSONObject().putOpt("approval_id", approvalId))
    }

    // --- QR code login: this app logs a browser in ---

    suspend fun scanQrLogin(id: String, secret: String): QrLoginRequest =
        QrLoginRequest.fromJson(authed("POST", "/api/me/qr/${encodePath(id)}/scan", JSONObject().put("secret", secret)))

    /** [code]: the 2FA code when 2FA is on; [approvalId]: the approval with Require Security App (see Approvals.gated). */
    suspend fun confirmQrLogin(id: String, secret: String, code: String? = null, approvalId: String? = null) {
        val body = JSONObject().put("secret", secret).putOpt("code", code).putOpt("approval_id", approvalId)
        authed("POST", "/api/me/qr/${encodePath(id)}/confirm", body)
    }

    suspend fun cancelQrLogin(id: String, secret: String) {
        authed("POST", "/api/me/qr/${encodePath(id)}/cancel", JSONObject().put("secret", secret))
    }

    // --- signing this app in to another CNS app (Sendly) ---

    /**
     * Asks auth for an authorization code for [clientId] on this session (no browser: the
     * session is the sign-in). With Require Security App on, the answer is an approval first.
     */
    suspend fun authorizeClient(clientId: String, redirectUri: String, codeChallenge: String, state: String): ClientAuthorization {
        val body = JSONObject()
            .put("response_type", "code")
            .put("client_id", clientId)
            .put("redirect_uri", redirectUri)
            .put("code_challenge", codeChallenge)
            .put("code_challenge_method", "S256")
            .put("scope", "openid profile")
            .put("state", state)
        return ClientAuthorization.fromJson(authed("POST", "/api/auth/authorize", body))
    }

    suspend fun exchangeCode(code: String, codeVerifier: String, clientId: String, redirectUri: String, state: String): TokenPair {
        val body = JSONObject()
            .put("code", code)
            .put("code_verifier", codeVerifier)
            .put("client_id", clientId)
            .put("redirect_uri", redirectUri)
            .put("state", state)
        return TokenPair.fromJson(call("POST", "/api/auth/token", body))
    }

    suspend fun refreshClientToken(refreshToken: String, clientId: String): TokenPair =
        TokenPair.fromJson(call("POST", "/api/auth/token/refresh", JSONObject().put("refresh_token", refreshToken).put("client_id", clientId)))

    // --- avatar ---

    /** Returns the new avatar URL. */
    suspend fun uploadAvatar(bytes: ByteArray, contentType: String): String {
        val body = RequestBody.MultipartFile("avatar", "avatar.${contentType.substringAfter('/')}", contentType, bytes)
        return authed("POST", "/api/me/avatar", body).optString("avatar")
    }

    suspend fun deleteAvatar() {
        authed("DELETE", "/api/me/avatar")
    }

    // --- plumbing ---

    private suspend fun call(method: String, path: String, json: JSONObject? = null, headers: Map<String, String> = emptyMap()): JSONObject {
        val response = transport.execute(method, path, json?.let(RequestBody::Json), headers = headers)
        if (!response.isSuccessful) throw ApiException.from(response)
        return response.json()
    }

    private suspend fun authed(method: String, path: String, json: JSONObject) =
        authed(method, path, RequestBody.Json(json))

    private suspend fun authed(method: String, path: String, body: RequestBody? = null): JSONObject =
        authedResponse(method, path, body).json()

    /**
     * Bearer call with one transparent refresh-and-retry when the access token is rejected. An
     * account change that needs more proof (`verification_required`) goes to "confirm it's you"
     * and is sent again once that is done.
     */
    private suspend fun authedResponse(method: String, path: String, body: RequestBody? = null): HttpResponse {
        var request = body
        repeat(MaxVerifyRounds) {
            val response = authedOnce(method, path, request)
            if (response.isSuccessful) return response
            val error = ApiException.from(response)
            val status = error.verification
            if (error.code != "verification_required" || status == null) throw error
            if (!verification.confirm(status)) throw VerificationCancelledException()
            // What the first try brought along already counts; an authenticator code can't be used twice.
            request = (request as? RequestBody.Json)?.let { RequestBody.Json(JSONObject(it.json.toString()).apply { remove("code") }) } ?: request
        }
        return authedOnce(method, path, request).also { if (!it.isSuccessful) throw ApiException.from(it) }
    }

    /** A bearer call as [userId], with one refresh-and-retry; no "confirm it's you". */
    private suspend fun authedAs(userId: Long, method: String, path: String, body: RequestBody? = null): HttpResponse {
        var response = transport.execute(method, path, body, bearerToken = session.accessTokenFor(userId), headers = VerifyCapability)
        if (response.status == 401) {
            if (userId == session.activeAccountId.value) session.refresh(staleToken = null)
            response = transport.execute(method, path, body, bearerToken = session.accessTokenFor(userId), headers = VerifyCapability)
        }
        if (!response.isSuccessful) throw ApiException.from(response)
        return response
    }

    private suspend fun authedOnce(method: String, path: String, body: RequestBody?): HttpResponse {
        var token = session.accessToken()
        var response = transport.execute(method, path, body, bearerToken = token, headers = VerifyCapability)
        if (response.status == 401) {
            token = session.refresh(staleToken = token)
            response = transport.execute(method, path, body, bearerToken = token, headers = VerifyCapability)
        }
        return response
    }

    // --- confirm it's you ---

    /** One step: [factor] with [value] (password or code), or with [email] to get an email code, or with [approvalId]. */
    suspend fun verify(
        action: String,
        factor: String,
        value: String = "",
        email: String = "",
        approvalId: String? = null,
        locale: String = "",
        credential: JSONObject? = null,
    ): VerifyResult {
        val body = JSONObject().put("action", action).put("factor", factor).put("value", value).put("email", email)
            .putOpt("approval_id", approvalId).put("locale", locale).putOpt("credential", credential)
        return VerifyResult.fromJson(authedOnce("POST", "/api/me/verify", RequestBody.Json(body)).also { if (!it.isSuccessful) throw ApiException.from(it) }.json())
    }

    // --- email ---

    /** Sends a code to [email], the first address or a new one. Asks "confirm it's you" first when needed. */
    suspend fun startEmailChange(email: String, locale: String): String? =
        authed("POST", "/api/me/email", JSONObject().put("email", email).put("locale", locale)).optStringOrNull("hint")

    /** Stores the address the code went to. */
    suspend fun confirmEmailChange(code: String) {
        authed("POST", "/api/me/email/confirm", JSONObject().put("code", code))
    }

    suspend fun removeEmail() {
        authed("POST", "/api/me/email/remove", JSONObject())
    }

    private companion object {
        // Above the server's 25s hold, so a long poll ends on the server's side.
        const val LongPollTimeoutMillis = 35_000

        // The app can answer verification_required ("confirm it's you").
        val VerifyCapability = mapOf("X-CNS-Capabilities" to "verify")

        // A change asks at most this often before it gives up (each round proves one more way).
        const val MaxVerifyRounds = 3
    }

    private fun encodePath(segment: String): String = java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
}

/** A sign-in by email code started: [hint] is the typed address, shortened. */
data class LoginEmailStarted(val loginToken: String, val hint: String)
