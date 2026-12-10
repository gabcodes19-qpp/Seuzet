package app.absentmotion.fonts

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FontProvidersTest {
    private val fontsource = """[
        {"id":"roboto","family":"Roboto","subsets":["latin","cyrillic"],"weights":["100","400","900"],
         "styles":["normal","italic"],"defSubset":"latin","category":"sans-serif"},
        {"id":"dancing-script","family":"Dancing Script","subsets":["latin"],"weights":["500"],
         "styles":["normal"],"defSubset":"latin","category":"handwriting"}
    ]"""

    private val fontshare = """{"fonts":[
        {"name":"Satoshi","slug":"satoshi","category":"sans-serif","script":"latin","styles":[
            {"weight":{"number":400},"is_italic":false,"is_variable":false,"file":"//cdn.fontshare.com/wf/one/Satoshi-Regular"},
            {"weight":{"number":700},"is_italic":true,"is_variable":false,"file":"//cdn.fontshare.com/wf/two/Satoshi-BoldItalic"},
            {"weight":{"number":0},"is_italic":false,"is_variable":true,"file":"https://cdn.fontshare.com/wf/three/Satoshi-Variable"}
        ]}
    ]}"""

    @Test fun fontsourceCatalogueKeepsStylesSubsetsAndDirectIds() {
        val families = FontProviders.parse(FontProvider.Fontsource, fontsource)
        assertEquals(listOf("Roboto", "Dancing Script"), families.map { it.family })
        val roboto = families.first()
        assertEquals(FontName.FONTSOURCE, roboto.source)
        assertEquals("roboto", roboto.id)
        assertEquals(1, roboto.category)
        assertEquals(setOf(100, 400, 900), roboto.weights)
        assertEquals(setOf(100, 400, 900), roboto.italics)
        assertEquals(setOf("latin", "cyrillic"), roboto.subsets)
        assertEquals("latin", roboto.subset)
        assertEquals(setOf(22, 7), roboto.languages)
        assertEquals(4, families.last().category)
    }

    @Test fun fontshareCatalogueReadsNestedStylesAndNormalisesUrls() {
        val family = FontProviders.parse(FontProvider.Fontshare, fontshare).single()
        assertEquals("Satoshi", family.family)
        assertEquals(FontName.FONTSHARE, family.source)
        assertEquals("satoshi", family.id)
        assertEquals(setOf(400), family.weights)
        assertEquals(setOf(700), family.italics)
        assertEquals(listOf(400, 700, 400), family.styles.map { it.weight })
        assertEquals(listOf(false, true, false), family.styles.map { it.italic })
        assertTrue(family.styles.first().url.startsWith("https://"))
        assertEquals("https://cdn.fontshare.com/wf/three/Satoshi-Variable", family.styles.last().url)
        assertEquals(setOf(22, 23), family.languages)
    }

    @Test fun slimCacheRoundTripsEveryProviderField() {
        val original = FontProviders.parse(FontProvider.Fontshare, fontshare)
        val text = FontProviders.slim(FontProvider.Fontshare, original)
        val restored = FontProviders.parse(FontProvider.Fontshare, text)
        assertEquals(original, restored)
    }

    @Test fun savedFamilyMetadataRoundTrips() {
        val original = FontProviders.parse(FontProvider.Fontsource, fontsource).first()
        val meta = FontProviders.storeFamily(original)
        assertEquals(original, FontProviders.readFamily(meta))
        // Metadata written by newer builds can be read with an explicit source.
        val objectWithoutSource = JSONObject(meta.toString()).apply { remove("source") }
        assertEquals(original, FontProviders.readFamily(objectWithoutSource, FontName.FONTSOURCE))
        assertNull(FontProviders.readFamily(JSONObject().put("category", 1)))
    }

    @Test fun subsetMatchingFollowsTheProjectText() {
        val subsets = setOf("latin", "cyrillic", "japanese")
        assertEquals("latin", FontProviders.subsetFor("Hello", subsets, "latin"))
        assertEquals("cyrillic", FontProviders.subsetFor("Привет", subsets, "latin"))
        assertEquals("japanese", FontProviders.subsetFor("こんにちは", subsets, "latin"))
        assertEquals("latin", FontProviders.subsetFor("", subsets, "latin"))
        assertEquals("cyrillic", FontProviders.subsetFor(null, setOf("cyrillic"), "latin"))
        assertEquals("latin", FontProviders.subsetFor("Hello", emptySet(), "latin"))
    }

    @Test fun fontshareLinksGetTheirMissingExtensionsBack() {
        assertEquals(
            listOf("https://cdn.fontshare.com/a/Bold.ttf", "https://cdn.fontshare.com/a/Bold.woff2"),
            FontProviders.fileVariants("https://cdn.fontshare.com/a/Bold"),
        )
        assertEquals(
            listOf("https://cdn.fontshare.com/a/Bold.ttf", "https://cdn.fontshare.com/a/Bold.woff2"),
            FontProviders.fileVariants("https://cdn.fontshare.com/a/Bold.woff2"),
        )
    }

    @Test fun providerNamesSurviveSerialisation() {
        val font = FontName(FontName.FONTSHARE, "Satoshi", 700, italic = true)
        assertEquals("fontshare?name=Satoshi&weight=700&italic=1", font.xml)
        assertEquals(font, FontName.parse(font.xml))
        val source = FontName(FontName.FONTSOURCE, "Dancing Script", 500)
        assertEquals(source, FontName.parse(source.xml))
        assertTrue(FontProvider.of(FontName.FONTSOURCE) == FontProvider.Fontsource)
        assertTrue(FontProvider.of("imported") == null)
    }
}
