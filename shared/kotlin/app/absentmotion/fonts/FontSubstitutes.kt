package app.absentmotion.fonts

/**
 * Open lookalikes for well-known commercial faces that cannot be downloaded
 * from Google Fonts, Fontsource or Fontshare. Matching is deliberately fuzzy:
 * people type "Dear Jane", "DearJane" or "dear jane font".
 */
object FontSubstitutes {
    private data class Match(val names: List<String>, val open: List<String>)

    private val matches = listOf(
        Match(listOf("dearjane", "dear jane"), listOf("Dancing Script", "Great Vibes", "Parisienne")),
        Match(listOf("thesignature", "the signature"), listOf("Allura", "Alex Brush", "Sacramento")),
        Match(listOf("brittany", "brittneysignature"), listOf("Parisienne", "Pinyon Script", "Italianno")),
        Match(listOf("autumnin"), listOf("Dancing Script", "Sacramento", "Allura")),
        Match(listOf("helveticaneue", "helvetica"), listOf("Inter", "Roboto", "Open Sans")),
        Match(listOf("futura"), listOf("Jost", "Poppins", "Montserrat")),
        Match(listOf("gotham"), listOf("Montserrat", "Raleway", "Manrope")),
        Match(listOf("avantgarde", "avant garde"), listOf("Montserrat", "Jost", "Urbanist")),
        Match(listOf("trajan"), listOf("Cinzel", "Cormorant Garamond", "Playfair Display")),
        Match(listOf("garamond"), listOf("EB Garamond", "Cormorant Garamond", "Libre Baskerville")),
        Match(listOf("timesnewroman"), listOf("Tinos", "Libre Baskerville", "Source Serif 4")),
        Match(listOf("couriernew"), listOf("Cousine", "Courier Prime", "IBM Plex Mono")),
        Match(listOf("impact"), listOf("Anton", "Bebas Neue", "Oswald")),
        Match(listOf("comicsans"), listOf("Comic Neue", "Patrick Hand", "Kalam")),
        Match(listOf("bauhaus"), listOf("Poppins", "Jost", "Quicksand")),
        Match(listOf("copperplate"), listOf("Cinzel", "Marcellus", "Cormorant SC")),
    )

    fun suggest(query: String): List<String> {
        val key = query.lowercase().filter { it.isLetterOrDigit() }
        if (key.length < 3) return emptyList()
        return matches.firstOrNull { match ->
            match.names.any { name ->
                val clean = name.filter { it.isLetterOrDigit() }
                key == clean || key.length >= 5 && (key.contains(clean) || clean.contains(key))
            }
        }?.open.orEmpty()
    }

    fun isCommercial(query: String): Boolean = suggest(query).isNotEmpty()
}
