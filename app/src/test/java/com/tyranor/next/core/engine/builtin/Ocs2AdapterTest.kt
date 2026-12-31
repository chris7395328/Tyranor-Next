package com.tyranor.next.core.engine.builtin

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ocs2AdapterTest {
    @Test
    fun idleHostDoesNotDelayLaunch() = runBlocking {
        assertTrue(awaitOcs2Exit({ false }) { error("unexpected wait") })
    }

    @Test
    fun removedHostMayFinishDuringLaunch() = runBlocking {
        var running = true
        assertTrue(awaitOcs2Exit({ running }) { running = false })
    }

    @Test
    fun unavailableProcessListDoesNotUnlockLiveHost() = runBlocking {
        var first = true
        assertFalse(awaitOcs2Exit({ if (first) null else true }) { first = false })
    }

    @Test
    fun liveHostStillBlocksConfigReplacement() = runBlocking {
        var waits = 0
        assertFalse(awaitOcs2Exit({ true }) { waits++ })
        assertTrue(waits > 0)
    }
}
