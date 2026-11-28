package com.cns.accounts.data

import org.junit.Assert.assertEquals
import org.junit.Test

class SecurityStatusTest {
    private fun achieved(status: SecurityStatus) = status.factors.filter { it.achieved }.map { it.id }

    @Test
    fun passwordAloneIsAFifth() {
        val status = securityStatus(twoFactorEnabled = false, securityApp = false, recoveryPhrase = false)
        assertEquals(20, status.percentComplete)
        assertEquals(listOf("password"), achieved(status))
    }

    @Test
    fun everyFactorIsFull() {
        val status = securityStatus(twoFactorEnabled = true, securityApp = true, recoveryPhrase = true, email = true)
        assertEquals(100, status.percentComplete)
        assertEquals(listOf("email", "2fa", "password", "app", "phrase"), achieved(status))
    }

    @Test
    fun eachFactorCountsOnItsOwn() {
        assertEquals(40, securityStatus(twoFactorEnabled = true, securityApp = false).percentComplete)
        assertEquals(40, securityStatus(twoFactorEnabled = false, securityApp = false, recoveryPhrase = true).percentComplete)
        assertEquals(40, securityStatus(twoFactorEnabled = false, securityApp = false, email = true).percentComplete)
        assertEquals(60, securityStatus(twoFactorEnabled = true, securityApp = false, recoveryPhrase = true).percentComplete)
    }

    @Test
    fun factorOrderIsStable() =
        assertEquals(listOf("email", "2fa", "password", "app", "phrase"), securityStatus(false, false).factors.map { it.id })
}
