package app.absentmotion.fonts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FontSubstitutesTest {
    @Test fun commercialScriptFacesGetOpenLookalikes() {
        assertEquals(listOf("Dancing Script", "Great Vibes", "Parisienne"), FontSubstitutes.suggest("Dear Jane"))
        assertEquals(listOf("Dancing Script", "Great Vibes", "Parisienne"), FontSubstitutes.suggest("dearjane"))
        assertEquals(listOf("Allura", "Alex Brush", "Sacramento"), FontSubstitutes.suggest("The Signature"))
        assertTrue(FontSubstitutes.suggest("Brittany Signature").isNotEmpty())
    }

    @Test fun matchingIgnoresCaseSpacesAndPunctuation() {
        assertEquals(FontSubstitutes.suggest("Helvetica Neue"), FontSubstitutes.suggest("helveticaneue"))
        assertEquals(FontSubstitutes.suggest("Times New Roman"), FontSubstitutes.suggest("times-new-roman"))
    }

    @Test fun openFamiliesAreNotReportedAsCommercial() {
        assertTrue(FontSubstitutes.suggest("Roboto").isEmpty())
        assertTrue(FontSubstitutes.suggest("Dancing Script").isEmpty())
        assertTrue(FontSubstitutes.suggest("Great Vibes").isEmpty())
        assertTrue(FontSubstitutes.suggest("Bebas Neue").isEmpty())
        assertTrue(FontSubstitutes.suggest("ab").isEmpty())
    }
}
