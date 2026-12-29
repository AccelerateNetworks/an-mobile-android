/*
 * Copyright (c) 2026 Accelerate Networks.
 *
 * This file is part of linphone-android
 * (see https://www.linphone.org).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.linphone.contacts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PresenceBatcherTest {
    /** Models the SDK: a list update subscribes flagged friends with no live subscription and unsubscribes the rest. */
    private class FakeList(n: Int) : PresenceBatcher.Target<Int> {
        val flag = BooleanArray(n)
        val live = BooleanArray(n)
        val dialog = BooleanArray(n)

        // the server's side: a dialog stays open until an Expires 0 ends it (or it expires, not modelled)
        val serverOpen = BooleanArray(n)

        // dialogs the server still had open when a new SUBSCRIBE replaced them, or the SDK dropped them
        var abandoned = 0
        var ready = true
        var subscribes = 0
        var unsubscribes = 0
        var maxSentInOneGo = 0
        val subscribedTimes = IntArray(n)

        override var subscriptionsEnabled: Boolean = false
            set(value) {
                val changed = field != value
                field = value
                if (!changed) return
                if (value) {
                    update()
                } else {
                    // like the SDK: every friend that still has a dialog is unsubscribed, even one already unsubscribed
                    var sent = 0
                    for (i in live.indices) {
                        if (live[i] || dialog[i]) {
                            live[i] = false
                            serverOpen[i] = false
                            unsubscribes++
                            sent++
                        }
                    }
                    maxSentInOneGo = maxOf(maxSentInOneGo, sent)
                }
            }

        override fun isReady() = ready

        override fun isSubscribed(item: Int) = flag[item]

        override fun setSubscribed(item: Int, subscribed: Boolean) {
            flag[item] = subscribed
        }

        override fun update() {
            if (!subscriptionsEnabled) return
            var sent = 0
            for (i in flag.indices) {
                if (flag[i] && !live[i] && ready) {
                    // the SDK releases the old dialog (if any) without ending it
                    if (serverOpen[i]) abandoned++
                    live[i] = true
                    dialog[i] = true
                    serverOpen[i] = true
                    subscribes++
                    subscribedTimes[i]++
                    sent++
                } else if (!flag[i] && live[i]) {
                    live[i] = false
                    serverOpen[i] = false
                    unsubscribes++
                    sent++
                }
            }
            maxSentInOneGo = maxOf(maxSentInOneGo, sent)
        }

        /** Network lost: the SDK drops every subscription without sending anything. */
        fun invalidate() {
            for (i in live.indices) if (serverOpen[i] && dialog[i]) abandoned++
            for (i in live.indices) if (dialog[i]) serverOpen[i] = false
            live.fill(false)
            dialog.fill(false)
        }

        fun resetCounts() {
            subscribes = 0
            unsubscribes = 0
            maxSentInOneGo = 0
            abandoned = 0
            subscribedTimes.fill(0)
        }
    }

    private val tasks = ArrayList<() -> Unit>()
    private val batcher = PresenceBatcher<Int>({ _, task -> tasks.add(task) }, batch = 10)

    private fun runAll(max: Int = 1000) {
        var n = 0
        while (tasks.isNotEmpty() && n++ < max) tasks.removeAt(0).invoke()
    }

    private fun allLiveWithFlags(list: FakeList, wanted: List<Int>) {
        for (i in wanted) {
            assertTrue("friend $i flag", list.flag[i])
            assertTrue("friend $i live", list.live[i])
        }
    }

    @Test
    fun firstStartSubscribesTenAtATime() {
        val list = FakeList(1000)
        val wanted = (0 until 100).toList()
        batcher.start(list, wanted, restart = false)
        assertEquals(10, list.subscribes)
        assertTrue(batcher.isRunning)
        runAll()
        assertEquals(100, list.subscribes)
        assertEquals(10, list.maxSentInOneGo)
        assertFalse(batcher.isRunning)
        allLiveWithFlags(list, wanted)
    }

    @Test
    fun stopUnsubscribesInBatchesAndKeepsFlagsHeld() {
        val list = FakeList(200)
        val wanted = (0 until 100).toList()
        batcher.start(list, wanted, restart = false)
        runAll()
        list.resetCounts()
        batcher.stop(list, wanted)
        runAll()
        assertEquals(100, list.unsubscribes)
        assertEquals(0, list.subscribes)
        assertEquals(10, list.maxSentInOneGo)
        assertEquals(0, list.live.count { it })
        // flags stay held: a list update from elsewhere (the SDK at registration) sends nothing
        list.update()
        assertEquals(0, list.subscribes)
        assertEquals(100, list.unsubscribes)
        // back to the foreground: everything subscribes again, a batch at a time
        list.resetCounts()
        batcher.start(list, wanted, restart = false)
        runAll()
        assertEquals(100, list.subscribes)
        assertEquals(10, list.maxSentInOneGo)
        allLiveWithFlags(list, wanted)
    }

    @Test
    fun networkLossThenReconnectSpreadsTheNewSubscriptions() {
        val list = FakeList(100)
        val wanted = (0 until 100).toList()
        batcher.start(list, wanted, restart = false)
        runAll()
        list.invalidate()
        batcher.invalidated = true
        list.resetCounts()
        batcher.start(list, wanted, restart = true)
        // the SDK updates the lists itself right after the registration callback
        list.update()
        runAll()
        assertEquals(100, list.subscribes)
        assertEquals(0, list.unsubscribes)
        assertEquals(10, list.maxSentInOneGo)
        for (i in wanted) assertEquals(1, list.subscribedTimes[i])
        allLiveWithFlags(list, wanted)
    }

    @Test
    fun restartWithLiveSubscriptionsReplacesEachOnceInBatches() {
        val list = FakeList(100)
        val wanted = (0 until 100).toList()
        batcher.start(list, wanted, restart = false)
        runAll()
        list.resetCounts()
        batcher.start(list, wanted, restart = true)
        list.update()
        runAll()
        assertEquals(100, list.unsubscribes)
        assertEquals(100, list.subscribes)
        assertTrue(list.maxSentInOneGo <= 10)
        for (i in wanted) assertEquals(1, list.subscribedTimes[i])
        allLiveWithFlags(list, wanted)
    }

    @Test
    fun waitsForRegistration() {
        val list = FakeList(50)
        val wanted = (0 until 50).toList()
        list.ready = false
        batcher.start(list, wanted, restart = false)
        runAll(max = 5)
        assertEquals(0, list.subscribes)
        list.ready = true
        list.update()
        assertEquals(0, list.subscribes)
        runAll()
        assertEquals(50, list.subscribes)
        assertEquals(10, list.maxSentInOneGo)
        allLiveWithFlags(list, wanted)
    }

    @Test
    fun foregroundInTheMiddleOfAPauseEndsWithEverythingLive() {
        val list = FakeList(100)
        val wanted = (0 until 100).toList()
        batcher.start(list, wanted, restart = false)
        runAll()
        batcher.stop(list, wanted)
        tasks.removeAt(0).invoke() // 2 of 10 stop batches done
        assertEquals(80, list.live.count { it })
        list.resetCounts()
        batcher.start(list, wanted, restart = false)
        runAll()
        assertEquals(20, list.subscribes)
        assertEquals(0, list.unsubscribes)
        allLiveWithFlags(list, wanted)
    }

    @Test
    fun pauseInTheMiddleOfAStartEndsWithNothingLive() {
        val list = FakeList(100)
        val wanted = (0 until 100).toList()
        batcher.start(list, wanted, restart = false)
        tasks.removeAt(0).invoke()
        assertEquals(20, list.live.count { it })
        batcher.stop(list, wanted)
        runAll()
        assertEquals(0, list.live.count { it })
        list.resetCounts()
        batcher.start(list, wanted, restart = false)
        runAll()
        assertEquals(100, list.subscribes)
        allLiveWithFlags(list, wanted)
    }

    @Test
    fun releaseGivesTheFlagsBack() {
        val list = FakeList(100)
        val wanted = (0 until 100).toList()
        batcher.start(list, wanted, restart = false)
        batcher.release(list)
        assertFalse(batcher.isRunning)
        for (i in wanted) assertTrue(list.flag[i])
        runAll()
        assertEquals(10, list.subscribes)
        list.update()
        allLiveWithFlags(list, wanted)
    }

    @Test
    fun stopWhileNetworkIsDownSendsNothing() {
        val list = FakeList(100)
        val wanted = (0 until 100).toList()
        batcher.start(list, wanted, restart = false)
        runAll()
        list.invalidate()
        batcher.invalidated = true
        list.resetCounts()
        batcher.stop(list, wanted)
        runAll()
        assertEquals(0, list.unsubscribes)
        batcher.start(list, wanted, restart = false)
        runAll()
        assertEquals(100, list.subscribes)
        assertEquals(10, list.maxSentInOneGo)
        allLiveWithFlags(list, wanted)
    }

    @Test
    fun connectionLostHoldsEverythingBackUntilRegisteredAgain() {
        val list = FakeList(100)
        val wanted = (0 until 100).toList()
        batcher.start(list, wanted, restart = false)
        runAll()
        list.resetCounts()
        // registration lost: the SDK stops refreshing, nothing is live once registered again
        list.ready = false
        batcher.suspend(list, wanted)
        list.invalidate()
        list.update()
        assertEquals(0, list.subscribes + list.unsubscribes)
        // registered again: the SDK updates the lists right after the callback, which starts the batches
        list.ready = true
        batcher.start(list, wanted, restart = true)
        list.update()
        runAll()
        assertEquals(100, list.subscribes)
        assertEquals(0, list.unsubscribes)
        assertEquals(10, list.maxSentInOneGo)
        allLiveWithFlags(list, wanted)
    }

    @Test
    fun suspendInTheMiddleOfAStartKeepsTheRestHeld() {
        val list = FakeList(100)
        val wanted = (0 until 100).toList()
        batcher.start(list, wanted, restart = false)
        tasks.removeAt(0).invoke()
        list.ready = false
        batcher.suspend(list, wanted)
        list.invalidate()
        runAll()
        list.resetCounts()
        list.ready = true
        batcher.start(list, wanted, restart = true)
        list.update()
        runAll()
        assertEquals(100, list.subscribes)
        assertEquals(10, list.maxSentInOneGo)
        allLiveWithFlags(list, wanted)
    }

    @Test
    fun immediateStopEndsEverySubscriptionAtOnce() {
        val list = FakeList(100)
        val wanted = (0 until 100).toList()
        batcher.start(list, wanted, restart = false)
        runAll()
        list.resetCounts()
        tasks.clear()
        assertEquals(100, batcher.stop(list, wanted, immediate = true))
        // nothing waits for a later step: the app may lose its network a few seconds after leaving the foreground
        assertTrue(tasks.isEmpty())
        assertFalse(batcher.isRunning)
        assertEquals(100, list.unsubscribes)
        assertEquals(0, list.serverOpen.count { it })
        // network cut afterwards: nothing was left open to abandon
        list.invalidate()
        batcher.suspend(list, wanted)
        assertEquals(0, list.abandoned)
        // back in the foreground: a batch at a time again, without unsubscribing anything twice
        list.resetCounts()
        batcher.start(list, wanted, restart = true)
        runAll()
        assertEquals(100, list.subscribes)
        assertEquals(0, list.unsubscribes)
        assertEquals(0, list.abandoned)
        assertEquals(10, list.maxSentInOneGo)
        allLiveWithFlags(list, wanted)
    }

    @Test
    fun immediateStopInTheMiddleOfAStartEndsWhatIsLive() {
        val list = FakeList(100)
        val wanted = (0 until 100).toList()
        batcher.start(list, wanted, restart = false)
        tasks.removeAt(0).invoke()
        assertEquals(20, list.live.count { it })
        tasks.clear()
        batcher.stop(list, wanted, immediate = true)
        assertEquals(20, list.unsubscribes)
        assertEquals(0, list.live.count { it })
        assertEquals(0, list.serverOpen.count { it })
    }

    @Test
    fun networkLossLeavesNothingToEndOnReconnect() {
        val list = FakeList(100)
        val wanted = (0 until 100).toList()
        batcher.start(list, wanted, restart = false)
        runAll()
        // the network goes: the SDK drops the dialogs at once (nothing can be sent); reconnected, only new ones go out
        batcher.suspend(list, wanted)
        list.invalidate()
        list.resetCounts()
        batcher.start(list, wanted, restart = true)
        runAll()
        assertEquals(0, list.unsubscribes)
        assertEquals(100, list.subscribes)
        allLiveWithFlags(list, wanted)
    }
}
