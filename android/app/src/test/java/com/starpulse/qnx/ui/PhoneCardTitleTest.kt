package com.starpulse.qnx.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneCardTitleTest {
    @Test
    fun prefersDeviceNameOverModel() {
        assertEquals(
            "From your phone (Pixel 10)",
            formatPhoneCardTitle("Pixel 10", "some-model"),
        )
    }

    @Test
    fun fallsBackToModelWhenDeviceNameBlank() {
        assertEquals("From your phone (Pixel 10)", formatPhoneCardTitle("  ", "Pixel 10"))
        assertEquals("From your phone (Pixel 10)", formatPhoneCardTitle(null, "Pixel 10"))
        assertEquals("From your phone (Pixel 10)", formatPhoneCardTitle("", " Pixel 10 "))
    }

    @Test
    fun bareTitleWhenBothBlank() {
        assertEquals("From your phone", formatPhoneCardTitle(null, null))
        assertEquals("From your phone", formatPhoneCardTitle("", "  "))
        assertEquals("From your phone", formatPhoneCardTitle("   ", null))
    }
}
