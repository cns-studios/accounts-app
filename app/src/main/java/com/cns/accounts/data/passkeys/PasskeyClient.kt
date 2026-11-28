package com.cns.accounts.data.passkeys

import android.app.Activity
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import org.json.JSONObject

/** The person closed the passkey sheet: nothing to tell them. */
class PasskeyCancelledException : Exception("Passkey cancelled")

/** This phone has no passkey for CNS Accounts. */
class NoPasskeyException : Exception("No passkey on this phone")

/**
 * Passkeys through Android's Credential Manager (Google Password Manager or another provider).
 * They belong to the accounts website (`accounts.cns.ad`): its assetlinks.json lets this app use
 * them, and auth-v2 accepts this app's signing key as an origin. Credential Manager needs the
 * activity on screen, which [com.cns.accounts.MainActivity] provides while it exists.
 */
class PasskeyClient {
    @Volatile
    var activity: Activity? = null

    /** Answers a sign-in or "confirm it's you" challenge ([options]: the server's `publicKey`). */
    suspend fun get(options: JSONObject): JSONObject {
        val host = activity ?: throw PasskeyCancelledException()
        val request = GetCredentialRequest(listOf(GetPublicKeyCredentialOption(options.toString())))
        val credential = try {
            CredentialManager.create(host).getCredential(host, request).credential
        } catch (e: GetCredentialCancellationException) {
            throw PasskeyCancelledException()
        } catch (e: NoCredentialException) {
            throw NoPasskeyException()
        }
        val key = credential as? PublicKeyCredential ?: throw NoPasskeyException()
        return JSONObject(key.authenticationResponseJson)
    }

    /** Makes a new passkey for [options] (the server's `publicKey`). */
    suspend fun create(options: JSONObject): JSONObject {
        val host = activity ?: throw PasskeyCancelledException()
        val response = try {
            CredentialManager.create(host).createCredential(host, CreatePublicKeyCredentialRequest(options.toString()))
        } catch (e: CreateCredentialCancellationException) {
            throw PasskeyCancelledException()
        }
        val created = response as? CreatePublicKeyCredentialResponse ?: throw PasskeyCancelledException()
        return JSONObject(created.registrationResponseJson)
    }
}
