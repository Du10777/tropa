package io.github.du10777.tropa.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceStateMonitorTest {
    @Test
    fun `silence - a running service that did not answer is stopped (killed daemon, stand 32d)`() {
        assertTrue(ServiceStateMonitor.silenceMeansStopped(CoreState.Running, answered = false))
    }

    @Test
    fun `silence - a running service that answered stays running`() {
        assertFalse(ServiceStateMonitor.silenceMeansStopped(CoreState.Running, answered = true))
    }

    @Test
    fun `silence - nothing known yet is stopped, a failure and a start keep their own handling`() {
        assertTrue(ServiceStateMonitor.silenceMeansStopped(CoreState.Unknown, answered = false))
        assertFalse(ServiceStateMonitor.silenceMeansStopped(CoreState.Failed, answered = false))
        assertFalse(ServiceStateMonitor.silenceMeansStopped(CoreState.Starting, answered = false))
    }
}
