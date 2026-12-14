package com.nuvio.app.livetv.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class VodCountryTest {
    @Test
    fun countryTagInFrontOfAGroup() {
        assertEquals("NL", vodCountryOf("NL | NETFLIX KIDS"))
        assertEquals("NL", vodCountryOf("NL | ALL"))
        assertEquals("PT", vodCountryOf("PT | NETFLIX"))
        assertEquals("EXYU", vodCountryOf("EX-YU | PARTIZANSKI"))
        assertEquals("EXYU", vodCountryOf("EXYU | ANIME FILMOVI"))
        assertEquals("UK", vodCountryOf("UK: MOVIES"))
        assertEquals("", vodCountryOf("Movies 2024"))
    }
}
