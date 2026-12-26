package io.github.du10777.tropa.service

import android.app.Application
import android.content.Intent
import org.robolectric.RuntimeEnvironment
import io.github.du10777.tropa.ui.captcha.CaptchaJs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The captcha screen to the watchdog (CaptchaIpc), the notice flag, the token interceptor. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CaptchaIpcTest {
    private class Recorder : CaptchaIpc.Target {
        val calls = mutableListOf<String>()
        override fun captchaShown(kind: String?) {
            calls += "shown $kind"
        }
        override fun solveCaptcha(id: Long, answer: String) {
            calls += "solve $id $answer"
        }
        override fun refuseCaptcha(id: Long) {
            calls += "refuse $id"
        }
    }

    private val context: Application = RuntimeEnvironment.getApplication()

    @Test
    fun `the screen's events reach the watchdog side`() {
        val target = Recorder()
        CaptchaIpc.handle(CaptchaIpc.intent(context, CaptchaIpc.SHOWN, kind = "image"), target)
        CaptchaIpc.handle(CaptchaIpc.intent(context, CaptchaIpc.SOLVED, answer = " 12345 ", id = 3L), target)
        CaptchaIpc.handle(CaptchaIpc.intent(context, CaptchaIpc.REFUSED, id = 4L), target)
        assertEquals(listOf("shown image", "solve 3 12345", "refuse 4"), target.calls)
    }

    @Test
    fun `the broadcast stays in the package, empty answers and other actions are dropped`() {
        val intent = CaptchaIpc.intent(context, CaptchaIpc.SOLVED, answer = "x")
        // By component: the receiver's manifest filter has no CAPTCHA action (stand, task 26).
        assertEquals(context.packageName, intent.component?.packageName)
        assertEquals(TropaServiceEventsReceiver::class.java.name, intent.component?.className)
        val target = Recorder()
        CaptchaIpc.handle(CaptchaIpc.intent(context, CaptchaIpc.SOLVED, answer = "  "), target)
        CaptchaIpc.handle(CaptchaIpc.intent(context, CaptchaIpc.SOLVED), target)
        CaptchaIpc.handle(Intent("other").putExtra(CaptchaIpc.EXTRA_EVENT, CaptchaIpc.REFUSED), target)
        CaptchaIpc.handle(CaptchaIpc.intent(context, "bogus"), target)
        assertTrue(target.calls.isEmpty())
    }

    @Test
    fun `the notice flag - notification, button or both`() {
        assertTrue(CaptchaNotice.notification(CaptchaNotice.Mode.NOTIFICATION))
        assertFalse(CaptchaNotice.button(CaptchaNotice.Mode.NOTIFICATION))
        assertFalse(CaptchaNotice.notification(CaptchaNotice.Mode.BUTTON))
        assertTrue(CaptchaNotice.button(CaptchaNotice.Mode.BUTTON))
        assertTrue(CaptchaNotice.notification(CaptchaNotice.Mode.BOTH))
        assertTrue(CaptchaNotice.button(CaptchaNotice.Mode.BOTH))
        // Until the owner answers (design §8, item 1): both.
        assertEquals(CaptchaNotice.Mode.BOTH, CaptchaNotice.MODE)
    }

    @Test
    fun `the interceptor takes success_token only from captchaNotRobot check`() {
        val ok = """{"response":{"status":"OK","success_token":"tok-1"}}"""
        assertEquals("tok-1", CaptchaJs.tokenFrom("http://127.0.0.1:5/method/captchaNotRobot.check", ok))
        assertEquals("tok-1", CaptchaJs.tokenFrom("https://api.vk.ru/method/captchaNotRobot.check?v=5.131", ok))
        assertNull(CaptchaJs.tokenFrom("https://api.vk.ru/method/captchaNotRobot.componentDone", ok))
        assertNull(CaptchaJs.tokenFrom("https://api.vk.ru/method/captchaNotRobot.check", """{"response":{"status":"BOT"}}"""))
        assertNull(CaptchaJs.tokenFrom("https://api.vk.ru/method/captchaNotRobot.check", """{"response":{"status":"ERROR","success_token":"x"}}"""))
        assertNull(CaptchaJs.tokenFrom("https://api.vk.ru/method/captchaNotRobot.check", "not json"))
        assertNull(CaptchaJs.tokenFrom(null, ok))
        assertTrue(CaptchaJs.SCRIPT.contains("captchaNotRobot.check") && CaptchaJs.SCRIPT.contains("TropaCaptcha.onResponse"))
    }
}
