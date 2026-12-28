package it.cartaz.dashboardtim.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimWebAuthTest {

    @Test
    fun extractCookieValueParsesAuthTokenAndEdgeCases() {
        val header = "foo=bar; authToken=eyJhbGciOiJIUzI1NiJ9.abc==; other=1"
        assertEquals("eyJhbGciOiJIUzI1NiJ9.abc==", TimWebAuth.extractCookieValue(header, "authToken"))
        assertNull(TimWebAuth.extractCookieValue("foo=bar; authToken= ; x=1", "authToken"))
        assertNull(TimWebAuth.extractCookieValue("malformed; other=1", "authToken"))
    }

    @Test
    fun sanitizeUserAgentStripsWebViewMarker() {
        val chromeWv = "Mozilla/5.0 (Linux; Android 14; Pixel 8; wv) AppleWebKit/537.36 Chrome/131.0"
        assertEquals(
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 Chrome/131.0",
            TimWebAuth.sanitizeUserAgent(chromeWv),
        )
        val midWv = "Mozilla/5.0 (Linux; wv; Android 14)"
        assertEquals("Mozilla/5.0 (Linux; Android 14)", TimWebAuth.sanitizeUserAgent(midWv))
    }

    @Test
    fun trafficAndLoginUrlClassification() {
        assertTrue(TimWebAuth.isLoggedInTrafficUrl("https://mytim.tim.it/area-personale/traffico"))
        assertTrue(TimWebAuth.isLoggedInTrafficUrl("https://mytim.tim.it/area-personale/traffico?tab=a|b#sec[1]"))
        assertFalse(TimWebAuth.isLoggedInTrafficUrl("http://mytim.tim.it/area-personale/traffico"))
        assertFalse(TimWebAuth.isLoggedInTrafficUrl("https://evil.example/?mytim.tim.it"))
        assertFalse(TimWebAuth.isLoggedInTrafficUrl("https://mytim.tim.it.evil.example/area-personale"))
        assertFalse(TimWebAuth.isLoggedInTrafficUrl("https://mytim.tim.it/login-token.html?code=123"))
        assertFalse(TimWebAuth.isLoggedInTrafficUrl("https://api.tim.it/auth/oauth/v2/authorize/login?client_id=1"))
        assertFalse(TimWebAuth.isLoggedInTrafficUrl("https://example.com/home"))
        assertFalse(TimWebAuth.isLoggedInTrafficUrl(null))
        assertFalse(TimWebAuth.isLoggedInTrafficUrl("   "))

        assertTrue(TimWebAuth.isLoginRedirectUrl("https://api.tim.it/auth/oauth/v2/authorize/login?client_id=1"))
        assertTrue(TimWebAuth.isLoginRedirectUrl("https://mytim.tim.it/auth/oauth/v2/authorize/login"))
        assertFalse(TimWebAuth.isLoginRedirectUrl("http://api.tim.it/auth/oauth/v2/authorize/login"))
        assertFalse(TimWebAuth.isLoginRedirectUrl("https://evil.example/auth/oauth/v2/authorize/login"))
        assertFalse(TimWebAuth.isLoginRedirectUrl("https://tim.it.evil.example/authorize/login"))
        assertFalse(TimWebAuth.isLoginRedirectUrl("https://mytim.tim.it/area-personale"))
        assertFalse(TimWebAuth.isLoginRedirectUrl(null))
    }
}
