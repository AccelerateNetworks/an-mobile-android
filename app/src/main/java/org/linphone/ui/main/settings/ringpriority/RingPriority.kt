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
package org.linphone.ui.main.settings.ringpriority

/**
 * "Ring first on": which of the user's devices rings first when the extension is called, and how long the
 * others wait. The value is stored by the PBX per extension, so every device of the user sees the same one.
 * Everything here is plain logic (no Android, no network) so the list and its wording are unit tested.
 */
object RingPriority {
    const val ALL = "all"
    const val NEVER = "never"
    const val DEVICE_PREFIX = "device:"

    /** Device classes in display order. */
    val CLASSES = listOf("computer", "phone", "tablet", "desk_phone")
    val DELAYS: List<Any> = listOf(5, 10, 15, 20, NEVER)
    const val DEFAULT_DELAY = 5

    private val NOUN = mapOf(
        "computer" to "computer",
        "phone" to "phone",
        "tablet" to "tablet",
        "desk_phone" to "desk phone"
    )
    private val FALLBACK = mapOf(
        "computer" to "Computer",
        "phone" to "Phone",
        "tablet" to "Tablet",
        "desk_phone" to "Desk phone"
    )
    private val ANY = mapOf(
        "computer" to "Any computer",
        "phone" to "Any phone",
        "tablet" to "Any tablet",
        "desk_phone" to "Any desk phone"
    )
    private val THIS = mapOf(
        "computer" to "This computer",
        "phone" to "This phone",
        "tablet" to "This tablet"
    )

    const val LABEL_ALL = "All my devices at once"
    const val LABEL_MISSING = "A device that isn't registered now"
    const val NOT_CONNECTED = "Not connected"

    // any UUID version: desk phones and directly registered desktops get name-based (v3) ids from the PBX
    private const val UUID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    private val CLASS_OR_ALL = Regex("^(all|computer|phone|tablet|desk_phone)$")
    private val DEVICE = Regex("^device:$UUID$", RegexOption.IGNORE_CASE)
    private val UUID_ONLY = Regex("^$UUID$", RegexOption.IGNORE_CASE)

    data class Device(
        val id: String,
        val deviceClass: String,
        val name: String,
        val thisDevice: Boolean,
        val online: Boolean
    )

    /** What the PBX answers. [othersAfter] is an Int (5, 10, 15, 20) or [NEVER]. */
    data class State(val ringFirst: String, val othersAfter: Any, val devices: List<Device>)

    data class Row(val label: String, val value: String, val secondary: String, val more: Boolean)

    fun isValidRingFirst(value: String?): Boolean {
        if (value == null) return false
        return CLASS_OR_ALL.matches(value) || DEVICE.matches(value)
    }

    fun isValidOthersAfter(value: Any?): Boolean {
        return when (value) {
            is Int -> value == 5 || value == 10 || value == 15 || value == 20
            is String -> value == NEVER
            else -> false
        }
    }

    fun isValidDeviceId(id: String?): Boolean = id != null && UUID_ONLY.matches(id)

    /** Drops entries the list can't show: no id, or a class this version doesn't know. */
    fun usable(devices: List<Device>): List<Device> =
        devices.filter { it.id.isNotEmpty() && it.deviceClass in CLASSES }

    fun label(device: Device): String {
        if (device.thisDevice) return THIS[device.deviceClass] ?: "This device"
        return device.name.ifEmpty { FALLBACK[device.deviceClass] ?: "Device" }
    }

    private fun valueOf(device: Device) = DEVICE_PREFIX + device.id

    private fun sameDevice(value: String, device: Device) = value.equals(valueOf(device), ignoreCase = true)

    /** The rows of the picker, in order; rows with [Row.more] go under "More options". */
    fun rows(ringFirst: String, all: List<Device>): List<Row> {
        val devices = usable(all)
        val out = arrayListOf(Row(LABEL_ALL, ALL, "", false))
        val self = devices.firstOrNull { it.thisDevice }
        val others = devices.filter { it !== self }.sortedWith(
            compareBy<Device> { CLASSES.indexOf(it.deviceClass) }
                .thenBy { label(it).lowercase() }
                .thenBy { it.id }
        )
        for (device in listOfNotNull(self) + others) {
            out.add(Row(label(device), valueOf(device), if (device.online) "" else NOT_CONNECTED, false))
        }
        if (ringFirst.startsWith(DEVICE_PREFIX) && devices.none { sameDevice(ringFirst, it) }) {
            out.add(Row(LABEL_MISSING, ringFirst, "", false))
        }
        for (c in CLASSES) {
            if (devices.count { it.deviceClass == c } >= 2 || ringFirst == c) {
                out.add(Row(ANY.getValue(c), c, "", true))
            }
        }
        return out
    }

    /** "More options" starts open when the saved choice is a class. */
    fun moreExpanded(ringFirst: String) = ringFirst in CLASSES

    /** The delay choice only means something when one device or class rings first. */
    fun delayEnabled(ringFirst: String) = ringFirst != ALL

    private fun join(parts: List<String>): String =
        if (parts.size == 1) parts[0] else parts.dropLast(1).joinToString(", ") + " and " + parts.last()

    /** The one line under the picker, e.g. "Your laptop rings first. Your phone and desk phone join after 5 seconds." */
    fun explain(ringFirst: String, othersAfter: Any, all: List<Device>): String {
        val devices = usable(all)
        if (ringFirst == ALL) return "All your devices ring at the same time."
        val preferred: List<Device>
        val subject: String
        val plural: Boolean
        if (ringFirst.startsWith(DEVICE_PREFIX)) {
            preferred = devices.filter { sameDevice(ringFirst, it) }
            if (preferred.isEmpty()) {
                return "The device you picked isn't registered now, so all your devices ring at the same time."
            }
            subject = label(preferred[0])
            plural = false
        } else {
            val noun = NOUN[ringFirst] ?: return "All your devices ring at the same time."
            preferred = devices.filter { it.deviceClass == ringFirst }
            when {
                preferred.isEmpty() ->
                    return "No $noun is registered now, so all your devices ring at the same time."
                preferred.size == 1 -> {
                    subject = (if (preferred[0].thisDevice) "This " else "Your ") + noun
                    plural = false
                }
                else -> {
                    subject = "Your ${noun}s"
                    plural = true
                }
            }
        }
        if (preferred.none { it.online }) {
            return "$subject ${if (plural) "aren't" else "isn't"} connected now, so all your devices ring at the same time."
        }
        val others = devices.filter { d -> preferred.none { it === d } }
        val first = "$subject ${if (plural) "ring" else "rings"} first."
        if (others.isEmpty()) return "$first You have no other devices registered now."
        val parts = CLASSES.mapNotNull { c ->
            val k = others.count { it.deviceClass == c }
            if (k == 0) null else NOUN.getValue(c) + if (k > 1) "s" else ""
        }
        val who = "Your " + join(parts)
        val one = others.size == 1
        return if (othersAfter == NEVER) {
            "$first $who ${if (one) "rings" else "ring"} only if ${if (plural) "they aren't" else "it isn't"} connected."
        } else {
            "$first $who ${if (one) "joins" else "join"} after $othersAfter seconds."
        }
    }

    /**
     * The inline line after a failed save. [httpCode]: null = no answer (network, timeout), 0 = an answer the app
     * can't use, else the HTTP status.
     */
    fun saveErrorText(httpCode: Int?): String = when (httpCode) {
        null -> "Couldn't save. Check your connection and try again."
        0 -> "Couldn't save: unexpected answer from the server."
        400 -> "The server didn't accept this choice."
        401, 403 -> "This device isn't allowed to change this setting."
        409 -> "Your administrator set up ringing for this extension, so it can't be changed here."
        429 -> "Too many changes. Try again in a minute."
        else -> "Couldn't save (error $httpCode). Try again later."
    }

    const val LOAD_ERROR = "Couldn't load your devices."

    /** The name is set with the same URL plus action=name (the provisioned URL already has a query string). */
    fun nameUrl(url: String): String = url + (if (url.contains('?')) "&" else "?") + "action=name"

    /** Trimmed, inner whitespace collapsed, at most 40 characters (the PBX limit). */
    fun normalizeName(name: String): String {
        val collapsed = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
        if (collapsed.length <= 40) return collapsed
        // don't cut a surrogate pair in half
        var end = 40
        if (Character.isHighSurrogate(collapsed[end - 1])) end--
        return collapsed.substring(0, end).trimEnd()
    }

    /**
     * Token added to the User-Agent of tablets only ("an-dev/tablet"): registrations that go through the push proxy
     * reach the PBX without contact parameters but with the User-Agent, and the PBX counts Android as a phone
     * unless told otherwise. Phones keep their User-Agent as it was.
     */
    fun userAgentToken(deviceClass: String): String = if (deviceClass == "tablet") " an-dev/tablet" else ""

    /** Android has no tablet flag: a smallest width of 600 dp or more is a tablet (same rule as layouts). */
    fun deviceClassForSmallestWidth(smallestWidthDp: Int): String = if (smallestWidthDp >= 600) "tablet" else "phone"

    /**
     * Contact header parameters with an-dev set to [deviceClass], keeping any other parameter as it was.
     * Parameters are separated by ';' (liblinphone's contact_parameters format).
     */
    fun contactParametersWithDevice(existing: String?, deviceClass: String): String {
        val kept = existing.orEmpty().split(';').map { it.trim() }.filter {
            it.isNotEmpty() && !it.substringBefore('=').trim().equals("an-dev", ignoreCase = true)
        }
        return (kept + "an-dev=$deviceClass").joinToString(";")
    }
}
