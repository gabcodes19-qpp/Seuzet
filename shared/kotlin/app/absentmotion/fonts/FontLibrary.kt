package app.absentmotion.fonts

import android.os.Build
import app.absentmotion.R
import app.absentmotion.i18n.AppText
import app.absentmotion.model.Scene
import app.absentmotion.model.content
import app.absentmotion.model.font
import app.absentmotion.model.fontNames
import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.ui.text.font.FontFamily
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import app.absentmotion.platform.PlatformFeatures
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection

class FontLibrary(context: Context) {
    companion object {
        const val ANDROID_EMOJI = "androidEmoji"
        const val EMOJI_STYLE = "emojiStyle"
        const val CUSTOM_EMOJI_FONT = "customEmojiFont"
        private val ImportLock = Any()
        private val WindowsDeviceName = Regex("(?i)^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?: *[.]|$)")
        private const val EMOJI = "NotoColorEmoji.ttf"
        private const val EMOJI_FLAGS = "NotoColorEmojiFlags.ttf"
        private const val IOS_EMOJI = "OpenMojiColorEmoji.ttf"
    }
    private val context = context.applicationContext
    private val prefs = this.context.getSharedPreferences("fonts", Context.MODE_PRIVATE)
    private val imported = File(this.context.filesDir, "fonts/imported").apply { mkdirs() }
    private val cache = File(this.context.filesDir, "fonts/google").apply { mkdirs() }
    private val builtin = File(this.context.filesDir, "fonts/builtin").apply { mkdirs() }
    init { synchronized(ImportLock) { unicodeMapsOnce(imported, File(this.context.filesDir, "fonts/.unicode-maps")) } }
    private val bundledNames: Set<String> by lazy {
        this.context.assets.list("fonts").orEmpty().flatMap { folder ->
            this.context.assets.list("fonts/$folder").orEmpty().filter { it.endsWith(".ttf") }.map { "$folder/$it" }
        }.toSet()
    }
    private val downloadLocks = ConcurrentHashMap<String, Mutex>()
    private val fontRevision = MutableStateFlow(0L)
    val revision = fontRevision.asStateFlow()
    private val progressFlow = MutableStateFlow<FontProgress?>(null)
    /** Live, step-by-step state of the font currently being downloaded. */
    val progress = progressFlow.asStateFlow()
    private val composeFamilies = HashMap<String, FontFamily?>()
    private var composeRevision = -1L
    private val providerFonts = ConcurrentHashMap<FontProvider, List<GoogleFamily>>()
    private val providerLock = Mutex()
    private val failed = ConcurrentHashMap<String, Long>()
    /** Last human-readable download/apply failure, shown by the editor overlay. */
    @Volatile var lastError: String? = null
        private set
    private fun read(key: String): List<String> = runCatching {
        val array = JSONArray(prefs.getString(key, "[]"))
        List(array.length()) { array.getString(it) }
    }.getOrDefault(emptyList())
    val favourites: List<String> get() = read("favourites")
    val recent: List<String> get() {
        val uses = JSONObject(prefs.getString("uses", "{}")!!)
        return read("recent").ifEmpty { listOf(FontName.Default.xml) }.sortedByDescending { uses.optInt(it) }
    }
    fun remember(name: String) {
        val uses = JSONObject(prefs.getString("uses", "{}")!!)
        uses.put(name, uses.optInt(name) + 1)
        prefs.edit().putString("recent", JSONArray((listOf(name) + read("recent")).distinct().take(30)).toString())
            .putString("uses", uses.toString()).apply()
    }
    fun favourite(name: String) {
        val old = favourites
        prefs.edit().putString("favourites", JSONArray(if (name in old) old - name else old + name).toString()).apply()
    }
    var browserCategories: Set<Int>
        get() = prefs.getStringSet("browserCategories", emptySet())!!.mapNotNull { it.toIntOrNull() }.toSet()
        set(value) { prefs.edit().putStringSet("browserCategories", value.map { "$it" }.toSet()).apply() }
    var browserSorting: String
        get() = prefs.getString("browserSorting", "Popular") ?: "Popular"
        set(value) { prefs.edit().putString("browserSorting", value).apply() }
    var browserLanguage: Int
        get() = prefs.getInt("browserScript", 0)
        set(value) { prefs.edit().putInt("browserScript", value).apply() }
    fun deleteImported(name: String) {
        val font = FontName.parse(name)
        if (font.source != "imported") return
        File(imported, File(font.family).name).delete()
        prefs.edit().putString("favourites", JSONArray(favourites - name).toString())
            .putString("recent", JSONArray(read("recent") - name).toString()).apply()
        fontRevision.update { it + 1 }
    }
    fun importedFonts(): List<FontName> = imported.listFiles()?.filter { it.isFile && !Files.isSymbolicLink(it.toPath()) && it.extension.lowercase() in ImportableSfntExtensions }
        ?.sortedByDescending { it.lastModified() }?.map { FontName("imported", it.name) } ?: emptyList()

    private val styleCounts = ConcurrentHashMap<String, Pair<String, Int>>()

    /** Number of weights in an imported family, cached until the file changes. */
    fun importedStyleCount(name: String): Int {
        val file = localFile(name) ?: return 1
        val stamp = "${file.path}:${file.length()}:${file.lastModified()}"
        styleCounts[name]?.takeIf { it.first == stamp }?.let { return it.second }
        val count = runCatching { choices(name).weights.size }.getOrDefault(1).coerceAtLeast(1)
        styleCounts[name] = stamp to count
        return count
    }
    private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun cachedFile(name: String): File = File(cache, hash(name) + ".ttf")
    private val systemFiles: Map<String, List<File>> by lazy {
        (listOf(File("/system/fonts"), File("/product/fonts")).flatMap { it.listFiles()?.toList().orEmpty() } +
            if (Build.VERSION.SDK_INT >= 29) android.graphics.fonts.SystemFonts.getAvailableFonts().mapNotNull { it.file } else emptyList()).distinct()
            .filter { it.isFile && it.extension.lowercase() in setOf("ttf", "otf", "ttc") }
            .groupBy { familyKey(app.absentmotion.platform.systemFontFamily(it) ?: it.nameWithoutExtension.substringBefore('-')) }
    }
    fun deviceFonts(): List<FontName> = if (Build.VERSION.SDK_INT < 29) emptyList() else systemFiles.values.map { files ->
        FontName("googlefonts", app.absentmotion.platform.systemFontFamily(files.first())
            ?: files.first().nameWithoutExtension.substringBefore('-').replace(Regex("(?<=[a-z])(?=[A-Z])"), " "))
    }.filterNot { it.family.startsWith(".") }.distinctBy { familyKey(it.family) }.sortedWith(compareBy({ it.family.startsWith("Noto") }, { it.family.lowercase() }))
    private val googleList = File(this.context.cacheDir, "google-fonts.json")
    private val fontsourceList = File(this.context.cacheDir, "fontsource-fonts.json")
    private val fontshareList = File(this.context.cacheDir, "fontshare-fonts.json")
    private var googleListFailed = 0L
    suspend fun googleFonts(): List<GoogleFamily> = withContext(Dispatchers.IO) {
        if (System.currentTimeMillis() - googleListFailed < 60_000) return@withContext emptyList()
        GoogleFonts.load(googleList, System.currentTimeMillis()) { request(GoogleFonts.URL) { it.reader().readText() } }
            .also { if (it.isEmpty()) googleListFailed = System.currentTimeMillis() }
    }

    /**
     * Catalogue for one of the browsable providers. Fresh data is cached on
     * disk; when the network is unavailable the previous catalogue is used so
     * already-downloaded fonts still have their names, categories and styles.
     */
    suspend fun providerFonts(provider: FontProvider): List<GoogleFamily> = withContext(Dispatchers.IO) {
        providerFonts[provider]?.takeIf { it.isNotEmpty() }?.let { return@withContext it }
        providerLock.withLock {
            providerFonts[provider]?.takeIf { it.isNotEmpty() } ?: run {
                val loaded = when (provider) {
                    FontProvider.Google -> googleFonts()
                    FontProvider.Fontsource -> FontProviders.load(provider, fontsourceList, System.currentTimeMillis()) {
                        request(FontProviders.FONTSOURCE_URL) { it.reader().readText() }
                    }
                    FontProvider.Fontshare -> FontProviders.load(provider, fontshareList, System.currentTimeMillis()) {
                        request(FontProviders.FONTSHARE_URL) { it.reader().readText() }
                    }
                }
                if (loaded.isNotEmpty()) providerFonts[provider] = loaded
                if (loaded.isNotEmpty()) backfillSavedMetadata(provider, loaded)
                loaded
            }
        }
    }

    fun cachedProviderFonts(provider: FontProvider): List<GoogleFamily> = providerFonts[provider].orEmpty()

    private val downloadFlags = ConcurrentHashMap<String, Boolean>()
    private var downloadRevision = -1L

    /** Cheap, revision-cached check for a downloaded variant; used by font cards while scrolling. */
    fun hasDownload(name: String): Boolean {
        val revision = fontRevision.value
        synchronized(downloadFlags) {
            if (revision != downloadRevision) {
                downloadFlags.clear()
                downloadRevision = revision
            }
            downloadFlags[name]?.let { return it }
            return cachedFile(FontName.parse(name).xml).isFile.also { downloadFlags[name] = it }
        }
    }

    private fun metaKey(source: String, family: String) = "$source|${GoogleFonts.key(family)}"

    private fun backfillSavedMetadata(provider: FontProvider, families: List<GoogleFamily>) {
        val saved = read("saved")
        if (saved.isEmpty() || families.isEmpty()) return
        val index = families.associateBy { GoogleFonts.key(it.family) }
        var meta: JSONObject? = null
        for (xml in saved) {
            val font = FontName.parse(xml)
            if (FontProvider.of(font.source) != provider) continue
            val family = index[GoogleFonts.key(font.family)] ?: continue
            val current = meta ?: savedMetadata().also { meta = it }
            current.put(metaKey(font.source, font.family), FontProviders.storeFamily(family))
        }
        val current = meta ?: return
        prefs.edit().putString("savedMeta", current.toString()).apply()
    }

    private fun savedMetadata(): JSONObject = runCatching {
        JSONObject(prefs.getString("savedMeta", "{}")!!)
    }.getOrDefault(JSONObject())

    /** Metadata for a saved font survives catalogue eviction, so weights stay editable offline. */
    private fun savedFamily(source: String, family: String): GoogleFamily? = runCatching {
        savedMetadata().optJSONObject(metaKey(source, family))?.let { FontProviders.readFamily(it, source) }
    }.getOrNull()

    fun remoteFamily(source: String, family: String): GoogleFamily? = FontProvider.of(source)?.let { provider ->
        providerFonts[provider]?.firstOrNull { GoogleFonts.key(it.family) == GoogleFonts.key(family) }
    } ?: savedFamily(source, family)

    /** Fonts downloaded by the user, newest first. Kept in app storage between launches. */
    fun savedFonts(): List<FontEntry> {
        val googleCatalog = FontCatalog.entries
        return read("saved").mapNotNull { xml ->
            val font = FontName.parse(xml)
            if (!font.network || localFile(xml) == null) return@mapNotNull null
            val remote = remoteFamily(font.source, font.family)
            val matching = googleCatalog.filter { it.name.family == font.family && it.name.source == font.source }
            val entry = matching.firstOrNull()
            FontEntry(
                font, remote?.category ?: entry?.category ?: 0, remote?.languages ?: entry?.languages ?: emptySet(),
                saved = true,
                styles = remote?.weights?.size ?: matching.map { it.name.weight }.distinct().size.coerceAtLeast(1),
            )
        }
    }

    private fun recordSaved(xml: String) {
        val old = read("saved")
        val font = FontName.parse(xml)
        val family = remoteFamily(font.source, font.family)
        if (xml in old && family == null) return
        val editor = prefs.edit()
        if (xml !in old) editor.putString("saved", JSONArray((listOf(xml) + old).take(400)).toString())
        if (family != null) {
            editor.putString("savedMeta", savedMetadata().put(metaKey(font.source, font.family), FontProviders.storeFamily(family)).toString())
        }
        editor.apply()
    }

    fun forgetSaved(xml: String) {
        val font = FontName.parse(xml)
        if (font.source == FontName.IMPORTED) return
        cachedFile(xml).takeIf { it.isFile }?.delete()
        val remaining = read("saved") - xml
        val editor = prefs.edit()
            .putString("saved", JSONArray(remaining).toString())
            .putString("favourites", JSONArray(favourites - xml).toString())
            .putString("recent", JSONArray(read("recent") - xml).toString())
        val stillSaved = remaining.any {
            val other = FontName.parse(it)
            other.source == font.source && GoogleFonts.key(other.family) == GoogleFonts.key(font.family)
        }
        if (!stillSaved) {
            val meta = savedMetadata()
            if (meta.has(metaKey(font.source, font.family))) {
                meta.remove(metaKey(font.source, font.family))
                editor.putString("savedMeta", meta.toString())
            }
        }
        editor.apply()
        fontRevision.update { it + 1 }
    }
    private val systemFamilies = ConcurrentHashMap<String, List<Font>>()
    private val collectionFaces: Map<File, List<Font>> by lazy {
        if (Build.VERSION.SDK_INT >= 29) android.graphics.fonts.SystemFonts.getAvailableFonts().filter { it.file != null }.groupBy { it.file!! } else emptyMap()
    }
    private fun familyKey(value: String) = value.lowercase().filter { it.isLetterOrDigit() }
    private val styleWords = mapOf(
        "thin" to 100, "hairline" to 100,
        "extralight" to 200, "ultralight" to 200,
        "light" to 300,
        "regular" to 400, "normal" to 400, "book" to 400,
        "medium" to 500,
        "semibold" to 600, "demibold" to 600,
        "bold" to 700,
        "extrabold" to 800, "ultrabold" to 800,
        "black" to 900, "heavy" to 900,
    )
    private val junkWords = setOf("wght", "wdth", "slnt", "opsz", "vf", "variablefont", "mt", "std", "psmt")

    /**
     * Alight stores many text fonts as a bare file name such as
     * `Poppins-SemiBoldItalic.ttf` or `BebasNeue-Regular`. Google Fonts only
     * knows the family, so strip the style words before asking for it.
     */
    private fun googleGuess(raw: String): FontName? {
        var text = raw.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.').trim()
        if (text.isEmpty()) return null
        text = text.replace(Regex("(?<=[a-z0-9])(?=[A-Z])"), " ")
            .replace(Regex("(?<=[A-Z])(?=[A-Z][a-z])"), " ")
        val words = text.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.toMutableList()
        var weight = 400
        var italic = false
        while (words.size > 1) {
            val last = words.last().lowercase()
            val before = words.getOrNull(words.lastIndex - 1)?.lowercase()
            when {
                last == "italic" || last == "oblique" -> { italic = true; words.removeAt(words.lastIndex) }
                last.matches(Regex("[1-9]00")) -> { weight = last.toInt(); words.removeAt(words.lastIndex) }
                last in junkWords -> words.removeAt(words.lastIndex)
                last == "bold" && before in setOf("semi", "demi") -> { weight = 600; repeat(2) { words.removeAt(words.lastIndex) } }
                last == "bold" && before in setOf("extra", "ultra") -> { weight = 800; repeat(2) { words.removeAt(words.lastIndex) } }
                last == "light" && before in setOf("extra", "ultra") -> { weight = 200; repeat(2) { words.removeAt(words.lastIndex) } }
                last in styleWords -> { weight = styleWords.getValue(last); words.removeAt(words.lastIndex) }
                else -> break
            }
        }
        val family = words.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        if (family.isEmpty()) return null
        return FontName("googlefonts", family, weight, italic)
    }

    private val effectiveNames = ConcurrentHashMap<String, FontName>()

    /** The family and style a scene reference really means once its file name is understood. */
    fun effectiveName(name: String): FontName = effectiveNames.getOrPut(name) {
        val font = FontName.parse(name)
        // Provider families are used verbatim. Only Alight-style file names and
        // Google references need the style-word stripping below.
        if (font.source == FontName.FONTSOURCE || font.source == FontName.FONTSHARE) return@getOrPut font
        val guessed = googleGuess(font.family) ?: return@getOrPut font
        if (font.source == FontName.IMPORTED) guessed
        else FontName(font.source, guessed.family,
            if (guessed.weight != 400) guessed.weight else font.weight,
            guessed.italic || font.italic)
    }

    fun systemFont(name: String): Font? {
        if (Build.VERSION.SDK_INT < 29) return null
        val wanted = FontName.parse(name)
        if (wanted.source != "googlefonts") return null
        val key = familyKey(wanted.family)
        val here = if (Build.VERSION.SDK_INT >= 33) java.util.Locale.getDefault() else java.util.Locale.forLanguageTag(app.absentmotion.i18n.currentLanguage(context).tag)
        return systemFamilies.getOrPut("$key/${here.toLanguageTag()}") {
            systemFiles[key].orEmpty().flatMap { file ->
                collectionFaces[file]?.takeIf { file.extension.equals("ttc", ignoreCase = true) } ?: listOfNotNull(runCatching { Font.Builder(file).build() }.getOrNull())
            }.sortedBy { font -> if ((0 until font.localeList.size()).any { sameWriting(font.localeList[it], here) }) 0 else 1 }
        }.minByOrNull { font -> kotlin.math.abs(font.style.weight - wanted.weight) +
            if ((font.style.slant == 1) == wanted.italic) 0 else 1000 }
    }
    fun fontIndex(name: String): Int = if (Build.VERSION.SDK_INT < 29) 0 else systemFont(name)?.takeIf { it.file == localFile(name) }?.ttcIndex ?: 0
    fun systemFamily(name: String): String? = when (FontName.parse(name).family) {
        "Roboto" -> "sans-serif"; "Roboto Condensed" -> "sans-serif-condensed"; "Noto Serif" -> "serif"; "Droid Sans Mono" -> "monospace"; else -> null
    }
    private fun bundledAsset(font: FontName, exact: Boolean = true): String? = BundledFonts.pick(font, bundledNames, exact)
    private val builtinCurrent: Boolean by lazy {
        val stamp = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        if (prefs.getLong("builtinStamp", 0L) != stamp) {
            builtin.listFiles()?.forEach { it.delete() }
            prefs.edit().putLong("builtinStamp", stamp).apply()
        }
        true
    }
    private fun bundledFile(asset: String, folder: String = "fonts"): File? = synchronized(builtin) {
        check(builtinCurrent)
        val target = File(builtin, asset.replace('/', '_'))
        if (!target.isFile || target.length() == 0L) runCatching {
            val temporary = File.createTempFile("builtin-", ".font", builtin)
            try {
                context.assets.open("$folder/$asset").use { input -> temporary.outputStream().use { input.copyTo(it) } }
                check(temporary.renameTo(target))
            } finally { temporary.delete() }
        }
        target.takeIf { it.isFile && it.length() > 0 }
    }
    fun localFile(name: String): File? {
        val font = FontName.parse(name)
        if (font.source == "imported") {
            File(imported, File(font.family).name).takeIf { it.isFile }?.let { return it }
            // Alight packages often name the face after its file. Reuse a
            // downloaded Google font or a system face with the same family
            // instead of leaving the text in a fallback forever.
            val guessed = effectiveName(name)
            return guessed.takeIf { it.source != "imported" }?.let { localGoogleFile(it) }
        }
        return localGoogleFile(effectiveName(name))
    }

    private fun localGoogleFile(font: FontName): File? {
        cachedFile(font.xml).takeIf { it.isFile }?.let { return it }
        if (font.source != FontName.GOOGLE) return null
        bundledAsset(font)?.let { asset -> bundledFile(asset)?.let { return it } }
        cachedFile(font.family).takeIf { it.isFile }?.let { return it }
        if (Build.VERSION.SDK_INT >= 29) systemFont(font.xml)?.file?.takeIf { it.isFile }?.let { return it }
        val base = when (font.family) { "Roboto" -> "Roboto"; "Noto Serif" -> "NotoSerif"; "Droid Sans Mono" -> "DroidSansMono"; else -> return null }
        val variant = when (font.weight) { 100 -> "Thin"; 200, 300 -> "Light"; 500 -> "Medium"; 600, 700 -> "Bold"; 800, 900 -> "Black"; else -> "Regular" }
        val suffix = if (font.italic) { if (variant == "Regular") "Italic" else "${variant}Italic" } else variant
        return listOf(File("/system/fonts/$base-$suffix.ttf"), File("/system/fonts/$base.ttf"), File("/system/fonts/$base-VariableFont_wght.ttf"))
            .firstOrNull { it.isFile }
    }
    private val unicodeCopies = ConcurrentHashMap<String, File>()
    @Volatile internal var fileLookups = 0
        private set
    fun renderFile(name: String): File? = (localFile(name).also { fileLookups++ } ?: bundledAsset(FontName.parse(name), exact = false)?.let { bundledFile(it) })?.let { file ->
        val key = "${file.path}:${file.length()}:${file.lastModified()}"
        unicodeCopies[key]?.takeIf { it.isFile } ?: (unicodeCopy(file, File(context.cacheDir, "fonts/unicode/${hash(key)}.${file.extension}")) ?: file).also { unicodeCopies[key] = it }
    }
    fun androidEmoji(): Boolean = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean(ANDROID_EMOJI, false)
    /** 0 = device system emoji, 1 = Android (bundled Noto), 2 = iOS style (bundled OpenMoji). */
    fun emojiStyle(): Int {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        return if (prefs.contains(EMOJI_STYLE)) prefs.getInt(EMOJI_STYLE, 0).coerceIn(0, 2)
        else if (prefs.getBoolean(ANDROID_EMOJI, false)) 1 else 0
    }
    fun emojiFile(flags: Boolean = false): File? = when (emojiStyle()) {
        1 -> bundledFile(if (flags) EMOJI_FLAGS else EMOJI, "emoji")
        2 -> customEmojiFile() ?: bundledFile(IOS_EMOJI, "emoji")
        else -> null
    }
    /** The user-installed emoji font for the Custom style, if one was picked. */
    fun customEmojiFile(): File? {
        val name = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString(CUSTOM_EMOJI_FONT, null)
            ?.takeIf { it.isNotBlank() } ?: return null
        return File(context.filesDir, "fonts/emoji-custom").resolve(File(name).name).takeIf { it.isFile && it.length() > 0 }
    }
    /**
     * Installs a user-picked emoji font (Custom style). Streams up to
     * [MAX_EMOJI_FONT_BYTES] (100 MB) straight to disk — the file is never
     * held in memory and its bytes are stored exactly as picked (web fonts
     * are unwrapped to SFNT, zip archives contribute their first font).
     */
    suspend fun installCustomEmojiFont(input: java.io.InputStream): File = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, "fonts/emoji-custom").apply { mkdirs() }
        val temp = File.createTempFile("custom-emoji-", ".font", dir)
        try {
            val buffered = java.io.BufferedInputStream(input)
            buffered.mark(8192)
            val magic = ByteArray(4)
            var read = 0
            while (read < magic.size) {
                val count = buffered.read(magic, read, magic.size - read)
                if (count < 0) break
                read += count
            }
            buffered.reset()
            val zipped = read == magic.size && magic[0] == 0x50.toByte() && magic[1] == 0x4B.toByte() &&
                magic[2] == 3.toByte() && magic[3] == 4.toByte()
            if (zipped) {
                var found = false
                java.util.zip.ZipInputStream(buffered).use { zip ->
                    while (!found) {
                        val entry = zip.nextEntry ?: break
                        if (entry.isDirectory) continue
                        val ext = entry.name.substringAfterLast('.', "").lowercase()
                        if (ext in setOf("ttf", "otf", "ttc", "woff", "woff2")) {
                            temp.outputStream().use { copyLimited(zip, it, MAX_EMOJI_FONT_BYTES) }
                            found = true
                        }
                    }
                }
                if (!found) throw FontImportError(FontProblem.NoFonts)
            } else {
                temp.outputStream().use { copyLimited(buffered, it, MAX_EMOJI_FONT_BYTES) }
            }
            if (temp.length() <= 0L) throw FontImportError(FontProblem.NotFont)
            val header = ByteArray(4)
            temp.inputStream().use { stream ->
                var at = 0
                while (at < header.size) {
                    val count = stream.read(header, at, header.size - at)
                    if (count < 0) break
                    at += count
                }
            }
            var extension = when (fontKind(header)) {
                FontKind.Otf -> "otf"
                FontKind.Ttc -> "ttc"
                else -> "ttf"
            }
            when (fontKind(header)) {
                FontKind.Woff, FontKind.Woff2 -> {
                    val bytes = temp.readBytes()
                    val sfnt = if (fontKind(header) == FontKind.Woff) woffToSfnt(bytes) else woff2ToSfnt(bytes)
                    temp.writeBytes(sfnt)
                    extension = if (fontKind(sfnt) == FontKind.Otf) "otf" else "ttf"
                }
                null -> throw FontImportError(FontProblem.NotFont)
                else -> Unit
            }
            checkFont(temp)
            val destination = File(dir, "custom.$extension")
            dir.listFiles().orEmpty().filter {
                it.isFile && it.nameWithoutExtension == "custom" && it.absolutePath != destination.absolutePath
            }.forEach { it.delete() }
            if (destination.exists()) destination.delete()
            check(temp.renameTo(destination)) { "rename failed" }
            context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString(CUSTOM_EMOJI_FONT, destination.name).apply()
            fontRevision.update { it + 1 }
            destination
        } finally {
            temp.delete()
        }
    }
    private val faces = ConcurrentHashMap<String, Pair<String, Typeface>>()
    private val unloaded = ConcurrentHashMap.newKeySet<String>()
    fun cachedTypeface(name: String): Typeface? = faces[name]?.second

    /**
     * Reuses the Compose wrapper around a loaded face. Font grids recycle this
     * for every visible card; rebuilding it caused needless recomposition and
     * made scrolling the browser compete with the preview renderer.
     */
    @Synchronized
    fun composeFamily(name: String): FontFamily? {
        val current = fontRevision.value
        if (current != composeRevision) {
            composeFamilies.clear()
            composeRevision = current
        }
        if (composeFamilies.containsKey(name)) return composeFamilies[name]
        return runCatching { if (renderFile(name) != null) FontFamily(typeface(name)) else null }
            .getOrNull().also { composeFamilies[name] = it }
    }

    private val upperOnly = ConcurrentHashMap<String, Pair<Long, Boolean>>()

    /** Cached uppercase-only check; previews call this for every visible card. */
    fun uppercaseOnly(name: String): Boolean {
        val revision = fontRevision.value
        upperOnly[name]?.takeIf { it.first == revision }?.let { return it.second }
        val index = fontIndex(name)
        val value = renderFile(name)?.let { app.absentmotion.fonts.uppercaseOnly(it, index) } ?: false
        upperOnly[name] = revision to value
        return value
    }
    fun typefaceFellBack(name: String): Boolean = name in unloaded
    fun typeface(name: String): Typeface {
        val font = effectiveName(name)
        val file = renderFile(name)
        val stamp = file?.let { it.path + ":" + it.lastModified() }.orEmpty()
        faces[name]?.takeIf { it.first == stamp }?.let { return it.second }
        val imported = font.source == "imported"
        val variable = weightAxis(font, file)
        val loaded = file?.takeUnless { it.path.startsWith("/system/") && systemFamily(name) != null }?.let { runCatching {
            Typeface.Builder(it).setTtcIndex(fontIndex(name)).apply { if (variable) setFontVariationSettings("'wght' ${font.weight}"); if (imported) setWeight(400).setItalic(false) }.build()
        }.getOrNull() }
        if (imported && file != null && loaded == null) unloaded += name else unloaded -= name
        val face = loaded ?: Typeface.create(systemFamily(name) ?: font.family, Typeface.NORMAL)
        return (if (imported || variable) face else if (android.os.Build.VERSION.SDK_INT >= 28) Typeface.create(face, font.weight, font.italic)
            else Typeface.create(face, when { font.weight >= 600 && font.italic -> Typeface.BOLD_ITALIC; font.weight >= 600 -> Typeface.BOLD; font.italic -> Typeface.ITALIC; else -> Typeface.NORMAL })).also { faces[name] = stamp to it }
    }
    private val faceInfo = ConcurrentHashMap<String, Pair<List<FontAxis>, FontFace?>>()
    private fun info(file: File, index: Int) = faceInfo.getOrPut("${file.path}:${file.length()}:${file.lastModified()}:$index") { fontAxes(file, index) to fontFace(file, index) }
    fun choices(name: String): FontChoices {
        val font = FontName.parse(name)
        val axes = renderFile(name)?.let { info(it, fontIndex(name)).first }.orEmpty()
        if (axes.any { it.tag == "wght" }) return FontChoices(axes, emptyMap())
        val weights = if (font.source == "imported") {
            val own = localFile(name)?.let { info(it, 0).second } ?: return FontChoices(axes, emptyMap())
            importedFonts().mapNotNull { other -> localFile(other.xml)?.let { info(it, 0).second }?.takeIf { it.family == own.family && it.italic == own.italic }?.let { it.weight to other.xml } }
                .sortedBy { it.second != name }.distinctBy { it.first }.toMap()
        } else {
            val google = font.source == FontName.GOOGLE
            val folder = FontName.assetFolder(font.family)
            val bundled = if (google) bundledNames.filter { it.startsWith("$folder/") && it.endsWith("Italic.ttf") == font.italic && "-Variable" !in it }.map { if ("Bold" in it) 700 else 400 } else emptyList()
            val listed = if (google) FontCatalog.entries.filter { it.name.family == font.family && it.name.italic == font.italic }.map { it.name.weight }
                else remoteFamily(font.source, font.family)?.weights.orEmpty()
            val cached = (100..900 step 100).filter { cachedFile(FontName(font.source, font.family, it, font.italic).xml).isFile }
            val device = if (google && Build.VERSION.SDK_INT >= 29) systemFiles[familyKey(font.family)].orEmpty().flatMap { file ->
                collectionFaces[file] ?: listOfNotNull(runCatching { Font.Builder(file).build() }.getOrNull())
            }.filter { (it.style.slant == 1) == font.italic }.map { it.style.weight } else emptyList()
            (bundled + listed + cached + device + font.weight).filter { it in 1..1000 }.distinct()
                .associateWith { FontName(font.source, font.family, it, font.italic).xml }
        }
        return FontChoices(axes, if (weights.size > 1) weights.toSortedMap() else emptyMap())
    }
    class Imported(val fonts: List<FontName>, val failures: List<Pair<String, FontProblem>>)
    suspend fun import(uri: Uri): FontName = withContext(Dispatchers.IO) { store(displayName(uri), read(uri, MAX_FONT_BYTES)) }
    suspend fun importAll(uri: Uri): Imported = withContext(Dispatchers.IO) {
        val filename = displayName(uri)
        val raw = try { read(uri, MAX_ZIP_BYTES) } catch (e: FontImportError) { return@withContext Imported(emptyList(), listOf(filename to e.problem)) }
        if (!isZip(raw) && !filename.endsWith(".zip", ignoreCase = true)) return@withContext try { Imported(listOf(store(filename, raw)), emptyList()) } catch (e: FontImportError) { Imported(emptyList(), listOf(filename to e.problem)) }
        val entries = try { zipFonts(raw) } catch (e: FontImportError) { return@withContext Imported(emptyList(), listOf(filename to e.problem)) }
        if (entries.isEmpty()) return@withContext Imported(emptyList(), listOf(filename to FontProblem.NoFonts))
        val fonts = mutableListOf<FontName>()
        val failures = mutableListOf<Pair<String, FontProblem>>()
        for ((name, bytes) in entries) try { fonts += store(name, bytes) } catch (e: FontImportError) { failures += name to e.problem }
        Imported(fonts, failures)
    }
    private fun displayName(uri: Uri): String = runCatching { context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } }.getOrNull() ?: uri.lastPathSegment ?: "font"
    private fun read(uri: Uri, limit: Int): ByteArray = try {
        context.contentResolver.openInputStream(uri)?.use { input -> ByteArrayOutputStream().also { copyLimited(input, it, limit) }.toByteArray() }
    } catch (e: FontImportError) { throw e }
    catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (_: Exception) { null } ?: throw FontImportError(FontProblem.Unreadable)
    private fun store(filename: String, raw: ByteArray): FontName {
        val (bytes, kind) = checkedFont(raw)
        val stem = filename.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
            .replace(Regex("[^\\p{L}\\p{N} ._-]"), "_").take(80).trim(' ', '.').ifBlank { "font" }
        val safeStem = if (WindowsDeviceName.containsMatchIn(stem)) "_$stem" else stem
        return synchronized(ImportLock) {
            try {
                Files.createDirectories(imported.toPath())
                val duplicate = imported.listFiles().orEmpty().any { file ->
                    file.isFile && file.extension.lowercase() in ImportableSfntExtensions && !Files.isSymbolicLink(file.toPath()) &&
                        file.length() == bytes.size.toLong() && runCatching { file.readBytes().contentEquals(bytes) }.getOrDefault(false)
                }
                if (duplicate) throw FontImportError(FontProblem.AlreadyImported)

                val pending = File.createTempFile(".font-", ".part", imported)
                try {
                    pending.writeBytes(bytes)
                    if (!PlatformFeatures.desktop && runCatching { Typeface.Builder(pending).setWeight(400).setItalic(false).build() }.getOrNull() == null) throw FontImportError(FontProblem.Corrupted)
                    var number = 0
                    lateinit var destination: File
                    while (true) {
                        val suffix = if (number == 0) "" else "-$number"
                        destination = File(imported, "$safeStem$suffix.${kind.extension}")
                        try {
                            Files.move(pending.toPath(), destination.toPath())
                            break
                        } catch (_: FileAlreadyExistsException) {
                            number++
                        }
                    }
                    fontRevision.update { it + 1 }
                    FontName("imported", destination.name)
                } finally {
                    pending.delete()
                }
            } catch (_: IOException) {
                throw FontImportError(FontProblem.Unreadable)
            } catch (_: SecurityException) {
                throw FontImportError(FontProblem.Unreadable)
            }
        }
    }
    private fun checkFont(file: File) = checkNotNull(Typeface.Builder(file).build()) { "Not a font." }
    suspend fun resolve(name: String, download: Boolean = false, text: String? = null): File? = withContext(Dispatchers.IO) {
        localFile(name)?.let { return@withContext it }
        // A font bundled by Alight can be missing from the package. Guess its
        // Google family from the file name so it can still be fetched.
        val font = effectiveName(name)
        if (!font.network || !download) return@withContext null
        val cachedName = font.xml
        downloadLocks.getOrPut(cachedName) { Mutex() }.withLock {
            localFile(name)?.let { return@withLock it }
            localFile(cachedName)?.let { return@withLock it }
            if (System.currentTimeMillis() - (failed[name] ?: 0L) < 60_000) return@withLock null
            runCatching {
                publish(font, FontStage.Download, 0, 0)
                val temporary = File.createTempFile("download-", ".font", cache)
                try {
                    // The same family can exist on more than one open library.
                    // Try the requested catalogue first, then the other two, so
                    // a metadata hiccup or a missing CDN file is not fatal.
                    val sources = listOf(font.source, FontName.FONTSOURCE, FontName.FONTSHARE).distinct()
                    var installed = false
                    var attemptFailure: Exception? = null
                    for (source in sources) {
                        val urls = try {
                            providerUrls(font.copy(source = source), text)
                        } catch (failure: Exception) {
                            if (failure is app.absentmotion.platform.MobileDataRefused) throw failure
                            attemptFailure = failure
                            emptyList()
                        }
                        if (urls.isEmpty()) continue
                        try {
                            download(urls, temporary, font)
                            installed = true
                            break
                        } catch (failure: Exception) {
                            if (failure is app.absentmotion.platform.MobileDataRefused) throw failure
                            attemptFailure = failure
                            temporary.delete()
                        }
                    }
                    if (!installed) {
                        localFile(name)?.let { return@withLock it }
                        throw attemptFailure ?: IOException(AppText.get(R.string.font_err_unavailable))
                    }
                    // Most CDNs send SFNT, but some answer with WOFF or WOFF2.
                    // Unwrap those instead of failing validation.
                    publish(font, FontStage.Install)
                    val header = ByteArray(4)
                    tempHeader(temporary, header)
                    when (fontKind(header)) {
                        FontKind.Woff -> temporary.writeBytes(woffToSfnt(temporary.readBytes()))
                        FontKind.Woff2 -> temporary.writeBytes(woff2ToSfnt(temporary.readBytes()))
                        else -> Unit
                    }
                    checkFont(temporary)
                    val destination = cachedFile(cachedName)
                    check(temporary.renameTo(destination))
                    recordSaved(cachedName)
                    lastError = null
                    fontRevision.update { it + 1 }
                    publish(font, FontStage.Ready, 1, 1)
                    destination
                } finally { temporary.delete() }
            }.onSuccess { failed.remove(name) }.getOrElse { failure ->
                if (failure is app.absentmotion.platform.MobileDataRefused) mobileRefused = true
                lastError = buildString {
                    append(font.family)
                    failure.message?.takeIf { it.isNotBlank() && it != "null" }?.let { append(": ").append(it.take(160)) }
                }
                failed[name] = System.currentTimeMillis()
                publish(font, FontStage.Failed, error = lastError)
                null
            }
        }
    }
    @Volatile private var mobileRefused = false

    private fun publish(font: FontName, stage: FontStage, done: Long = 0, total: Long = 0, error: String? = null) {
        progressFlow.value = FontProgress(font.family, font.source, stage, done, total, error)
    }

    private suspend fun providerUrls(font: FontName, text: String?): List<String> = when (font.source) {
        FontName.GOOGLE -> googleUrls(font, text)
        FontName.FONTSOURCE -> fontsourceUrls(font, text)
        FontName.FONTSHARE -> fontshareUrls(font, text)
        else -> emptyList()
    }

    private suspend fun googleUrls(font: FontName, text: String?): List<String> {
        publish(font, FontStage.Lookup)
        publish(font, FontStage.Styles)
        val css = styleCss(font, text)
            ?: googleFonts().firstOrNull { GoogleFonts.key(it.family) == GoogleFonts.key(font.family) }
                ?.nearest(font.weight, font.italic)?.takeIf { it != font }?.let { styleCss(it, text) }
            ?: return emptyList()
        return listOfNotNull(fontUrl(css))
    }

    /**
     * Fontsource publishes one npm package per family. The catalogue only
     * carries the family id; the per-font endpoint knows the exact CDN paths
     * (some families ship only WOFF2, others TTF). A defSubset fallback keeps
     * the extra request optional.
     */
    private suspend fun fontsourceUrls(font: FontName, text: String?): List<String> {
        publish(font, FontStage.Lookup)
        val family = remoteFamily(font.source, font.family)
        val id = family?.id?.takeIf { it.isNotBlank() }
            ?: font.family.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        publish(font, FontStage.Styles)
        val detail = fontsourceDetail(id)
        if (detail != null) {
            val variants = detail.optJSONObject("variants")
            val weights = variants?.keys()?.asSequence()?.mapNotNull { it.toIntOrNull() }?.toList().orEmpty()
            if (weights.isNotEmpty()) {
                val weight = weights.minByOrNull { kotlin.math.abs(it - font.weight) * 2 + if (it < font.weight) 1 else 0 } ?: font.weight
                val styles = variants?.optJSONObject("$weight") ?: variants?.optJSONObject(weight.toString())
                if (styles != null) {
                    val style = if (font.italic && styles.has("italic")) "italic" else "normal"
                    val subsets = styles.optJSONObject(style)
                    val available = subsets?.keys()?.asSequence()?.toSet().orEmpty()
                    val subset = FontProviders.subsetFor(text, available, family?.subset ?: detail.optString("defSubset", "latin"))
                    val urls = subsets?.optJSONObject(subset)?.optJSONObject("url")
                    val list = listOfNotNull(urls?.optString("ttf"), urls?.optString("woff2"), urls?.optString("woff"))
                        .filter { it.isNotBlank() }
                    if (list.isNotEmpty()) return list
                }
            }
        }
        val subset = FontProviders.subsetFor(text, family?.subsets.orEmpty(), family?.subset ?: "latin")
        val weight = family?.weights?.minByOrNull { kotlin.math.abs(it - font.weight) * 2 + if (it < font.weight) 1 else 0 } ?: font.weight
        val style = if (font.italic && family?.italics?.isNotEmpty() == true) "italic" else "normal"
        val base = "https://cdn.jsdelivr.net/fontsource/fonts/$id@latest/$subset-$weight-$style"
        return listOf("$base.ttf", "$base.woff2")
    }

    private suspend fun fontsourceDetail(id: String): JSONObject? = withContext(Dispatchers.IO) {
        val cacheFile = File(context.cacheDir, "fontsource-${hash(id)}.json")
        val fresh = cacheFile.isFile && System.currentTimeMillis() - cacheFile.lastModified() < 30L * 24 * 60 * 60 * 1000
        if (fresh) runCatching { JSONObject(cacheFile.readText()) }.getOrNull()?.let { return@withContext it }
        val fetched = runCatching {
            request("https://api.fontsource.org/v1/fonts/$id") { it.reader().readText() }
        }.getOrNull()
        if (fetched != null) {
            runCatching {
                cacheFile.parentFile?.mkdirs()
                cacheFile.writeText(fetched)
                cacheFile.setLastModified(System.currentTimeMillis())
            }
            runCatching { JSONObject(fetched) }.getOrNull()
        } else if (cacheFile.isFile) runCatching { JSONObject(cacheFile.readText()) }.getOrNull() else null
    }

    private suspend fun fontshareUrls(font: FontName, text: String?): List<String> {
        publish(font, FontStage.Lookup)
        val family = remoteFamily(font.source, font.family)
        publish(font, FontStage.Styles)
        if (family != null && family.styles.isNotEmpty()) {
            val wantsItalic = font.italic && family.styles.any { it.italic }
            val pool = family.styles.filter { it.italic == wantsItalic }.ifEmpty { family.styles }
            val pick = pool.minByOrNull { kotlin.math.abs(it.weight - font.weight) * 2 + if (it.weight < font.weight) 1 else 0 }
            if (pick != null && pick.url.isNotBlank()) {
                return FontProviders.fileVariants(pick.url)
            }
        }
        // The CSS endpoint is a reliable fallback when the catalogue had not
        // been cached yet (for example, the first font chosen after install).
        val slug = family?.id?.takeIf { it.isNotBlank() }
            ?: font.family.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        val css = runCatching {
            request("https://api.fontshare.com/v2/css?f%5B%5D=$slug@${font.weight}${if (font.italic) "i" else ""}&display=swap") { it.reader().readText() }
        }.getOrNull() ?: return emptyList()
        val ttf = Regex("""url\((https://[^)]+\.ttf[^)]*)\)""").find(css)?.groupValues?.get(1)
        val any = Regex("""url\((https://[^)]+)\)""").find(css)?.groupValues?.get(1)
        return listOfNotNull(ttf ?: any)
    }

    private fun download(urls: List<String>, target: File, font: FontName) {
        var lastFailure: Exception? = null
        for (url in urls) {
            try {
                target.delete()
                requestDownload(url) { input, total ->
                    target.outputStream().use { output ->
                        copyLimited(input, output, progress = { done, size -> publish(font, FontStage.Download, done, if (size > 0) size else total) })
                    }
                }
                if (target.length() > 0) return
            } catch (failure: Exception) {
                if (failure is app.absentmotion.platform.MobileDataRefused) throw failure
                lastFailure = failure
                target.delete()
            }
        }
        throw lastFailure ?: IOException(AppText.get(R.string.font_err_unavailable))
    }
    private fun styleCss(font: FontName, text: String? = null): String? = runCatching {
        fun css(query: String) = request("https://fonts.googleapis.com/css2?family=${Uri.encode(font.family)}:ital,wght@${if (font.italic) 1 else 0},${font.weight}$query") { it.reader().readText() }
        val full = css("")
        // The app's user agent normally gets one full TTF. If a CDN ignores it
        // and returns unicode-range slices, ask again for just the characters
        // this project actually uses, so CJK text is not left as fallback.
        if (full.split("@font-face").size <= 2 || text.isNullOrBlank()) full
        else runCatching { css("&text=${Uri.encode(text.take(600))}") }.getOrDefault(full)
    }.getOrElse { if (it is app.absentmotion.platform.MobileDataRefused) throw it else null }

    private fun textsByFont(scene: Scene): Map<String, String> {
        val texts = LinkedHashMap<String, LinkedHashSet<Char>>()
        fun walk(current: Scene) {
            for (layer in current.layers) {
                if (layer.kind == "text") {
                    val chars = texts.getOrPut(layer.font) { LinkedHashSet() }
                    layer.content.forEach { chars += it }
                }
                layer.nested?.let(::walk)
            }
        }
        walk(scene)
        // Unique characters keep the URL short without losing glyphs that
        // repeat hundreds of times in the actual text.
        return texts.mapValues { (_, value) -> value.joinToString("").take(600) }
    }

    /**
     * Prefer a full TrueType file. When css2 answers with unicode-range slices,
     * use the block with the most ranges instead of a Latin-only slice, so CJK
     * text still has glyphs. The normal path passes `text=` and receives one
     * block containing exactly the project's characters.
     */
    private fun fontUrl(css: String): String? {
        Regex("""url\((https://[^)]+\.ttf[^)]*)\)""").find(css)?.groupValues?.get(1)?.let { return it }
        val blocks = css.split("@font-face").drop(1)
        val block = blocks.firstOrNull { "unicode-range" !in it }
            ?: blocks.maxByOrNull { it.substringAfter("unicode-range:", "").substringBefore(';').count { c -> c == ',' } }
            ?: css
        return Regex("""url\((https://[^)]+)\)""").find(block)?.groupValues?.get(1)
    }

    private fun tempHeader(file: File, header: ByteArray) {
        file.inputStream().use { input ->
            var at = 0
            while (at < header.size) {
                val count = input.read(header, at, header.size - at)
                if (count < 0) break
                at += count
            }
        }
    }

    suspend fun missing(scene: Scene): List<String> =
        scene.fontNames().filter { resolve(it, download = false) == null }

    suspend fun fetchMissing(
        scene: Scene,
        again: (suspend () -> Boolean)? = null,
        force: Boolean = false,
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
    ): List<String> {
        val names = scene.fontNames()
        val texts = textsByFont(scene)
        // Only fonts that can be matched to a Google family are worth a
        // network retry. Imported names with no match stay missing and are
        // reported straight away instead of making the user wait.
        val downloadable = names.filter { effectiveName(it).source != "imported" }
        if (force) {
            lastError = null
            downloadable.forEach { failed.remove(it) }
        }
        var done = 0
        val failedNow = downloadable.filter {
            val ok = resolve(it, download = true, text = texts[it]) != null
            done++
            onProgress?.invoke(done, downloadable.size)
            !ok
        }
        if (failedNow.isNotEmpty() && again?.invoke() == true) {
            failedNow.forEach { failed.remove(it) }
            done = 0
            downloadable.forEach {
                resolve(it, download = true, text = texts[it])
                done++
                onProgress?.invoke(done, downloadable.size)
            }
        }
        return names.filter { resolve(it, download = false) == null }
    }
    private val allowedHosts = setOf(
        "fonts.googleapis.com", "fonts.gstatic.com", "fonts.google.com",
        "api.fontsource.org", "cdn.jsdelivr.net",
        "api.fontshare.com", "cdn.fontshare.com",
    )

    private fun openConnection(url: String, redirects: Int = 0): HttpsURLConnection {
        val target = URL(url)
        require(target.protocol == "https" && target.host in allowedHosts) { "Blocked font host: ${target.host}" }
        app.absentmotion.platform.MobileData.check(quiet = mobileRefused)
        val connection = (target.openConnection() as HttpsURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 12000
            readTimeout = 15000
            setRequestProperty("User-Agent", "Seuzet/1.0")
        }
        // Font CDNs redirect between their own hosts (for example
        // fonts.googleapis.com -> fonts.gstatic.com). Follow a short chain by
        // hand so every hop still has to pass the host allowlist.
        if (redirects >= 5) {
            connection.disconnect()
            error("Too many font download redirects")
        }
        val code = connection.responseCode
        if (code in 300..399) {
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            require(!location.isNullOrBlank()) { "Font download redirect without a location" }
            return openConnection(URL(target, location).toString(), redirects + 1)
        }
        return connection
    }

    private fun <T> request(url: String, read: (java.io.InputStream) -> T): T {
        val connection = openConnection(url)
        return try { check(connection.responseCode == 200); connection.inputStream.use(read) } finally { connection.disconnect() }
    }

    private fun requestDownload(url: String, read: (java.io.InputStream, Long) -> Unit) {
        val connection = openConnection(url)
        try {
            val code = connection.responseCode
            check(code == 200) { "HTTP $code" }
            connection.inputStream.use { read(it, connection.contentLengthLong) }
        } finally { connection.disconnect() }
    }

    private fun copyLimited(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        limit: Int = MAX_FONT_BYTES,
        progress: ((Long, Long) -> Unit)? = null,
    ) {
        val bytes = ByteArray(8192)
        var total = 0L
        var lastReport = 0L
        while (true) {
            val count = input.read(bytes)
            if (count < 0) break
            total += count
            if (total > limit) throw FontImportError(FontProblem.TooLarge)
            output.write(bytes, 0, count)
            if (progress != null && total - lastReport >= 64 * 1024) {
                lastReport = total
                progress(total, -1)
            }
        }
        if (progress != null && total != lastReport) progress(total, -1)
    }
}

enum class FontStage { Lookup, Styles, Download, Install, Ready, Failed }

/** Live state of the font download currently shown by the browser and editor overlay. */
data class FontProgress(
    val family: String = "",
    val source: String = "",
    val stage: FontStage = FontStage.Lookup,
    val doneBytes: Long = 0,
    val totalBytes: Long = 0,
    val error: String? = null,
) {
    val fraction: Float?
        get() = when {
            stage == FontStage.Ready -> 1f
            totalBytes > 0 -> (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
            else -> null
        }
    val active: Boolean get() = stage != FontStage.Ready && stage != FontStage.Failed
}

class FontChoices(val axes: List<FontAxis>, val weights: Map<Int, String>)

internal fun weightAxis(font: FontName, file: File?): Boolean =
    font.source != FontName.IMPORTED && file != null &&
        (file.name.contains("-Variable") || runCatching { fontAxes(file, 0).any { it.tag == "wght" } }.getOrDefault(false))

internal fun sameWriting(a: java.util.Locale, b: java.util.Locale): Boolean {
    fun script(l: java.util.Locale) = l.script.ifEmpty { if (l.language == "zh") if (l.country in setOf("TW", "HK", "MO")) "Hant" else "Hans" else "" }
    return a.language == b.language && script(a) == script(b)
}
