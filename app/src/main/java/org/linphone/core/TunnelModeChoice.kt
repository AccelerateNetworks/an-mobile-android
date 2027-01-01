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
package org.linphone.core

/**
 * Keeps the tunnel mode the user picked in Settings across remote provisioning.
 *
 * Remote provisioning runs at every start and may send [tunnel] mode each time (a default, not a
 * choice), which used to replace the user's own pick at every cold start. The pick is kept in
 * [app] an_tunnel_mode_user and written back into [tunnel] mode once a fetch has been applied, before
 * the SDK configures the tunnel from the config, so the tunnel never switches away from it.
 *
 * A server rollback still wins. The rollback is the only payload that sends [tunnel] an_multipath=off.
 * While a pick is stored, the value from before the fetch is kept in [app] an_tunnel_multipath_held
 * and the live key is never off during the fetch: a value that reads as off is taken out of the
 * config (absent reads as off everywhere, so nothing changes), standby or duplicate stays in place.
 * So an off in the live key after the fetch was sent by the fetch itself. A fetch that sends off
 * drops the pick and keeps the served values. The server can also drop the pick on purpose by
 * sending an empty [app] an_tunnel_mode_user.
 *
 * The SDK reads the live key at every call start, so keeping standby or duplicate in place keeps
 * multipath in effect for a call during the fetch. Settings reads and writes an_multipath through
 * [multipath] and [setMultipath]: during a fetch it sees and changes the held value, and the live
 * key follows it (taken out for off).
 *
 * No Android types here, so it can be unit tested.
 */
object TunnelModeChoice {
    const val APP_SECTION = "app"
    const val TUNNEL_SECTION = "tunnel"
    const val USER_MODE_KEY = "an_tunnel_mode_user"
    const val HELD_MULTIPATH_KEY = "an_tunnel_multipath_held"
    const val MODE_KEY = "mode"
    const val MULTIPATH_KEY = "an_multipath"

    // Stored in the held key when [tunnel] an_multipath did not exist before the fetch
    const val ABSENT = "-"

    // liblinphone's own words (linphone_tunnel_mode_to_string), in Tunnel.Mode order
    val MODES = listOf("disable", "enable", "auto")

    interface Store {
        fun get(section: String, key: String): String?

        fun set(section: String, key: String, value: String)

        fun remove(section: String, key: String)
    }

    sealed class Outcome {
        /** No pick stored, or the config already holds it: nothing changed. */
        object Unchanged : Outcome()

        /** The fetch had replaced the pick with [provisioned]; the pick was written back. */
        data class Kept(val user: String, val provisioned: String?) : Outcome()

        /** The fetch sent the rollback: the pick was dropped, the served values stay. */
        data class RolledBack(val dropped: String) : Outcome()
    }

    /** Same parsing as liblinphone (linphone_tunnel_mode_from_string); null for anything it does not know. */
    fun normalize(value: String?): String? {
        val v = value?.trim()?.lowercase() ?: return null
        return v.takeIf { it in MODES }
    }

    fun modeOf(index: Int): String = MODES.getOrElse(index) { "disable" }

    fun indexOf(mode: String?): Int = MODES.indexOf(normalize(mode)).coerceAtLeast(0)

    fun userMode(store: Store): String? = normalize(store.get(APP_SECTION, USER_MODE_KEY))

    /** Called only when the user changed the mode in Settings. */
    fun remember(store: Store, mode: String) {
        val m = normalize(mode) ?: return
        store.set(APP_SECTION, USER_MODE_KEY, m)
    }

    /** True while a fetch holds [tunnel] an_multipath (the value from before it is kept aside). */
    fun isMultipathHeld(store: Store): Boolean = store.get(APP_SECTION, HELD_MULTIPATH_KEY) != null

    /**
     * The [tunnel] an_multipath value as the app must see it (Settings, calls): while a fetch holds the key,
     * the held value (the live key is missing then when the value is off). Null when there is none.
     */
    fun multipath(store: Store): String? {
        val held = store.get(APP_SECTION, HELD_MULTIPATH_KEY) ?: return store.get(TUNNEL_SECTION, MULTIPATH_KEY)
        return held.takeIf { it != ABSENT }
    }

    /**
     * Settings writes [tunnel] an_multipath. While a fetch holds the key, the held value is changed (it is the
     * value put back after the fetch) and the live key follows it, except that off is never written there: the
     * key is taken out instead, so a Settings write is never taken for the rollback. Returns true when the
     * write went to the held value.
     */
    fun setMultipath(store: Store, value: String): Boolean {
        if (isMultipathHeld(store)) {
            store.set(APP_SECTION, HELD_MULTIPATH_KEY, value)
            keepLiveDuringHold(store, value)
            return true
        }
        store.set(TUNNEL_SECTION, MULTIPATH_KEY, value)
        return false
    }

    /**
     * During a hold the live key holds the user's value when it is standby or duplicate (the SDK and the app
     * read it at call start), and is missing otherwise, so it is never off unless the fetch sends off.
     */
    private fun keepLiveDuringHold(store: Store, value: String?) {
        if (value == null || TunnelMultipathPolicy.parseMode(value) == TunnelMultipathPolicy.MODE_OFF) {
            store.remove(TUNNEL_SECTION, MULTIPATH_KEY)
        } else {
            store.set(TUNNEL_SECTION, MULTIPATH_KEY, value)
        }
    }

    /**
     * Ends a hold left by a fetch whose result never came (app killed during it): the held value is put back
     * when the live key is missing. Returns true when such a hold was found.
     */
    fun recover(store: Store): Boolean {
        val held = store.get(APP_SECTION, HELD_MULTIPATH_KEY) ?: return false
        store.remove(APP_SECTION, HELD_MULTIPATH_KEY)
        if (store.get(TUNNEL_SECTION, MULTIPATH_KEY) == null && held != ABSENT) {
            store.set(TUNNEL_SECTION, MULTIPATH_KEY, held)
        }
        return true
    }

    /**
     * Right before a remote provisioning fetch (Core start). Returns true when [tunnel] an_multipath is
     * held until [afterFetch].
     */
    fun beforeFetch(store: Store): Boolean {
        recover(store)
        if (userMode(store) == null) return false
        val current = store.get(TUNNEL_SECTION, MULTIPATH_KEY)
        store.set(APP_SECTION, HELD_MULTIPATH_KEY, current ?: ABSENT)
        keepLiveDuringHold(store, current)
        return true
    }

    /**
     * Whatever the fetch's result ([applied] = the payload was written into the config). Before the SDK reads
     * the tunnel settings from the config again.
     */
    fun afterFetch(store: Store, applied: Boolean): Outcome {
        val held = store.get(APP_SECTION, HELD_MULTIPATH_KEY)
        store.remove(APP_SECTION, HELD_MULTIPATH_KEY)
        val user = userMode(store)
        if (held != null) {
            val sent = store.get(TUNNEL_SECTION, MULTIPATH_KEY)
            if (applied && sent != null && sent.trim().lowercase() == "off") {
                // The served values stay, also when the server already dropped the pick itself
                store.remove(APP_SECTION, USER_MODE_KEY)
                return if (user != null) Outcome.RolledBack(user) else Outcome.Unchanged
            }
            // Not a rollback: the value from before the fetch stays (the server sends an_multipath only
            // as a one-time default, and this device already has the user's settings)
            if (held == ABSENT) {
                store.remove(TUNNEL_SECTION, MULTIPATH_KEY)
            } else {
                store.set(TUNNEL_SECTION, MULTIPATH_KEY, held)
            }
        }
        if (!applied || user == null) return Outcome.Unchanged
        val configured = store.get(TUNNEL_SECTION, MODE_KEY)
        if (normalize(configured) == user) return Outcome.Unchanged
        store.set(TUNNEL_SECTION, MODE_KEY, user)
        return Outcome.Kept(user, configured)
    }
}
