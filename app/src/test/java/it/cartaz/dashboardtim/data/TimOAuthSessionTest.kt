package it.cartaz.dashboardtim.data

import it.cartaz.dashboardtim.core.DashboardError
import it.cartaz.dashboardtim.core.SavedSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class TimOAuthSessionTest {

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

    @Test
    fun `flatJson parses token payloads, error codes, and strict redirect uri`() {
        val payload = TimOAuth.parseTokenPayload(
            """{"access_token":" tok1 ","refresh_token":" ref1 ","expires_in":3600,"refresh_expires_in":"7200","nested":{"a":[1,2]}}""",
        )
        assertNotNull(payload)
        assertEquals("tok1", payload!!.accessToken)
        assertEquals("ref1", payload.refreshToken)
        assertEquals(3600L, payload.expiresInSec)
        assertEquals(7200L, payload.refreshExpiresInSec)

        val nullRefresh = TimOAuth.parseTokenPayload(
            """{"access_token":"tok2","refresh_token":null,"expires_in":null}""",
        )
        assertNotNull(nullRefresh)
        assertEquals("tok2", nullRefresh!!.accessToken)
        assertEquals("", nullRefresh.refreshToken)
        assertEquals(0L, nullRefresh.expiresInSec)

        assertNull(TimOAuth.parseTokenPayload("not json"))
        assertNull(TimOAuth.parseTokenPayload("[1,2,3]"))

        assertEquals("KC020 invalid_grant", TimOAuth.errorCodeOf("""{"errorCode":"KC020","error":"invalid_grant"}"""))
        assertEquals("", TimOAuth.errorCodeOf("<html>500</html>"))

        assertTrue(TimOAuth.isRedirect("https://mytim.tim.it/login-token.html?code=abc"))
        assertTrue(TimOAuth.isRedirect("https://mytim.tim.it/login-token.html"))
        assertFalse(TimOAuth.isRedirect("https://mytim.tim.it/login-token.html.evil.com/?code=abc"))
        assertFalse(TimOAuth.isRedirect("https://evil.example/?https://mytim.tim.it/login-token.html"))
    }

    @Test
    fun `oauth refresh handles success, auth rejection, transient 5xx, and immediate cancellation`() = runTest {
        val server = MockWebServer()
        server.start()
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        try {
            val url = server.url("/token").toString()

            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"access_token":"new-tok","refresh_token":"new-ref","expires_in":3600,"refresh_expires_in":86400}""",
                ),
            )
            val ok = TimOAuth.refresh("old-ref", tokenUrl = url, httpClient = client)
            assertEquals("new-tok", ok.accessToken)
            assertEquals("new-ref", ok.refreshToken)
            assertEquals(3600L, ok.expiresInSec)
            assertEquals(86400L, ok.refreshExpiresInSec)

            server.enqueue(
                MockResponse().setResponseCode(400).setBody("""{"errorCode":"KC020","error":"invalid_grant"}"""),
            )
            val authErr = runCatching { TimOAuth.refresh("dead-ref", tokenUrl = url, httpClient = client) }.exceptionOrNull()
            assertTrue(authErr is DashboardError.Auth)

            server.enqueue(MockResponse().setResponseCode(503).setBody("upstream down"))
            val apiErr = runCatching { TimOAuth.refresh("ref", tokenUrl = url, httpClient = client) }.exceptionOrNull()
            assertTrue(apiErr is DashboardError.Api)

            // Cancellation must propagate CancellationException quickly without turning into DashboardError.Api
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeadersDelay(4, TimeUnit.SECONDS)
                    .setBody("""{"access_token":"late"}"""),
            )
            val job = async {
                TimOAuth.refresh("slow-ref", tokenUrl = url, httpClient = client)
            }
            delay(50L)
            job.cancel()
            val cancelErr = runCatching { job.await() }.exceptionOrNull()
            assertTrue("Expected CancellationException, got $cancelErr", cancelErr is CancellationException)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            server.shutdown()
        }
    }
}
