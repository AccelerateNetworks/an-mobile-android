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

/**
 * Starts and stops the directory presence (busy lamp) subscriptions a few extensions at a time.
 *
 * Every watched extension is its own SUBSCRIBE dialog, and the PBX answers each one with a NOTIFY that the SDK parses on
 * the core thread. Turning the whole list on or off at once (after a network change, back from the background, at
 * start) sent up to 100 of them in one go, and the answers held the core thread for more than a second on a slow
 * device. Here each step sends at most [batch] of them, in the given order (favourites first), [stepMs] apart.
 *
 * How the SDK behaves, which this relies on: updating a list subscribes every friend whose subscribe flag is set and
 * that has no live subscription, and unsubscribes every friend that has a live one but no flag. So friends still
 * waiting for their step, or stopped, get their flag cleared (in memory only: the provisioned directory list is
 * read-only, nothing is written to the database), and get it back at their step or on [release].
 *
 * Not thread safe: core thread only, like the SDK objects it drives.
 */
class PresenceBatcher<T>(
    private val postDelayed: (Long, () -> Unit) -> Unit,
    private val batch: Int = 10,
    private val stepMs: Long = 250,
    private val notReadyRetryMs: Long = 1000
) {
    interface Target<T> {
        /** The list's own switch (FriendList.isSubscriptionsEnabled). */
        var subscriptionsEnabled: Boolean

        /** A friend's subscribe flag (Friend.isSubscribesEnabled). */
        fun isSubscribed(item: T): Boolean

        fun setSubscribed(item: T, subscribed: Boolean)

        /** Sends what the flags changed (FriendList.updateSubscriptions). */
        fun update()

        /** Whether a SUBSCRIBE would go out now (the account is registered). */
        fun isReady(): Boolean
    }

    private var generation = 0
    private var target: Target<T>? = null

    // friends whose flag this cleared and that have no live subscription: their flag is given back at their step
    private val held = LinkedHashSet<T>()
    private val queue = ArrayDeque<Pair<T, Boolean>>()
    private var stopping = false

    /**
     * Set when the SDK dropped every subscription without a SUBSCRIBE (network lost): nothing is live anymore even
     * where the flag is set. Cleared by the next [start].
     */
    var invalidated = false

    val isRunning: Boolean
        get() = target != null

    /**
     * Subscribes [ordered] (the wanted friends of [list]) a batch at a time; the first batch right away.
     * [restart] also replaces live subscriptions (after a reconnect the server may have lost them), one batch at a
     * time as well; otherwise live ones are kept as they are.
     */
    fun start(list: Target<T>, ordered: List<T>, restart: Boolean): Int {
        val knownDead = HashSet(held)
        stopRun()
        val nothingLive = invalidated || !list.subscriptionsEnabled
        invalidated = false
        held.clear()
        for (item in ordered) {
            val live = !nothingLive && item !in knownDead && list.isSubscribed(item)
            if (live) {
                if (restart) queue.addLast(Pair(item, true))
            } else {
                if (list.isSubscribed(item)) list.setSubscribed(item, false)
                held.add(item)
                queue.addLast(Pair(item, false))
            }
        }
        // held friends have no flag now, so turning the list on (or updating it for the caller's other flag changes)
        // sends nothing for them
        if (!list.subscriptionsEnabled) {
            list.subscriptionsEnabled = true
        } else {
            list.update()
        }
        val count = queue.size
        if (queue.isEmpty()) return 0
        target = list
        stopping = false
        step(++generation)
        return count
    }

    /**
     * Unsubscribes the live friends of [ordered] a batch at a time, or all at once when [immediate] (the app is leaving
     * the foreground and its network may be cut a few seconds later, or the connection is about to be reset: either
     * way the SDK then drops the dialogs without an Expires 0, and the server keeps them until they expire). Their
     * flags stay held, so list updates send nothing for them until the next [start]. The list itself stays on:
     * turning it off would make the SDK send every unsubscribe once more (it unsubscribes each friend's old dialog
     * again).
     */
    fun stop(list: Target<T>, ordered: List<T>, immediate: Boolean = false): Int {
        val knownDead = HashSet(held)
        stopRun()
        for (item in ordered) {
            if (!list.subscriptionsEnabled || invalidated || item in knownDead || !list.isSubscribed(item)) {
                // not live: nothing to send
                if (list.isSubscribed(item)) list.setSubscribed(item, false)
                held.add(item)
            } else {
                queue.addLast(Pair(item, false))
            }
        }
        val count = queue.size
        if (queue.isEmpty()) return 0
        target = list
        stopping = true
        step(++generation, if (immediate) Int.MAX_VALUE else batch)
        return count
    }

    /**
     * The account stopped being registered or the network was lost: the SDK no longer sends anything for the
     * list, and once registered again it would subscribe every flagged friend at once. Holds all of [ordered] back
     * (nothing goes out while unregistered) until the next [start].
     */
    fun suspend(list: Target<T>, ordered: List<T>) {
        stopRun()
        invalidated = true
        if (!list.subscriptionsEnabled) return
        for (item in ordered) {
            if (list.isSubscribed(item)) list.setSubscribed(item, false)
            held.add(item)
        }
    }

    /** Gives every held flag back and forgets the run, for code about to set the flags itself. */
    fun release(list: Target<T>?) {
        stopRun()
        if (list != null) {
            for (item in held) list.setSubscribed(item, true)
        }
        held.clear()
    }

    private fun stopRun() {
        generation++
        queue.clear()
        target = null
    }

    private fun step(gen: Int, limit: Int = batch) {
        if (gen != generation) return
        val list = target ?: return
        if (stopping) {
            var n = 0
            while (n < limit && queue.isNotEmpty()) {
                val item = queue.removeFirst().first
                list.setSubscribed(item, false)
                held.add(item)
                n++
            }
            list.update()
            if (queue.isEmpty()) {
                target = null
                return
            }
        } else {
            if (!list.isReady()) {
                postDelayed(notReadyRetryMs) { step(gen) }
                return
            }
            val current = ArrayList<Pair<T, Boolean>>()
            while (current.size < batch && queue.isNotEmpty()) current.add(queue.removeFirst())
            val replaced = current.filter { it.second }
            if (replaced.isNotEmpty()) {
                for (entry in replaced) list.setSubscribed(entry.first, false)
                list.update()
            }
            for (entry in current) {
                list.setSubscribed(entry.first, true)
                held.remove(entry.first)
            }
            list.update()
            if (queue.isEmpty()) {
                target = null
                return
            }
        }
        postDelayed(stepMs) { step(gen) }
    }
}
