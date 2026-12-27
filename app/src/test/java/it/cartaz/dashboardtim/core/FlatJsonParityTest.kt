package it.cartaz.dashboardtim.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FlatJsonParityTest {

    @Test
    fun appSettingsPrettyJsonFormatMatchesExactly() {
        val s = AppSettings(
            monthlyLimitGb = 200.0,
            renewalDay = 15,
            autoDetectRenewalDay = true,
            syncHistoryMonths = false,
            activeMsisdn = "3331234567",
            autoSyncIntervalHours = 6,
        )
        val expected = """
            {
                "monthly_limit_gb": 200.0,
                "renewal_day": 15,
                "auto_detect_renewal_day": true,
                "sync_history_months": false,
                "active_msisdn": "3331234567",
                "auto_sync_interval_hours": 6
            }
        """.trimIndent()
        assertEquals(expected, s.toJsonStr())
        assertEquals(s, AppSettings.fromJsonStr(expected))
    }

    @Test
    fun savedSessionCompactJsonRoundTripsWithEscapesAndControlChars() {
        val sess = SavedSession(
            authToken = "tok\"en\\with\n\t\u0007ctrl",
            msisdn = "3331234567",
            updatedAt = "2026-12-26T12:00:00",
            refreshToken = "rt_abc/def",
            accessExpiresAt = 1900000000L,
            refreshExpiresAt = 1905000000L,
        )
        val json = sess.toJsonStr()
        assertTrue(json.contains("\\u0007"))
        assertEquals(sess, SavedSession.fromJsonStr(json))
    }

    @Test
    fun strictRfc8259RejectsInvalidSyntaxTrailingJunkAndBadNumbers() {
        val badInputs = listOf(
            "",
            "[]",
            "123",
            """{"renewal_day": 15,}""",
            """{"renewal_day": 15 "monthly_limit_gb": 100}""",
            """{"renewal_day": 15} trailing""",
            """{"renewal_day": 01}""",
            """{"renewal_day": +5}""",
            """{"monthly_limit_gb": .5}""",
            """{"monthly_limit_gb": 1.}""",
            """{"monthly_limit_gb": NaN}""",
            "{\"active_msisdn\": \"raw\nnewline\"}",
            """{"active_msisdn": "\u123"}""",
            """{"unknown": [broken!]}""",
            """{"unknown": [}] }""",
        )
        for (bad in badInputs) {
            assertNull("Expected invalid JSON to return null: $bad", AppSettings.parseJsonObjectOrNull(bad))
            assertEquals(AppSettings(), AppSettings.fromJsonStr(bad))
        }
    }

    @Test
    fun handlesDuplicateKeysTypeCoercionAndNestedUnknownValues() {
        // Last duplicate key wins and resets to default when invalid
        val dupReset = AppSettings.fromJsonStr("""{"renewal_day": 15, "renewal_day": "bad"}""")
        assertEquals(AppSettings().renewalDay, dupReset.renewalDay)

        // Case-insensitive string booleans, numeric strings, and strict string-only active_msisdn
        val coerced = AppSettings.fromJsonStr(
            """{
                "monthly_limit_gb": "250.5",
                "renewal_day": "18",
                "auto_detect_renewal_day": "FALSE",
                "sync_history_months": "True",
                "active_msisdn": 3331234567,
                "nested": {"a": [1, true, null, {"b": "ok\u0021"}]},
                "auto_sync_interval_hours": 12
            }""",
        )
        assertEquals(250.5, coerced.monthlyLimitGb, 0.001)
        assertEquals(18, coerced.renewalDay)
        assertEquals(false, coerced.autoDetectRenewalDay)
        assertEquals(true, coerced.syncHistoryMonths)
        assertEquals("", coerced.activeMsisdn) // number rejected for string-only field
        assertEquals(12, coerced.autoSyncIntervalHours)

        // SavedSession long fields reject strings & floats
        val sess = SavedSession.fromJsonStr(
            """{"auth_token": " a ", "access_expires_at": "123", "refresh_expires_at": 123.0}""",
        )
        assertEquals("a", sess.authToken)
        assertEquals(0L, sess.accessExpiresAt)
        assertEquals(0L, sess.refreshExpiresAt)
    }

    @Test
    fun deepNestingDoesNotOverflowStack() {
        val deep = "{\"x\":" + "[".repeat(120) + "]".repeat(120) + "}"
        assertNull(AppSettings.parseJsonObjectOrNull(deep))
    }
}
