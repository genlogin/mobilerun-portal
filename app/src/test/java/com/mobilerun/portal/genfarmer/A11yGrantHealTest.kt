package com.mobilerun.portal.genfarmer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class A11yGrantHealTest {
    private val pkg = "com.genfarmer.llmagent"
    private val ours = "$pkg/com.mobilerun.portal.service.MobilerunAccessibilityService"

    @Test
    fun otherServices_keepsOnlyOtherApps() {
        assertEquals(emptyList<String>(), A11yGrantHeal.otherServices(null, pkg))
        assertEquals(emptyList<String>(), A11yGrantHeal.otherServices("null", pkg))
        assertEquals(emptyList<String>(), A11yGrantHeal.otherServices(ours, pkg))
        assertEquals(listOf("com.x/.Talk"), A11yGrantHeal.otherServices("com.x/.Talk:$ours", pkg))
    }

    @Test
    fun shouldHeal_connectedPhoneWithoutRomFlag() {
        assertTrue(A11yGrantHeal.shouldHeal(null, reverseConnectionEnabled = true, noA11yMode = false))
        assertFalse(A11yGrantHeal.shouldHeal(null, reverseConnectionEnabled = false, noA11yMode = false))
    }

    @Test
    fun shouldHeal_respectsRomFlagAndNoA11yMode() {
        assertTrue(A11yGrantHeal.shouldHeal("full", reverseConnectionEnabled = false, noA11yMode = false))
        assertFalse(A11yGrantHeal.shouldHeal("0", reverseConnectionEnabled = true, noA11yMode = false))
        assertFalse(A11yGrantHeal.shouldHeal("1", reverseConnectionEnabled = true, noA11yMode = true))
    }
}
