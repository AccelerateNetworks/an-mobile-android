package org.linphone.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpstreamServiceUrisTest {
    @Test
    fun readsTheHostOfSipUris() {
        assertEquals("sip.linphone.org", UpstreamServiceUris.sipUriDomain("sips:rls@sip.linphone.org"))
        assertEquals("sip.linphone.org", UpstreamServiceUris.sipUriDomain("sip:conference-factory@sip.linphone.org;transport=tls"))
        assertEquals("flexisip.example.com", UpstreamServiceUris.sipUriDomain("<sip:flexisip.example.com:5061;transport=tls>"))
        assertEquals("[2001:db8::1]", UpstreamServiceUris.sipUriDomain("sip:x@[2001:db8::1]:5060"))
        assertNull(UpstreamServiceUris.sipUriDomain(""))
        assertNull(UpstreamServiceUris.sipUriDomain(null))
    }

    @Test
    fun upstreamDomainsOnly() {
        assertTrue(UpstreamServiceUris.isUpstreamDomain("sip.linphone.org"))
        assertTrue(UpstreamServiceUris.isUpstreamDomain("LINPHONE.ORG."))
        assertFalse(UpstreamServiceUris.isUpstreamDomain("notlinphone.org"))
        assertFalse(UpstreamServiceUris.isUpstreamDomain("linphone.org.example.com"))
        assertFalse(UpstreamServiceUris.isUpstreamDomain(null))
    }

    @Test
    fun dropsUnlessAnAccountIsUpstream() {
        val pbx = listOf("northshoreseniorcenter.sip.callpipe.com")
        assertTrue(UpstreamServiceUris.shouldDrop("sip.linphone.org", pbx))
        assertTrue(UpstreamServiceUris.shouldDrop("sip.linphone.org", emptyList()))
        assertFalse(UpstreamServiceUris.shouldDrop("sip.linphone.org", pbx + "sip.linphone.org"))
        assertFalse(UpstreamServiceUris.shouldDrop("flexisip.callpipe.com", pbx))
        assertFalse(UpstreamServiceUris.shouldDrop(null, pbx))
    }
}
