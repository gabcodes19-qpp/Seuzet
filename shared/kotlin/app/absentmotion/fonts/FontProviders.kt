package app.absentmotion.fonts

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Extra open font libraries that can be browsed and downloaded from inside the
 * editor. Google keeps its own metadata endpoint (see [GoogleFonts]); the other
 * two expose small JSON catalogues that are cached on disk, so browsing works
 * again on the next launch and a downloaded font never needs the catalogue to
 * be opened.
 */
enum class FontProvider(val source: String) {
    Google(FontName.GOOGLE),
    Fontsource(FontName.FONTSOURCE),
    Fontshare(FontName.FONTSHARE);

    companion object {
        fun of(source: String): FontProvider? = entries.firstOrNull { it.source == source }
    }
}

object FontProviders {
    const val FONTSOURCE_URL = "https://api.fontsource.org/v1/fonts"
    const val FONTSHARE_URL = "https://api.fontshare.com/v2/fonts?limit=100"
    private const val MAX_AGE = 7L * 24 * 60 * 60 * 1000

    private val fontsourceSubsets = mapOf(
        "arabic" to 1, "bengali" to 3, "chinese-simplified" to 5, "chinese-traditional" to 6,
        "cyrillic" to 7, "cyrillic-ext" to 8, "devanagari" to 9, "greek" to 12, "greek-ext" to 13,
        "hebrew" to 16, "japanese" to 17, "korean" to 20, "latin" to 22, "latin-ext" to 23,
        "thai" to 31, "vietnamese" to 33,
    )

    private val fontshareScripts = mapOf(
        "latin" to 22, "latin-ext" to 23, "cyrillic" to 7, "greek" to 12, "devanagari" to 9,
    )

    fun category(value: String): Int = when (value.lowercase()) {
        "sans-serif", "sans serif", "sans" -> 1
        "serif", "slab-serif" -> 2
        "display", "other", "icons", "symbols" -> 3
        "handwriting", "handwritten", "script" -> 4
        "monospace", "mono" -> 5
        else -> 0
    }

    fun languages(value: Iterable<String>): Set<Int> = value.mapNotNull { fontsourceSubsets[it.lowercase()] }.toSet()

    fun parse(provider: FontProvider, text: String): List<GoogleFamily> = when (provider) {
        FontProvider.Google -> GoogleFonts.parse(text)
        FontProvider.Fontsource, FontProvider.Fontshare -> parseSlim(text) ?: when (provider) {
            FontProvider.Fontsource -> parseFontsource(text)
            else -> parseFontshare(text)
        }
    }.distinctBy { GoogleFonts.key(it.family) }

    /** Reads the compact cache written by [slim]. */
    private fun parseSlim(text: String): List<GoogleFamily>? = runCatching {
        val root = JSONObject(text.substring(text.indexOf('{')))
        val array = root.optJSONArray("fonts") ?: return null
        if (array.length() == 0) return null
        val first = array.optJSONObject(0) ?: return null
        if (!first.has("source") && !first.has("italics")) return null
        buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                readFamily(item)?.let(::add)
            }
        }
    }.getOrNull()

    private fun parseFontsource(text: String): List<GoogleFamily> = runCatching {
        val array = JSONArray(text.substring(text.indexOf('[').coerceAtLeast(0)))
        buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val family = item.optString("family").trim().takeIf { it.isNotEmpty() } ?: continue
                val weights = item.optJSONArray("weights").strings().mapNotNull { it.toIntOrNull()?.takeIf { w -> w in 100..900 } }.toSet()
                val styles = item.optJSONArray("styles").strings().map { it.lowercase() }.toSet()
                val subsets = item.optJSONArray("subsets").strings().map { it.lowercase() }.toSet()
                val def = item.optString("defSubset").lowercase().ifBlank { subsets.firstOrNull() ?: "latin" }
                add(
                    GoogleFamily(
                        family = family,
                        category = category(item.optString("category")),
                        weights = weights.ifEmpty { setOf(400) },
                        italics = if ("italic" in styles) weights.ifEmpty { setOf(400) } else emptySet(),
                        source = FontName.FONTSOURCE,
                        languages = languages(subsets),
                        id = item.optString("id").ifBlank { slug(family) },
                        subset = def,
                        subsets = subsets,
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun parseFontshare(text: String): List<GoogleFamily> = runCatching {
        val root = JSONObject(text.substring(text.indexOf('{')))
        val array = root.optJSONArray("fonts") ?: JSONArray(text)
        buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val family = item.optString("name").trim().takeIf { it.isNotEmpty() } ?: continue
                val styles = remoteStyles(item.optJSONArray("styles"))
                if (styles.isEmpty()) continue
                val weights = styles.filter { !it.italic && !it.variable }.map { it.weight }.filter { it in 100..900 }.toSet()
                    .ifEmpty { styles.filter { !it.italic }.map { it.weight }.toSet() }
                val italics = styles.filter { it.italic && !it.variable }.map { it.weight }.filter { it in 100..900 }.toSet()
                    .ifEmpty { styles.filter { it.italic }.map { it.weight }.toSet() }
                val script = item.optString("script").lowercase().ifBlank { "latin" }
                add(
                    GoogleFamily(
                        family = family,
                        category = category(item.optString("category")),
                        weights = weights.ifEmpty { setOf(400) },
                        italics = italics,
                        source = FontName.FONTSHARE,
                        languages = setOfNotNull(fontshareScripts[script], if (script == "latin") 23 else null),
                        id = item.optString("slug").ifBlank { slug(family) },
                        subset = script,
                        styles = styles,
                        subsets = setOf(script),
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

    /** Compact on-disk form: the editor only needs names, styles and direct CDN links. */
    fun slim(provider: FontProvider, families: List<GoogleFamily>): String {
        if (provider == FontProvider.Google) return GoogleFonts.slim(families)
        val array = JSONArray(families.map { family -> storeFamily(family) })
        return JSONObject().put("fonts", array).toString()
    }

    /** One family in the compact form used by both the catalogue cache and saved-font metadata. */
    fun storeFamily(family: GoogleFamily): JSONObject = JSONObject()
        .put("family", family.family)
        .put("category", family.category)
        .put("weights", JSONArray(family.weights.sorted()))
        .put("italics", JSONArray(family.italics.sorted()))
        .put("source", family.source)
        .put("languages", JSONArray(family.languages.sorted()))
        .put("id", family.id)
        .put("subset", family.subset)
        .put("subsets", JSONArray(family.subsets.sorted()))
        .put("styles", JSONArray(family.styles.map { style ->
            JSONArray().put(style.weight).put(style.italic).put(style.variable).put(style.url)
        }))

    /** Counterpart of [storeFamily]; tolerant of older caches without newer fields. */
    fun readFamily(item: JSONObject, source: String = item.optString("source")): GoogleFamily? {
        val family = item.optString("family").trim().takeIf { it.isNotEmpty() } ?: return null
        return GoogleFamily(
            family = family,
            category = item.optInt("category"),
            weights = item.optJSONArray("weights").ints().toSet(),
            italics = item.optJSONArray("italics").ints().toSet(),
            source = source.ifBlank { FontName.FONTSOURCE },
            languages = item.optJSONArray("languages").ints().toSet(),
            id = item.optString("id"),
            subset = item.optString("subset").ifBlank { "latin" },
            styles = remoteStyles(item.optJSONArray("styles")),
            subsets = item.optJSONArray("subsets").strings().toSet(),
        )
    }

    fun load(provider: FontProvider, cache: File, now: Long, fetch: () -> String): List<GoogleFamily> {
        if (provider == FontProvider.Google) return GoogleFonts.load(cache, now, fetch)
        val cached = if (cache.isFile) parse(provider, cache.readText()) else emptyList()
        if (cached.isNotEmpty() && now - cache.lastModified() in 0 until MAX_AGE) return cached
        val fresh = runCatching { parse(provider, fetch()) }.getOrDefault(emptyList())
        if (fresh.isEmpty()) return cached
        runCatching {
            cache.parentFile?.mkdirs()
            cache.writeText(slim(provider, fresh))
            cache.setLastModified(now)
        }
        return fresh
    }

    private fun remoteStyles(array: JSONArray?): List<RemoteStyle> {
        if (array == null) return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                when (val raw = array.opt(index)) {
                    is JSONObject -> {
                        val w = raw.optJSONObject("weight")
                        val weight = (w?.optInt("number", 0) ?: 0).let { if (it == 0) w?.optInt("weight", 0) ?: 0 else it }
                        val variable = raw.optBoolean("is_variable") || weight == 0
                        val file = raw.optString("file").trim()
                        if (file.isNotEmpty()) add(
                            RemoteStyle(
                                weight = if (weight == 0) 400 else weight,
                                italic = raw.optBoolean("is_italic"),
                                variable = variable,
                                url = if (file.startsWith("//")) "https:$file" else file,
                            ),
                        )
                    }
                    is JSONArray -> if (raw.length() >= 3) add(
                        RemoteStyle(raw.optInt(0, 400), raw.optBoolean(1), raw.optBoolean(2), raw.optString(3)),
                    )
                    else -> Unit
                }
            }
        }
    }

    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else List(length()) { optString(it) }
    private fun JSONArray?.ints(): List<Int> = if (this == null) emptyList() else List(length()) { optInt(it) }

    private fun slug(family: String): String = family.lowercase()
        .replace(Regex("[^a-z0-9]+"), "-").trim('-')

    /** Fontshare links omit their extension; try the TrueType face first, then WOFF2. */
    fun fileVariants(url: String): List<String> {
        val base = url.removeSuffix(".ttf").removeSuffix(".woff2").removeSuffix(".woff")
        return listOf("$base.ttf", "$base.woff2")
    }

    /** Prefer a subset that can actually show the characters in the project. */
    fun subsetFor(text: String?, subsets: Set<String>, preferred: String): String {
        if (subsets.isEmpty()) return preferred.ifBlank { "latin" }
        if (text.isNullOrBlank()) return preferred.takeIf { it in subsets } ?: subsets.first()
        fun has(range: IntRange) = text.any { it.code in range }
        val wanted = when {
            has(0x0600..0x06FF) -> "arabic"
            has(0x0900..0x097F) -> "devanagari"
            has(0x0980..0x09FF) -> "bengali"
            has(0x0E00..0x0E7F) -> "thai"
            has(0x0590..0x05FF) -> "hebrew"
            has(0x0400..0x04FF) -> "cyrillic"
            has(0x0370..0x03FF) -> "greek"
            has(0x3040..0x30FF) -> "japanese"
            has(0xAC00..0xD7AF) -> "korean"
            has(0x4E00..0x9FFF) -> if ("chinese-traditional" in subsets) "chinese-traditional" else "chinese-simplified"
            else -> ""
        }
        return listOf(wanted, preferred, "latin").firstOrNull { it.isNotBlank() && it in subsets }
            ?: subsets.sorted().first()
    }
}
