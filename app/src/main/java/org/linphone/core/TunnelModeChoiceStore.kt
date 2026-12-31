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

/** [TunnelModeChoice] over the Core's config (linphonerc). Core thread only. */
class TunnelModeChoiceStore(private val config: Config) : TunnelModeChoice.Store {
    override fun get(section: String, key: String): String? = config.getString(section, key, null)

    override fun set(section: String, key: String, value: String) {
        config.setString(section, key, value)
    }

    override fun remove(section: String, key: String) {
        config.cleanEntry(section, key)
    }
}
