package com.cns.accounts.data.session

import android.content.Context

/**
 * The device tokens auth-v2 hands out after a finished sign-in (`device_token`). Sent back as
 * `X-CNS-Device` on the next sign-in of the same account, they mark this phone as one the
 * account signed in on before: no email code is asked for, and failed sign-ins elsewhere do not
 * lock it out. A token belongs to one account, so they are kept per username (and per email,
 * when that is what was typed).
 */
class DeviceTokens(context: Context) {
    private val prefs = context.getSharedPreferences(Name, Context.MODE_PRIVATE)

    fun forIdentifier(identifier: String): String? = prefs.getString(key(identifier), null)

    fun remember(token: String?, vararg identifiers: String?) {
        if (token.isNullOrBlank()) return
        val edit = prefs.edit()
        for (id in identifiers) if (!id.isNullOrBlank()) edit.putString(key(id), token)
        edit.putString(LatestKey, token)
        edit.apply()
    }

    /**
     * The token of the last sign-in on this phone. A passkey sign-in has no typed name to pick a
     * token by; auth-v2 ignores a token of another account, so this is safe to send.
     */
    fun latest(): String? = prefs.getString(LatestKey, null)

    private fun key(identifier: String) = identifier.trim().lowercase()

    private companion object {
        const val Name = "device_tokens"
        // Not a username: those can't contain a space.
        const val LatestKey = "latest sign-in"
    }
}
