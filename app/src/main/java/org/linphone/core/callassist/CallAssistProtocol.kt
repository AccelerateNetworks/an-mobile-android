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
package org.linphone.core.callassist

/**
 * Call assist rides SIP INFO inside the call, content type application/vnd.an-assist+json, both ways.
 * The PBX (an-callassist) sends captions, menu options and Hold For Me states; the app asks it to start/stop.
 */
object CallAssistProtocol {
    const val CONTENT_TYPE = "application"
    const val CONTENT_SUBTYPE = "vnd.an-assist+json"

    const val ASSIST_START = """{"type":"assist","action":"start"}"""
    const val ASSIST_STOP = """{"type":"assist","action":"stop"}"""
    const val HOLD_FOR_ME_ON = """{"type":"holdforme","action":"on"}"""
    const val HOLD_FOR_ME_OFF = """{"type":"holdforme","action":"off"}"""

    fun isAssistContent(type: String?, subtype: String?): Boolean {
        return type.equals(CONTENT_TYPE, ignoreCase = true) &&
            subtype.equals(CONTENT_SUBTYPE, ignoreCase = true)
    }

    /** Null when the body isn't JSON or isn't an event we know. */
    fun parse(body: String?): AssistEvent? {
        if (body.isNullOrBlank()) return null
        val root = try {
            MiniJson.parse(body)
        } catch (_: MiniJson.ParseException) {
            return null
        } as? Map<*, *> ?: return null

        return when (root["type"] as? String) {
            "started" -> AssistEvent.Started
            "stopped" -> AssistEvent.Stopped(root["reason"] as? String ?: "")
            "caption" -> {
                val text = root["text"] as? String ?: return null
                AssistEvent.Caption(
                    text = text.trim(),
                    start = (root["start"] as? Double),
                    end = (root["end"] as? Double),
                    partial = root["partial"] == true
                )
            }
            "menu" -> {
                val options = (root["options"] as? List<*>).orEmpty().mapNotNull { item ->
                    val o = item as? Map<*, *> ?: return@mapNotNull null
                    val digit = o["digit"] as? String ?: return@mapNotNull null
                    if (digit.length != 1 || digit[0] !in DTMF_KEYS) return@mapNotNull null
                    MenuOption(digit[0], (o["label"] as? String).orEmpty().trim())
                }
                AssistEvent.Menu(options, (root["pressed"] as? String)?.firstOrNull())
            }
            "hold" -> {
                // An unknown state still proves the server is listening (heartbeat), it just changes nothing on screen
                AssistEvent.Hold(
                    state = HoldState.fromWire(root["state"] as? String),
                    reason = root["reason"] as? String,
                    heartbeat = root["heartbeat"] == true,
                    text = root["text"] as? String
                )
            }
            else -> null
        }
    }

    private const val DTMF_KEYS = "0123456789*#ABCD"
}

data class MenuOption(val digit: Char, val label: String)

enum class HoldState(val wire: String) {
    ON_HOLD("on_hold"),
    LISTENING("listening"),
    IVR("ivr"),
    MUSIC("music"),
    ASSISTANT("assistant"),
    PERSON("person"),
    OFF("off"),
    FAILED("failed");

    companion object {
        fun fromWire(value: String?): HoldState? = entries.firstOrNull { it.wire == value }
    }
}

sealed class AssistEvent {
    data object Started : AssistEvent()

    data class Stopped(val reason: String) : AssistEvent()

    /** A partial line replaces the open line; a final one closes it. */
    data class Caption(val text: String, val start: Double?, val end: Double?, val partial: Boolean) : AssistEvent()

    /** Replaces all buttons; an empty list clears them. */
    data class Menu(val options: List<MenuOption>, val pressed: Char?) : AssistEvent()

    data class Hold(val state: HoldState?, val reason: String?, val heartbeat: Boolean, val text: String?) : AssistEvent()
}
