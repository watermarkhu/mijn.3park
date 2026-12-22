package com.watermarkhu.mijn3park

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlateThemesTest {

    @Test
    fun defaultThemeIsDutch() {
        assertEquals("nl", PlateThemes.DEFAULT_ID)
        assertEquals("nl", PlateThemes.default.id)
        assertEquals("nl", PlateThemes.find(null).id)
        assertEquals("nl", PlateThemes.find("not-a-theme").id)
        assertEquals("nl", PlateThemes.find("nl").id)
    }

    @Test
    fun catalogContainsNonePlusAllEuropeanCountriesAndKosovo() {
        assertEquals(46, PlateThemes.all.size)
        assertEquals(45, PlateThemes.countries.size)
        assertTrue(PlateThemes.all.first() === PlateThemes.none)
        assertTrue(PlateThemes.all.containsAll(PlateThemes.countries))

        val ids = PlateThemes.all.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(PlateThemes.countries.all { it.region != null })
        assertEquals(45, PlateThemes.countries.map { it.region }.toSet().size)
        assertNotNull(PlateThemes.countries.firstOrNull { it.region == "XK" })
    }

    @Test
    fun noneUsesMaterialColorsAndNoBands() {
        val none = PlateThemes.none
        assertTrue(none.isMaterial)
        assertNull(none.region)
        assertNull(none.leftBand)
        assertNull(none.rightBand)
        assertFalse(PlateThemes.default.isMaterial)
    }

    @Test
    fun netherlandsKeepsItsExistingLook() {
        val nl = PlateThemes.find("nl")
        assertEquals("NL", nl.leftBand?.text)
        assertEquals(0xFFF6B600.toInt(), nl.background)
        assertEquals(0xFF0F0F0F.toInt(), nl.foreground)
        assertEquals(0x80663D00.toInt(), nl.hint)
        assertEquals(0xFF003399.toInt(), nl.leftBand?.color)
        assertNull(nl.rightBand)
    }

    @Test
    fun nationalVariationsAreRepresented() {
        val belgium = PlateThemes.find("be")
        assertEquals("B", belgium.leftBand?.text)
        assertEquals(0xFFC8102E.toInt(), belgium.foreground)

        val france = PlateThemes.find("fr")
        assertEquals("F", france.leftBand?.text)
        assertNotNull(france.rightBand)
        assertTrue(france.rightBand?.text.isNullOrEmpty())

        val portugal = PlateThemes.find("pt")
        assertNotNull(portugal.rightBand)
        assertEquals(0xFFFFD700.toInt(), portugal.rightBand?.color)

        val russia = PlateThemes.find("ru")
        assertNull(russia.leftBand)
        assertEquals("RUS", russia.rightBand?.text)

        val uk = PlateThemes.find("gb")
        assertEquals("UK", uk.leftBand?.text)
        assertEquals(0xFFFFDD00.toInt(), uk.background)

        val ukraine = PlateThemes.find("ua")
        assertEquals(0xFFFFD700.toInt(), ukraine.leftBand?.textColor)

        val luxembourg = PlateThemes.find("lu")
        assertEquals(0xFFFFE600.toInt(), luxembourg.background)

        val liechtenstein = PlateThemes.find("li")
        assertEquals(0xFF000000.toInt(), liechtenstein.background)
        assertEquals(0xFFFFFFFF.toInt(), liechtenstein.foreground)
    }

    @Test
    fun everyCountryHasBandsOrCodeAndVisibleContrast() {
        PlateThemes.countries.forEach { theme ->
            assertFalse("${theme.id} should not be material", theme.isMaterial)
            assertTrue("${theme.id} should have at least one band", theme.leftBand != null || theme.rightBand != null)
            assertTrue("${theme.id} should have a code", !theme.leftBand?.text.isNullOrBlank() || !theme.rightBand?.text.isNullOrBlank())
            assertTrue("${theme.id} foreground differs from background", theme.foreground != theme.background)
            assertTrue("${theme.id} border differs from background", theme.border != theme.background)
            val bandColor = theme.leftBand?.color ?: theme.rightBand?.color
            assertNotNull("${theme.id} has a band colour", bandColor)
            assertTrue("${theme.id} has a visible band colour", (bandColor ?: 0) != 0)
        }
    }
}
