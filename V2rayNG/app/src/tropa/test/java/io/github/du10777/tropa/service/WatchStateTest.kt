package io.github.du10777.tropa.service

import com.google.gson.Gson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class WatchStateTest {
    @Test
    fun `a report never carries the captcha URL, the kind stays`() {
        val url = "https://id.vk.com/not_robot_captcha?session_token=SECRET"
        val state = WatchState(WatchPhase.BYPASS_CAPTCHA, bypassError = "captcha", captcha = CaptchaPrompt("redirect", url))
        val report = state.forReport()
        assertNull(report.captcha?.url)
        assertEquals("redirect", report.captcha?.kind)
        assertEquals("captcha", report.bypassError)
        assertFalse(Gson().toJson(report).contains("SECRET"))
        // The state on the device keeps it for the captcha screen.
        assertEquals(url, state.captcha?.url)
    }

    @Test
    fun `a state without a captcha goes as it is`() {
        val state = WatchState(WatchPhase.CONNECTED)
        assertSame(state, state.forReport())
    }
}
