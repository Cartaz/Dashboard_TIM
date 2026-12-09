package it.cartaz.dashboardtim.data

import it.cartaz.dashboardtim.core.SavedSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimOAuthSessionTest {

    @Test
    fun `session with refresh token survives json round trip`() {
        val session = SavedSession(
            authToken = "access",
            msisdn = "3330000000",
            updatedAt = "2026-12-09T10:00:00",
            refreshToken = "refresh",
            accessExpiresAt = 1_800_000_000L,
            refreshExpiresAt = 1_900_000_000L,
        )
        assertEquals(session, SavedSession.fromJsonStr(session.toJsonStr()))
    }

    @Test
    fun `old session files without refresh fields still load`() {
        val loaded = SavedSession.fromJsonStr(
            """{"auth_token":"tok","msisdn":"333","updated_at":"2026-12-01T08:00:00"}""",
        )
        assertEquals("tok", loaded.authToken)
        assertEquals("", loaded.refreshToken)
        assertEquals(0L, loaded.accessExpiresAt)
        assertFalse(loaded.accessExpired(nowEpochSec = 2_000_000_000L))
        assertFalse(loaded.hasRefreshToken(nowEpochSec = 0L))
    }

    @Test
    fun `token response sets expiries and keeps msisdn`() {
        val now = 1_000_000L
        val previous = SavedSession(authToken = "old", msisdn = "333")
        val s = TimOAuth.Tokens("new", "r1", expiresInSec = 3600, refreshExpiresInSec = 36_000).toSession(previous, now)
        assertEquals("new", s.authToken)
        assertEquals("333", s.msisdn)
        assertEquals("r1", s.refreshToken)
        assertEquals(now + 3600, s.accessExpiresAt)
        assertEquals(now + 36_000, s.refreshExpiresAt)
        assertTrue(s.accessExpired(now + 3590))
        assertFalse(s.accessExpired(now))
        assertTrue(s.hasRefreshToken(now))
        assertFalse(s.hasRefreshToken(now + 36_000))
    }

    @Test
    fun `refresh without rotation keeps previous refresh token`() {
        val previous = SavedSession(authToken = "a", refreshToken = "r1", refreshExpiresAt = 5_000L)
        val s = TimOAuth.Tokens("b", "", expiresInSec = 600, refreshExpiresInSec = 0).toSession(previous, 1_000L)
        assertEquals("r1", s.refreshToken)
        assertEquals(5_000L, s.refreshExpiresAt)
    }

    @Test
    fun `cookie only login drops a stale refresh token`() {
        val previous = SavedSession(authToken = "a", refreshToken = "r1", refreshExpiresAt = 5_000L)
        val s = TimOAuth.Tokens.cookieOnly(" cookie ").toSession(previous, 1_000L)
        assertEquals("cookie", s.authToken)
        assertEquals("", s.refreshToken)
        assertEquals(0L, s.refreshExpiresAt)
        assertEquals(0L, s.accessExpiresAt)
    }
}
