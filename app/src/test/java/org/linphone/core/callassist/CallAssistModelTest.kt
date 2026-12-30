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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAssistProtocolTest {
    @Test
    fun `parses the events the PBX sends, as it escapes them`() {
        // an-callassist escapes quotes, apostrophes and backslashes as \u escapes so FreeSWITCH keeps them
        val caption = CallAssistProtocol.parse(
            """{"type":"caption","text":"For billing press 2. It\u0027s \u0022easy\u0022","start":3.12,"end":5.4}"""
        )
        assertEquals(AssistEvent.Caption("For billing press 2. It's \"easy\"", 3.12, 5.4, false), caption)

        val partial = CallAssistProtocol.parse("""{"type":"caption","text":"For tech","start":7.0,"partial":true}""")
        assertEquals(AssistEvent.Caption("For tech", 7.0, null, true), partial)

        assertEquals(AssistEvent.Started, CallAssistProtocol.parse("""{"type":"started"}"""))
        assertEquals(AssistEvent.Stopped("unavailable"), CallAssistProtocol.parse("""{"type":"stopped","reason":"unavailable"}"""))
    }

    @Test
    fun `menu options keep their order and drop junk digits`() {
        val menu = CallAssistProtocol.parse(
            """{"type":"menu","options":[{"digit":"2","label":"Billing"},{"digit":"10","label":"x"},{"digit":"#","label":"Repeat"},{"label":"no digit"}]}"""
        )
        assertEquals(
            AssistEvent.Menu(listOf(MenuOption('2', "Billing"), MenuOption('#', "Repeat")), null),
            menu
        )
        assertEquals(
            AssistEvent.Menu(emptyList(), '3'),
            CallAssistProtocol.parse("""{"type":"menu","options":[],"pressed":"3"}""")
        )
    }

    @Test
    fun `hold states, heartbeats and unknown states`() {
        assertEquals(
            AssistEvent.Hold(HoldState.MUSIC, null, true, null),
            CallAssistProtocol.parse("""{"type":"hold","state":"music","heartbeat":true}""")
        )
        assertEquals(
            AssistEvent.Hold(HoldState.FAILED, "no_audio", false, null),
            CallAssistProtocol.parse("""{"type":"hold","state":"failed","reason":"no_audio"}""")
        )
        assertEquals(
            AssistEvent.Hold(HoldState.PERSON, null, false, "Hi, this is Sam"),
            CallAssistProtocol.parse("""{"type":"hold","state":"person","text":"Hi, this is Sam"}""")
        )
        assertEquals(
            AssistEvent.Hold(null, null, true, null),
            CallAssistProtocol.parse("""{"type":"hold","state":"something_new","heartbeat":true}""")
        )
    }

    @Test
    fun `bad bodies are ignored`() {
        assertNull(CallAssistProtocol.parse(null))
        assertNull(CallAssistProtocol.parse(""))
        assertNull(CallAssistProtocol.parse("not json"))
        assertNull(CallAssistProtocol.parse("""{"type":"caption"}"""))
        assertNull(CallAssistProtocol.parse("""{"type":"caption","text":"x""""))
        assertNull(CallAssistProtocol.parse("""["started"]"""))
        assertNull(CallAssistProtocol.parse("""{"type":"something"}"""))
        assertNull(CallAssistProtocol.parse("""{"type":"started"} trailing"""))
    }

    @Test
    fun `content type check`() {
        assertTrue(CallAssistProtocol.isAssistContent("application", "vnd.an-assist+json"))
        assertTrue(CallAssistProtocol.isAssistContent("Application", "VND.AN-ASSIST+JSON"))
        assertFalse(CallAssistProtocol.isAssistContent("application", "dtmf-relay"))
        assertFalse(CallAssistProtocol.isAssistContent(null, null))
    }

    @Test
    fun `json reader handles unicode, nesting and numbers`() {
        assertEquals(
            mapOf("a" to listOf(1.0, -2.5, 3e2), "b" to mapOf("c" to null, "d" to true), "e" to "caf\u00e9 \ud83d\ude00"),
            MiniJson.parse("""{"a":[1,-2.5,3e2],"b":{"c":null,"d":true},"e":"caf\u00e9 \ud83d\ude00"}""")
        )
        assertEquals("\"a\\\"b\\n\"", MiniJson.quote("a\"b\n"))
    }
}

class CallAssistModelTest {
    private fun started(): CallAssistModel {
        val m = CallAssistModel()
        assertEquals(listOf(CallAssistProtocol.ASSIST_START), m.start(0).send)
        m.onEvent(AssistEvent.Started, 500)
        assertEquals(AssistStatus.ACTIVE, m.state.status)
        return m
    }

    private fun caption(text: String, partial: Boolean = false) = AssistEvent.Caption(text, 0.0, null, partial)

    private fun hold(state: HoldState?, heartbeat: Boolean = false, reason: String? = null) =
        AssistEvent.Hold(state, reason, heartbeat, null)

    @Test
    fun `no started within 6 s means unavailable, and a late started still works`() {
        val m = CallAssistModel()
        m.start(1_000)
        assertTrue(m.needsTicks)
        m.onTick(6_999)
        assertEquals(AssistStatus.STARTING, m.state.status)
        m.onTick(7_000)
        assertEquals(AssistStatus.UNAVAILABLE, m.state.status)
        assertTrue(m.state.panelVisible)
        assertFalse(m.needsTicks)
        // closing it still tells the server, in case it answers late
        val copy = CallAssistModel().also { it.start(0); it.onTick(6_000) }
        assertEquals(listOf(CallAssistProtocol.ASSIST_STOP), copy.stop().send)

        m.onEvent(AssistEvent.Started, 8_000)
        assertEquals(AssistStatus.ACTIVE, m.state.status)
    }

    @Test
    fun `stopped unavailable shows at once`() {
        val m = CallAssistModel()
        m.start(0)
        m.onEvent(AssistEvent.Stopped("unavailable"), 300)
        assertEquals(AssistStatus.UNAVAILABLE, m.state.status)
    }

    @Test
    fun `start twice sends start once`() {
        val m = CallAssistModel()
        assertEquals(1, m.start(0).send.size)
        assertEquals(0, m.start(10).send.size)
    }

    @Test
    fun `partial captions replace the open line, finals close it, three lines kept`() {
        val m = started()
        m.onEvent(caption("Thank you", partial = true), 1)
        m.onEvent(caption("Thank you for calling", partial = true), 2)
        assertEquals(listOf(CaptionLine("Thank you for calling", true)), m.state.captions)
        m.onEvent(caption("Thank you for calling Acme."), 3)
        assertEquals(listOf(CaptionLine("Thank you for calling Acme.", false)), m.state.captions)
        m.onEvent(caption("For billing", partial = true), 4)
        assertEquals(2, m.state.captions.size)
        m.onEvent(caption("For billing press 2."), 5)
        m.onEvent(caption("For support press 3."), 6)
        m.onEvent(caption("To repeat press star.", partial = true), 7)
        assertEquals(
            listOf("For billing press 2.", "For support press 3.", "To repeat press star."),
            m.state.captions.map { it.text }
        )
        // an empty partial just closes the open line
        m.onEvent(caption("", partial = true), 8)
        assertEquals(listOf("For billing press 2.", "For support press 3."), m.state.captions.map { it.text })
    }

    @Test
    fun `menu replaces all buttons and an empty menu clears them`() {
        val m = started()
        m.onEvent(AssistEvent.Menu(listOf(MenuOption('2', "Billing"), MenuOption('3', "Support")), null), 1)
        assertEquals(2, m.state.menu.size)
        m.onEvent(AssistEvent.Menu(listOf(MenuOption('1', "English")), null), 2)
        assertEquals(listOf(MenuOption('1', "English")), m.state.menu)
        m.onEvent(AssistEvent.Menu(emptyList(), '1'), 3)
        assertTrue(m.state.menu.isEmpty())
    }

    @Test
    fun `hold for me only works once assist is running`() {
        val m = CallAssistModel()
        assertTrue(m.setHoldForMe(true, 0).send.isEmpty())
        m.start(0)
        assertTrue(m.setHoldForMe(true, 0).send.isEmpty())
        m.onEvent(AssistEvent.Started, 1)
        assertEquals(listOf(CallAssistProtocol.HOLD_FOR_ME_ON), m.setHoldForMe(true, 2).send)
        assertTrue(m.state.holdForMe)
        assertNull(m.state.holdState)
        assertEquals(listOf(CallAssistProtocol.HOLD_FOR_ME_OFF), m.setHoldForMe(false, 3).send)
        assertFalse(m.state.holdForMe)
    }

    @Test
    fun `a person alerts once and stops the heartbeat watchdog`() {
        val m = started()
        m.setHoldForMe(true, 1_000)
        m.onEvent(hold(HoldState.ON_HOLD), 1_100)
        m.onEvent(hold(HoldState.MUSIC, heartbeat = true), 11_000)
        assertEquals(HoldState.MUSIC, m.state.holdState)
        val step = m.onEvent(AssistEvent.Hold(HoldState.PERSON, null, false, "Hi, this is Sam"), 20_000)
        assertEquals(listOf(AssistAlert.PERSON), step.alerts)
        assertFalse(m.state.holdForMe)
        assertEquals(HoldState.PERSON, m.state.holdState)
        assertFalse(m.needsTicks)
        // no "stopped listening" 25 s later
        assertTrue(m.onTick(60_000).alerts.isEmpty())
    }

    @Test
    fun `failed alerts on the way in only, and recovery clears it`() {
        val m = started()
        m.setHoldForMe(true, 0)
        assertEquals(listOf(AssistAlert.STOPPED_LISTENING), m.onEvent(hold(HoldState.FAILED, reason = "no_audio"), 5_000).alerts)
        assertTrue(m.state.stoppedListening)
        assertTrue(m.onEvent(hold(HoldState.FAILED, heartbeat = true), 15_000).alerts.isEmpty())
        m.onEvent(hold(HoldState.MUSIC), 16_000)
        assertFalse(m.state.stoppedListening)
        assertEquals(listOf(AssistAlert.STOPPED_LISTENING), m.onEvent(hold(HoldState.FAILED), 17_000).alerts)
    }

    @Test
    fun `no heartbeat for 25 s alerts and turns hold for me off`() {
        val m = started()
        m.setHoldForMe(true, 0)
        m.onEvent(hold(HoldState.ON_HOLD), 100)
        m.onEvent(hold(null, heartbeat = true), 10_000) // unknown state still counts as a heartbeat
        assertTrue(m.onTick(34_999).alerts.isEmpty())
        val step = m.onTick(35_000)
        assertEquals(listOf(AssistAlert.STOPPED_LISTENING), step.alerts)
        assertEquals(listOf(CallAssistProtocol.HOLD_FOR_ME_OFF), step.send)
        assertFalse(m.state.holdForMe)
        assertTrue(m.state.stoppedListening)
        assertTrue(m.onTick(70_000).alerts.isEmpty())
    }

    @Test
    fun `server turning hold for me off keeps its reason, and stopped while waiting alerts`() {
        val m = started()
        m.setHoldForMe(true, 0)
        m.onEvent(hold(HoldState.OFF, reason = "you_spoke"), 1)
        assertFalse(m.state.holdForMe)
        assertEquals("you_spoke", m.state.holdOffReason)
        assertTrue(m.onEvent(AssistEvent.Stopped("error"), 2).alerts.isEmpty())

        val n = started()
        n.setHoldForMe(true, 0)
        assertEquals(listOf(AssistAlert.STOPPED_LISTENING), n.onEvent(AssistEvent.Stopped("error"), 1).alerts)
        assertEquals(AssistStatus.UNAVAILABLE, n.state.status)
    }

    @Test
    fun `stop and call end forget everything, late events are dropped`() {
        val m = started()
        m.onEvent(caption("Hello"), 1)
        assertEquals(listOf(CallAssistProtocol.ASSIST_STOP), m.stop().send)
        assertEquals(CallAssistState(), m.state)
        m.onEvent(caption("late"), 2)
        assertEquals(CallAssistState(), m.state)
        assertTrue(m.stop().send.isEmpty())

        val n = started()
        n.setHoldForMe(true, 0)
        n.callEnded()
        assertFalse(n.state.holdForMe)
        assertFalse(n.state.panelVisible)
    }
}
