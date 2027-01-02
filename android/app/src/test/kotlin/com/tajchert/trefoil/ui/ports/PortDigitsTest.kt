package com.tajchert.trefoil.ui.ports

import org.junit.Assert.assertEquals
import org.junit.Test

class PortDigitsTest {
    @Test fun decimalDigitsOfAnyScriptBecomeAPort() {
        assertEquals("3000", portDigits("۳۰۰۰"))
        assertEquals("5173", portDigits("٥١٧٣"))
        assertEquals("8080", portDigits("８０８०"))
        assertEquals(8080, parsePortInput(portDigits("८०८०")))
    }

    @Test fun everythingElseIsDroppedAndTheFieldStaysFiveDigits() {
        assertEquals("80", portDigits("8 a-0²"))
        assertEquals("12345", portDigits("1234567"))
    }
}
