package app.absentmotion.ui.editor

import app.absentmotion.ui.tutorial.tutorialGuard

import app.absentmotion.ui.theme.Am
import app.absentmotion.ui.theme.Presence
import app.absentmotion.ui.theme.presence
import app.absentmotion.ui.theme.presenceScrim
import app.absentmotion.ui.theme.withUiFont
import app.absentmotion.platform.BackHandler
import app.absentmotion.platform.rememberLauncherForActivityResult
import app.absentmotion.platform.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontFamily
import app.absentmotion.fonts.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.annotation.StringRes
import androidx.compose.ui.res.stringResource
import app.absentmotion.R
import app.absentmotion.export.formatBytes
import app.absentmotion.ui.HoldName
import app.absentmotion.ui.home.swipeOpens
import app.absentmotion.ui.home.DialogPill
import kotlin.math.sin

private val BrowserBg get() = Am.PanelInset
private val DrawerBg get() = Am.Panel
private val BrowserLine get() = Am.Line

private val ProviderOrder = listOf(
    FontSource.All, FontSource.Saved, FontSource.Google, FontSource.Fontsource,
    FontSource.Fontshare, FontSource.Imported, FontSource.Device, FontSource.App,
)

private val PreviewSamples = listOf(
    "The quick brown fox", "Handgloves", "Aa Bb Cc 123", "Make it move", "Seuzet",
)

private data class LocalFonts(
    val saved: List<FontEntry> = emptyList(),
    val imported: List<FontEntry> = emptyList(),
    val app: List<FontEntry> = emptyList(),
    val device: List<FontEntry> = emptyList(),
    val recent: List<FontEntry> = emptyList(),
)

private class FontSelection(
    val name: FontName,
    val category: Int,
    val languages: Set<Int>,
    val weights: Set<Int>,
    val italics: Set<Int>,
    val bundled: Boolean = false,
    val imported: Boolean = false,
)

@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun FontBrowser(library: FontLibrary, onSelect: (String) -> Unit, onClose: () -> Unit, googleList: (suspend () -> List<GoogleFamily>)? = null, deviceList: List<FontName>? = null) {
    val searchFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val links = LocalUriHandler.current
    var drawer by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf<String?>(null) }
    var categories by remember { mutableStateOf(library.browserCategories) }
    var sorting by remember { mutableStateOf(library.browserSorting) }
    var language by remember { mutableIntStateOf(library.browserLanguage) }
    var languageMenu by remember { mutableStateOf(false) }
    var source by remember { mutableStateOf(FontSource.All) }
    var previewText by rememberSaveable { mutableStateOf("") }
    var detail by remember { mutableStateOf<FontSelection?>(null) }
    var lastDetail by remember { mutableStateOf<FontSelection?>(null) }
    var deleting by remember { mutableStateOf<FontEntry?>(null) }
    var loading by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<FontError?>(null) }
    var remote by remember { mutableStateOf<Map<FontSource, List<GoogleFamily>>>(emptyMap()) }
    var loadingSources by remember { mutableStateOf<Set<FontSource>>(emptySet()) }
    val downloads by library.revision.collectAsState()
    val scope = rememberCoroutineScope()
    val searching = !search.isNullOrBlank()
    val query = search.orEmpty().trim()
    val favourites = remember(revision, downloads) { library.favourites.toSet() }
    LaunchedEffect(search != null) { if (search != null) { searchFocus.requestFocus(); keyboard?.show() } else keyboard?.hide() }
    LaunchedEffect(categories, sorting, language) { library.browserCategories = categories; library.browserSorting = sorting; library.browserLanguage = language }

    val local by produceState(LocalFonts(), downloads, revision, deviceList, remote) {
        value = withContext(Dispatchers.IO) {
            val importedFonts = library.importedFonts().map { font ->
                FontEntry(font, 100, emptySet(), styles = library.importedStyleCount(font.xml))
            }
            val appFonts = FontCatalog.entries.filter { it.bundled }
                .groupBy { GoogleFonts.key(it.name.family) }
                .map { (_, group) -> group.first().copy(styles = group.size) }
            val devices = (deviceList ?: library.deviceFonts()).map { FontEntry(it, 101, emptySet()) }
            val saved = library.savedFonts()
            val savedNames = saved.mapTo(HashSet()) { it.name.xml }
            val recents = library.recent.mapNotNull { xml ->
                val font = FontName.parse(xml)
                if (library.localFile(xml) == null) return@mapNotNull null
                val family = library.remoteFamily(font.source, font.family)
                val matching = FontCatalog.entries.filter { it.name.family == font.family && it.name.source == font.source }
                FontEntry(
                    font, family?.category ?: matching.firstOrNull()?.category ?: 0,
                    family?.languages ?: matching.firstOrNull()?.languages ?: emptySet(),
                    saved = xml in savedNames,
                    styles = family?.weights?.size ?: matching.map { it.name.weight }.distinct().size.coerceAtLeast(1),
                )
            }
            LocalFonts(saved, importedFonts, appFonts, devices, recents)
        }
    }

    val needed = remember(source, searching) {
        when {
            source == FontSource.Google -> listOf(FontSource.Google)
            source == FontSource.Fontsource -> listOf(FontSource.Fontsource)
            source == FontSource.Fontshare -> listOf(FontSource.Fontshare)
            searching -> listOf(FontSource.Google, FontSource.Fontsource, FontSource.Fontshare)
            else -> emptyList()
        }
    }
    LaunchedEffect(needed) {
        for (src in needed) {
            if (remote.containsKey(src)) continue
            loadingSources = loadingSources + src
            val provider = src.provider() ?: continue
            val fetched = runCatching {
                if (src == FontSource.Google && googleList != null) googleList() else library.providerFonts(provider)
            }.getOrDefault(emptyList())
            remote = remote + (src to fetched)
            loadingSources = loadingSources - src
        }
    }

    val localShown = remember(local, source, query) {
        when {
            query.isNotBlank() && source == FontSource.All -> local.saved + local.imported + local.app + local.device
            source == FontSource.All -> local.saved + local.imported + local.app + local.device
            source == FontSource.Saved -> local.saved
            source == FontSource.Imported -> local.imported
            source == FontSource.App -> local.app
            source == FontSource.Device -> local.device
            else -> emptyList()
        }
    }
    val localResults = remember(localShown, categories, language, sorting, query, favourites) {
        localShown.filter { entry ->
            val inFavourites = entry.name.xml in favourites
            val matchesCategory = categories.isEmpty() || entry.category in categories || (110 in categories && inFavourites)
            val matchesLanguage = language == 0 || language in entry.languages || entry.category == 100
            matchesCategory && matchesLanguage && (query.isBlank() || matchesSearch(query, entry.name.label, entry.name.family))
        }.distinctBy { it.name.xml }.let { list ->
            if (sorting == "Alphabetical") list.sortedBy { it.name.family.lowercase() } else list
        }
    }

    val remoteResults = remember(remote, localResults, source, searching, query, categories, language, sorting) {
        val wanted = when {
            source == FontSource.Google -> listOf(FontSource.Google)
            source == FontSource.Fontsource -> listOf(FontSource.Fontsource)
            source == FontSource.Fontshare -> listOf(FontSource.Fontshare)
            searching -> listOf(FontSource.Google, FontSource.Fontsource, FontSource.Fontshare)
            else -> emptyList()
        }
        val known = localResults.mapTo(HashSet()) { GoogleFonts.key(it.name.family) }
        val out = LinkedHashMap<FontSource, List<GoogleFamily>>()
        for (src in wanted) {
            val list = remote[src].orEmpty()
            val filtered = list.filter { family ->
                val key = GoogleFonts.key(family.family)
                key !in known && (query.isBlank() || matchesSearch(query, family.family)) &&
                    (categories.isEmpty() || family.category in categories) &&
                    (language == 0 || language in family.languages)
            }.let { if (sorting == "Alphabetical") it.sortedBy { family -> family.family.lowercase() } else it }
            if (filtered.isNotEmpty()) {
                out[src] = filtered
                known += filtered.map { GoogleFonts.key(it.family) }
            }
        }
        out
    }

    val anyLoading = loadingSources.isNotEmpty()
    val nothing = localResults.isEmpty() && remoteResults.isEmpty() && !anyLoading
    val similarFonts = remember(query, searching) { if (searching) FontSubstitutes.suggest(query) else emptyList() }
    val showRecent = source == FontSource.All && query.isBlank() && categories.isEmpty() && language == 0 && local.recent.isNotEmpty()

    val choose = { name: String ->
        if (!loading) scope.launch {
            loading = true
            val file = library.resolve(name, download = true)
            loading = false
            if (file != null) { library.remember(name); onSelect(name) }
            else {
                val family = FontName.parse(name).family
                error = if (FontSubstitutes.suggest(name).isNotEmpty() || FontSubstitutes.suggest(family).isNotEmpty())
                    FontError(R.string.font_commercial_title, R.string.font_err_commercial, family)
                else FontError(R.string.font_load_failed_title, R.string.font_load_failed_body)
            }
        }
        Unit
    }
    val open = { name: String, category: Int, languages: Set<Int>, bundled: Boolean, imported: Boolean ->
        val font = FontName.parse(name)
        val remoteFamily = library.remoteFamily(font.source, font.family)
        val catalogWeights = FontCatalog.entries.filter { it.name.family == font.family && it.name.source == font.source }.map { it.name.weight }.toSet()
        FontSelection(
            name = font,
            category = category,
            languages = languages,
            weights = (remoteFamily?.weights ?: catalogWeights).ifEmpty { setOf(font.weight) },
            italics = remoteFamily?.italics ?: if (font.italic) setOf(font.weight) else emptySet(),
            bundled = bundled,
            imported = imported,
        ).also { lastDetail = it; detail = it }
    }
    val openFamily = { family: GoogleFamily ->
        FontSelection(family.regular, family.category, family.languages, family.weights, family.italics)
            .also { lastDetail = it; detail = it }
    }

    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        scope.launch {
            val failures = mutableListOf<String>()
            var imported = 0
            uris.forEach { uri ->
                val result = try { library.importAll(uri) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { FontLibrary.Imported(emptyList(), listOf((uri.lastPathSegment ?: "") to FontProblem.Corrupted)) } catch (_: OutOfMemoryError) { FontLibrary.Imported(emptyList(), listOf((uri.lastPathSegment ?: "") to FontProblem.TooLarge)) }
                imported += result.fonts.size
                result.failures.forEach { (name, problem) -> failures += app.absentmotion.i18n.AppText.get(R.string.font_import_reason_line, name, app.absentmotion.i18n.AppText.get(FontReasons.getValue(problem))) }
            }
            if (failures.isNotEmpty()) error = FontError(if (imported == 0) R.string.font_import_failed_title else R.string.font_import_some_failed_title, R.string.font_import_reasons_body, failures.joinToString("\n"))
            revision++
        }
    }

    val title = browserTitle(source, categories, language)
    val closeSearch = { search = null; source = FontSource.All }
    BackHandler {
        when {
            detail != null -> detail = null
            drawer -> drawer = false
            search != null -> closeSearch()
            else -> onClose()
        }
    }

    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    Box(Modifier.fillMaxSize().background(BrowserBg).swipeOpens(detail == null && !drawer && !loading, rtl, anywhere = true) { drawer = true }) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().height(50.dp).background(Am.Panel).border(0.5.dp, BrowserLine), verticalAlignment = Alignment.CenterVertically) {
                FontIconButton(TextIcons.Menu, stringResource(R.string.font_menu)) { drawer = true }
                if (search == null) Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                    Text(title, color = Am.OnDark, fontSize = 16.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(subtitle(source, local, remote, anyLoading), color = Am.Caption, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else {
                    Row(Modifier.weight(1f).height(34.dp).clip(RoundedCornerShape(17.dp)).background(Am.Field).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        BasicTextField(
                            search.orEmpty(), { search = it }, Modifier.weight(1f).focusRequester(searchFocus),
                            textStyle = TextStyle(color = Am.OnDark, fontSize = 15.sp, textDirection = androidx.compose.ui.text.style.TextDirection.Content).withUiFont(),
                            singleLine = true,
                            cursorBrush = SolidColor(Am.Accent),
                            decorationBox = { inner ->
                                if (search.isNullOrEmpty()) Text(stringResource(R.string.font_search_all), color = Am.OnDark.copy(alpha = .35f), fontSize = 14.sp) else inner()
                            },
                        )
                        if (!search.isNullOrEmpty()) Text("✕", Modifier.clickable { search = "" }.padding(start = 8.dp), color = Am.OnDarkDim, fontSize = 15.sp)
                    }
                }
                FontIconButton(if (search == null) TextIcons.Search else TextIcons.Tick, if (search == null) stringResource(R.string.font_search) else stringResource(R.string.done)) {
                    if (search == null) search = "" else closeSearch()
                }
            }
            if (searching && anyLoading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = Am.Accent, trackColor = Am.Panel)

            Row(Modifier.fillMaxWidth().height(46.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                ProviderOrder.forEach { option ->
                    val active = option == source
                    Row(
                        Modifier.defaultMinSize(minHeight = 30.dp).clip(RoundedCornerShape(15.dp))
                            .background(if (active) Am.Accent else Am.Field)
                            .clickable { if (source != option) { source = option; detail = null } }
                            .padding(horizontal = 11.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (option != FontSource.All) SourceDot(option, Modifier.padding(end = 6.dp).size(6.dp), active)
                        Text(stringResource(SourceLabels.getValue(option)), color = if (active) Am.OnAccent else Am.OnDark, fontSize = 12.sp, maxLines = 1)
                    }
                }
            }

            Row(Modifier.fillMaxWidth().height(40.dp).horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                CategoryChip(stringResource(R.string.font_category_all), categories.isEmpty()) { categories = emptySet() }
                listOf(1, 2, 3, 4, 5).forEach { id ->
                    CategoryChip(stringResource(CategoryLabels.getValue(id)), id in categories) {
                        categories = if (id in categories) categories - id else categories + id
                    }
                }
                CategoryChip("★", 110 in categories) { categories = if (110 in categories) categories - 110 else categories + 110 }
            }

            Row(Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 10.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(11.dp)).background(Am.Field).padding(horizontal = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Aa", color = Am.Accent, fontSize = 14.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                    BasicTextField(
                        previewText, { previewText = it.take(60) }, Modifier.weight(1f).padding(horizontal = 9.dp),
                        textStyle = TextStyle(color = Am.OnDark.copy(alpha = .88f), fontSize = 13.sp).withUiFont(), singleLine = true,
                        cursorBrush = SolidColor(Am.Accent),
                        decorationBox = { inner -> if (previewText.isEmpty()) Text(stringResource(R.string.font_preview_placeholder), color = Am.OnDark.copy(alpha = .3f), fontSize = 13.sp) else inner() },
                    )
                    Text("↻", Modifier.clip(RoundedCornerShape(8.dp)).clickable {
                        previewText = PreviewSamples.filter { it != previewText }.randomOrNull() ?: PreviewSamples.first()
                    }.padding(horizontal = 5.dp, vertical = 2.dp), color = Am.OnDarkDim, fontSize = 18.sp)
                }
                Spacer(Modifier.width(7.dp))
                Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(if (categories.isEmpty()) Am.Button else Am.AccentDeep).clickable { drawer = true }, contentAlignment = Alignment.Center) {
                    Icon(TextIcons.Menu, stringResource(R.string.font_menu), Modifier.size(19.dp), tint = if (categories.isEmpty()) Am.OnDark else Am.Accent)
                    if (categories.isNotEmpty()) Box(Modifier.size(6.dp).align(Alignment.TopEnd).padding(top = 5.dp, end = 5.dp).clip(RoundedCornerShape(3.dp)).background(Am.Accent))
                }
                Spacer(Modifier.width(5.dp))
                Text(
                    "${localResults.size + remoteResults.values.sumOf { it.size }}",
                    color = Am.Faint, fontSize = 11.sp, maxLines = 1,
                )
            }

            LazyVerticalGrid(
                if (app.absentmotion.ui.adaptive.LocalAdaptiveSpace.current?.wide == true) GridCells.Adaptive(176.dp) else GridCells.Fixed(2),
                Modifier.weight(1f),
                contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = 4.dp, bottom = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (showRecent) item(key = "recent", span = { GridItemSpan(maxLineSpan) }) {
                    RecentRail(library, local.recent, previewText, onPick = { entry -> open(entry.name.xml, entry.category, entry.languages, entry.bundled, entry.name.source == FontName.IMPORTED) })
                }
                if (localResults.isNotEmpty()) {
                    item(key = "local-header", span = { GridItemSpan(maxLineSpan) }) {
                        SectionHeader(
                            when (source) {
                                FontSource.All -> stringResource(R.string.font_on_device)
                                FontSource.Saved -> stringResource(R.string.font_title_saved)
                                FontSource.Imported -> stringResource(R.string.font_title_imported)
                                FontSource.App -> stringResource(R.string.font_title_app)
                                FontSource.Device -> stringResource(R.string.font_title_device)
                                else -> stringResource(SourceLabels.getValue(source))
                            },
                            localResults.size,
                        )
                    }
                    items(localResults, key = { it.name.xml }) { entry ->
                        FontCard(
                            library = library,
                            name = entry.name.xml,
                            label = entry.name.label,
                            source = entry.name.source,
                            styles = entry.styles,
                            installed = entry.bundled || entry.saved || entry.name.source == FontName.IMPORTED ||
                                entry.category == 101 || library.hasDownload(entry.name.xml),
                            previewText = previewText,
                            favourite = entry.name.xml in favourites,
                            onClick = { open(entry.name.xml, entry.category, entry.languages, entry.bundled, entry.name.source == FontName.IMPORTED) },
                            onLongClick = if (entry.saved || entry.name.source == FontName.IMPORTED) ({ deleting = entry }) else null,
                            onFavourite = { library.favourite(entry.name.xml); revision++ },
                        )
                    }
                }
                for ((src, families) in remoteResults) {
                    item(key = "section:${src.name}", span = { GridItemSpan(maxLineSpan) }) {
                        ProviderHeader(src, families.size)
                    }
                    items(families, key = { "${src.name}:${it.family}" }) { family ->
                        val name = family.regular.xml
                        FontCard(
                            library = library,
                            name = name,
                            label = family.family,
                            source = family.source,
                            styles = family.weights.size,
                            installed = library.hasDownload(name),
                            previewText = previewText,
                            favourite = name in favourites,
                            onClick = { openFamily(family) },
                            onLongClick = null,
                            onFavourite = { library.favourite(name); revision++ },
                        )
                    }
                }
                if (searching && similarFonts.isNotEmpty()) item(key = "commercial-font", span = { GridItemSpan(maxLineSpan) }) {
                    CommercialFontCard(
                        query = query,
                        similar = similarFonts,
                        onImport = { importer.launch(arrayOf("font/*", "application/octet-stream", "application/zip")) },
                        onSimilar = { search = it },
                        onOnline = { runCatching { links.openUri(commercialFontUrl(query)) } },
                    )
                }
                if (anyLoading) item(key = "loading", span = { GridItemSpan(maxLineSpan) }) {
                    LoadingRow()
                }
                if (nothing && source != FontSource.Saved) item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                    EmptyState(stringResource(R.string.font_no_matches), saved = false)
                }
                if (source == FontSource.Saved && localResults.isEmpty() && !anyLoading) item(key = "saved-empty", span = { GridItemSpan(maxLineSpan) }) {
                    SavedShortcut(open = { source = FontSource.Google })
                }
                item(key = "dafont", span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Am.Field.copy(alpha = .55f)).clickable { runCatching { links.openUri(daFontUrl(query)) } }.padding(horizontal = 14.dp, vertical = 11.dp)) {
                        Text(stringResource(R.string.dafont_find), color = Am.Gold, fontSize = 13.sp)
                        Text(stringResource(R.string.dafont_hint), Modifier.padding(top = 3.dp), color = Am.Caption, fontSize = 11.sp)
                    }
                }
            }
        }

        Presence(drawer) { Box(Modifier.fillMaxSize().swipeOpens(drawer, !rtl, anywhere = true) { drawer = false }) {
            Box(Modifier.fillMaxSize().presenceScrim(Color.Black.copy(alpha = .62f)).clickable { drawer = false })
            Column(Modifier.presence(fade = false, slideX = -1f).width(286.dp).fillMaxHeight().background(DrawerBg).verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 12.dp)) {
                Row(Modifier.fillMaxWidth().height(44.dp).clip(DrawerShape).background(Am.Button).clickable { source = FontSource.Saved; drawer = false }.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(HomeIconsDownload, null, Modifier.size(18.dp), tint = Am.Accent)
                    Text(stringResource(R.string.font_source_saved), Modifier.weight(1f).padding(start = 10.dp), color = Am.OnDark, fontSize = 14.sp, maxLines = 1)
                    Text("${local.saved.size}", color = Am.Caption, fontSize = 12.sp)
                }
                HorizontalDivider(Modifier.padding(vertical = 12.dp), color = BrowserLine)
                DrawerLabel(stringResource(R.string.font_category_all))
                listOf(2, 1, 3, 4, 5, 110, 100).forEach { category ->
                    Row(Modifier.fillMaxWidth().height(44.dp).clip(DrawerShape).clickable { categories = if (category in categories) categories - category else categories + category }.padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(category in categories, null, colors = CheckboxDefaults.colors(checkedColor = Am.Accent, uncheckedColor = Am.Caption, checkmarkColor = Am.OnAccent))
                        Text(stringResource(CategoryLabels.getValue(category)), Modifier.padding(start = 10.dp), color = Am.OnDark, fontSize = 14.sp, maxLines = 1)
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 12.dp), color = BrowserLine)
                DrawerLabel(stringResource(R.string.font_sort_popular))
                Row(Modifier.fillMaxWidth().height(42.dp).background(Am.Field, DrawerShape).padding(3.dp)) {
                    SortingLabels.forEach { (option, label) ->
                        val chosen = option == (sorting.takeIf { it in SortingLabels } ?: "Popular")
                        Box(Modifier.weight(1f).fillMaxHeight().clip(DrawerShape).background(if (chosen) Am.Accent else Color.Transparent).clickable { sorting = option }.padding(horizontal = 6.dp), Alignment.Center) {
                            Text(stringResource(label), color = if (chosen) Am.OnAccent else Am.OnDark, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))
                DrawerLabel(stringResource(R.string.languages))
                Box {
                    Row(Modifier.fillMaxWidth().height(42.dp).clip(DrawerShape).background(Am.Field).clickable { languageMenu = true }.padding(start = 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(LanguageLabels[language] ?: R.string.all_languages), Modifier.weight(1f), color = Am.OnDark, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Icon(ChromeIcons.ChevronDown, null, Modifier.size(19.dp), tint = Am.OnDark)
                    }
                    Presence(languageMenu) {
                        MenuPopup(DropOrRise, { languageMenu = false }) {
                            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                                MenuRow(stringResource(R.string.all_languages), trailing = if (language == 0) PanelIcons.Check else null) { language = 0; languageMenu = false }
                                FontCatalog.languages.keys.map { it to stringResource(LanguageLabels.getValue(it)) }.sortedBy { it.second }.forEach { (id, label) ->
                                    MenuRow(label, trailing = if (language == id) PanelIcons.Check else null) { language = id; languageMenu = false }
                                }
                            }
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 14.dp), color = BrowserLine)
                Row(Modifier.fillMaxWidth().height(44.dp).clip(DrawerShape).background(Am.Button).clickable { importer.launch(arrayOf("*/*")) }, horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Icon(TextIcons.Import, null, Modifier.size(20.dp), tint = Am.OnDark)
                    Text(stringResource(R.string.import_fonts), Modifier.padding(start = 10.dp), color = Am.OnDark, fontSize = 14.sp, maxLines = 1)
                }
                Spacer(Modifier.height(14.dp))
                Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Google", color = Am.Gold.copy(alpha = .8f), fontSize = 11.sp)
                    Text("Fontsource", color = Am.Cool.copy(alpha = .8f), fontSize = 11.sp)
                    Text("Fontshare", color = Am.Favorite.copy(alpha = .8f), fontSize = 11.sp)
                }
            }
        } }

        Presence(detail != null) {
            val selection = lastDetail ?: return@Presence
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().presenceScrim(Color.Black.copy(alpha = .6f)).clickable { detail = null })
                FontDetailSheet(
                    library = library,
                    selection = selection,
                    previewText = previewText,
                    onPreviewText = { previewText = it.take(60) },
                    onClose = { detail = null },
                    onUse = { name -> choose(name) },
                    onRemove = { name ->
                        detail = null
                        deleting = local.saved.firstOrNull { it.name.xml == name }
                            ?: FontEntry(FontName.parse(name), selection.category, selection.languages, saved = true)
                    },
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .then(if (app.absentmotion.ui.adaptive.LocalAdaptiveSpace.current?.wide == true) Modifier.widthIn(max = 520.dp) else Modifier)
                        .heightIn(max = 620.dp).presence(rise = 20.dp, slide = 0f),
                )
            }
        }

        if (loading) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .45f)).clickable(interactionSource = null, indication = null) {}, contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Am.Gold, strokeWidth = 2.5.dp, modifier = Modifier.size(34.dp))
                Text(stringResource(R.string.font_loading_fonts), Modifier.padding(top = 12.dp), color = Color.White, fontSize = 13.sp)
            }
        }
    }

    deleting?.let { entry ->
        val imported = entry.name.source == FontName.IMPORTED
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(if (imported) R.string.remove_this_imported_font else R.string.font_remove_download)) },
            text = {
                Text(
                    if (imported) entry.name.label else stringResource(R.string.font_remove_download_body, entry.name.family),
                    color = Am.OnDarkDim, fontSize = 13.sp,
                )
            },
            confirmButton = {
                DialogPill(stringResource(if (imported) R.string.delete_font else R.string.font_remove)) {
                    if (imported) library.deleteImported(entry.name.xml) else library.forgetSaved(entry.name.xml)
                    deleting = null
                    revision++
                }
            },
            dismissButton = { DialogPill(stringResource(R.string.cancel), primary = false, editor = true) { deleting = null } },
            containerColor = Am.Field, titleContentColor = Am.OnDark, textContentColor = Am.OnDark,
        )
    }
    error?.let { failure ->
        AlertDialog(
            onDismissRequest = { error = null },
            title = { Text(stringResource(failure.title)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(stringResource(failure.body, failure.detail), color = Am.OnDarkDim, fontSize = 13.sp) } },
            confirmButton = { DialogPill(stringResource(R.string.ok)) { error = null } },
            containerColor = Am.Field, titleContentColor = Am.OnDark, textContentColor = Am.OnDark,
        )
    }
}

private val HomeIconsDownload get() = app.absentmotion.ui.home.HomeIcons.Download

@Composable
private fun ProviderHeader(source: FontSource, count: Int) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        SourceDot(source, Modifier.size(7.dp))
        Text(stringResource(SourceLabels.getValue(source)), Modifier.padding(start = 7.dp), color = Am.OnDark, fontSize = 14.sp,
            fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
        Text("$count", Modifier.padding(start = 7.dp), color = Am.Faint, fontSize = 11.sp)
        HorizontalDivider(Modifier.weight(1f).padding(start = 10.dp), thickness = 1.dp, color = BrowserLine)
    }
}

@Composable
private fun SectionHeader(label: String, count: Int) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Am.OnDark, fontSize = 14.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
        Text("$count", Modifier.padding(start = 7.dp), color = Am.Faint, fontSize = 11.sp)
        HorizontalDivider(Modifier.weight(1f).padding(start = 10.dp), thickness = 1.dp, color = BrowserLine)
    }
}

@Composable
private fun CategoryChip(label: String, active: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.height(28.dp).clip(RoundedCornerShape(14.dp))
            .background(if (active) Am.Chosen else Am.Button)
            .border(if (active) 1.dp else 0.dp, if (active) Am.Accent.copy(alpha = .55f) else Color.Transparent, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick).padding(horizontal = 11.dp),
        Alignment.Center,
    ) {
        Text(label, color = if (active) Am.AccentLit else Am.OnDarkDim, fontSize = 11.sp, maxLines = 1)
    }
}

@Composable
private fun SourceDot(source: FontSource, modifier: Modifier = Modifier, onAccent: Boolean = false) {
    val color = when (source) {
        FontSource.Google -> Am.Gold
        FontSource.Fontsource -> Am.Cool
        FontSource.Fontshare -> Am.Favorite
        FontSource.Saved -> Am.Accent
        FontSource.Imported -> Am.Caption
        FontSource.Device -> Am.OnDarkDim
        FontSource.App -> Am.AccentLit
        else -> Am.Faint
    }
    Box(modifier.clip(RoundedCornerShape(4.dp)).background(if (onAccent) Am.OnAccent.copy(alpha = .6f) else color))
}

@Composable
private fun ProviderTag(source: String, modifier: Modifier = Modifier) {
    val (label, color) = when (source) {
        FontName.GOOGLE -> "G" to Am.Gold
        FontName.FONTSOURCE -> "FS" to Am.Cool
        FontName.FONTSHARE -> "F" to Am.Favorite
        FontName.IMPORTED -> stringResource(R.string.font_imported).take(1) to Am.Caption
        else -> "•" to Am.Faint
    }
    Box(modifier.clip(RoundedCornerShape(5.dp)).background(color.copy(alpha = .16f)).border(0.5.dp, color.copy(alpha = .38f), RoundedCornerShape(5.dp)).padding(horizontal = 5.dp, vertical = 2.dp)) {
        Text(label, color = color, fontSize = 9.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun FontCard(
    library: FontLibrary,
    name: String,
    label: String,
    source: String,
    styles: Int,
    installed: Boolean,
    previewText: String,
    favourite: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    onFavourite: () -> Unit,
) {
    val cardShape = RoundedCornerShape(12.dp)
    Box(
        Modifier.fillMaxWidth().height(124.dp).clip(cardShape)
            .background(Brush.linearGradient(listOf(Am.Field, Am.PanelInset)))
            .border(0.5.dp, if (installed) Am.Accent.copy(alpha = .32f) else BrowserLine, cardShape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        if (installed) Box(Modifier.fillMaxWidth().height(2.dp).background(Brush.horizontalGradient(listOf(Am.Accent, Am.Cool, Color.Transparent))))
        ProviderTag(source, Modifier.align(Alignment.TopStart).padding(start = 8.dp, top = 7.dp))
        Box(Modifier.align(Alignment.TopEnd).padding(end = 7.dp, top = 6.dp), contentAlignment = Alignment.Center) {
            if (installed) Icon(TextIcons.Tick, null, Modifier.size(14.dp), tint = Am.Accent.copy(alpha = .75f))
            else Icon(app.absentmotion.ui.home.HomeIcons.Download, stringResource(R.string.font_downloads_when_chosen), Modifier.size(14.dp), tint = Am.OnDark.copy(alpha = .28f))
        }
        FontPreview(
            library, name, previewText.ifBlank { "Aa" }.take(18),
            Modifier.align(Alignment.Center).padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 14.dp).fillMaxWidth().height(54.dp),
            fontSize = 25.sp,
        )
        Column(Modifier.align(Alignment.BottomStart).padding(start = 9.dp, end = 28.dp, bottom = 7.dp)) {
            Text(label, color = Am.OnDark, fontSize = 11.sp, lineHeight = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (styles > 1) Text(stringResource(R.string.font_weights_available, styles), color = Am.Faint, fontSize = 9.sp, maxLines = 1)
        }
        FavouriteStar(favourite, onFavourite, stringResource(R.string.font_favorite), Modifier.align(Alignment.BottomEnd).size(30.dp),
            starSize = 17.dp, offTint = Am.OnDark.copy(alpha = .3f), holdName = true)
    }
}

@Composable
private fun RecentRail(library: FontLibrary, entries: List<FontEntry>, previewText: String, onPick: (FontEntry) -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.font_recent), color = Am.OnDark, fontSize = 14.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
            HorizontalDivider(Modifier.weight(1f).padding(start = 10.dp), thickness = 1.dp, color = BrowserLine)
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(7.dp), contentPadding = PaddingValues(bottom = 4.dp)) {
            items(entries.take(12), key = { it.name.xml }) { entry ->
                Column(
                    Modifier.width(104.dp).height(74.dp).clip(RoundedCornerShape(10.dp))
                        .background(Brush.verticalGradient(listOf(Am.Chosen.copy(alpha = .5f), Am.Field)))
                        .border(0.5.dp, Am.Accent.copy(alpha = .22f), RoundedCornerShape(10.dp))
                        .clickable { onPick(entry) }.padding(horizontal = 7.dp, vertical = 5.dp),
                ) {
                    FontPreview(library, entry.name.xml, previewText.ifBlank { "Aa" }.take(8), Modifier.fillMaxWidth().height(36.dp), fontSize = 18.sp)
                    Text(entry.name.label, color = Am.OnDark, fontSize = 9.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 10.sp)
                }
            }
        }
    }
}

@Composable
private fun LoadingRow() {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        repeat(3) { index ->
            Box(
                Modifier.weight(1f).height(118.dp).clip(RoundedCornerShape(12.dp))
                    .background(Brush.verticalGradient(listOf(Am.Field.copy(alpha = .9f - index * .1f), Am.PanelInset))),
            )
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(13.dp), color = Am.Cool, strokeWidth = 1.5.dp)
        Text(stringResource(R.string.font_loading_fonts), Modifier.padding(start = 8.dp), color = Am.Caption, fontSize = 11.sp)
    }
}

@Composable
private fun CommercialFontCard(query: String, similar: List<String>, onImport: () -> Unit, onSimilar: (String) -> Unit, onOnline: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Am.AccentDeep.copy(alpha = .55f)).padding(14.dp)) {
        Text(stringResource(R.string.font_commercial_title), color = Am.OnDark, fontSize = 14.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
        Text(stringResource(R.string.font_commercial_body, query), Modifier.padding(top = 4.dp), color = Am.OnDarkDim, fontSize = 11.sp, lineHeight = 16.sp)
        Row(Modifier.padding(top = 10.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            FontCardAction(stringResource(R.string.font_import_file), onImport)
            FontCardAction(stringResource(R.string.font_find_online), onOnline)
        }
        if (similar.isNotEmpty()) {
            Text(stringResource(R.string.font_try_similar), Modifier.padding(top = 11.dp), color = Am.Caption, fontSize = 10.sp)
            Row(Modifier.padding(top = 5.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                similar.forEach { name -> FontCardAction(name) { onSimilar(name) } }
            }
        }
    }
}

@Composable
private fun FontCardAction(label: String, onClick: () -> Unit) {
    Text(
        label,
        Modifier.clip(RoundedCornerShape(7.dp)).background(Am.Button).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 6.dp),
        color = Am.OnDark, fontSize = 11.sp, maxLines = 1,
    )
}

@Composable
private fun EmptyState(text: String, saved: Boolean) {
    Column(Modifier.fillMaxWidth().padding(vertical = 34.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(54.dp).clip(RoundedCornerShape(16.dp)).background(Am.Field), contentAlignment = Alignment.Center) {
            Icon(if (saved) app.absentmotion.ui.home.HomeIcons.Download else TextIcons.Search, null, Modifier.size(24.dp), tint = Am.Faint)
        }
        Text(text, Modifier.padding(top = 12.dp, start = 28.dp, end = 28.dp), color = Am.Caption, fontSize = 12.sp, textAlign = TextAlign.Center, lineHeight = 17.sp)
    }
}

@Composable
private fun SavedShortcut(open: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Am.Button).clickable(onClick = open).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(Am.AccentDeep), contentAlignment = Alignment.Center) {
            Icon(TextIcons.Search, null, Modifier.size(18.dp), tint = Am.Accent)
        }
        Column(Modifier.weight(1f).padding(start = 11.dp)) {
            Text(stringResource(R.string.font_browse_count, "2,000+"), color = Am.OnDark, fontSize = 13.sp)
            Text("Google · Fontsource · Fontshare", color = Am.Caption, fontSize = 10.sp)
        }
        Icon(ChromeIcons.ChevronDown, null, Modifier.size(17.dp), tint = Am.Faint)
    }
}

@Composable
private fun FontDetailSheet(
    library: FontLibrary,
    selection: FontSelection,
    previewText: String,
    onPreviewText: (String) -> Unit,
    onClose: () -> Unit,
    onUse: (String) -> Unit,
    onRemove: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val revision by library.revision.collectAsState()
    val progress by library.progress.collectAsState()
    val scope = rememberCoroutineScope()
    var weight by remember(selection.name.xml) { mutableIntStateOf(selection.name.weight) }
    var italic by remember(selection.name.xml) { mutableStateOf(selection.name.italic) }
    var text by remember(selection.name.xml) { mutableStateOf(previewText.ifBlank { PreviewSamples.first() }) }
    var animate by remember { mutableStateOf(false) }
    var size by remember { mutableStateOf(30f) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val weights = selection.weights.filter { it in 100..900 }.ifEmpty { setOf(selection.name.weight) }
    val slanted = italic && selection.italics.isNotEmpty()
    val chosen = FontName(selection.name.source, selection.name.family, weight, slanted)
    val ready by produceState(selection.imported || selection.bundled, chosen.xml, revision) {
        value = withContext(Dispatchers.IO) { selection.imported || selection.bundled || library.localFile(chosen.xml) != null }
    }
    val activeProgress = progress?.takeIf { it.family == selection.name.family && it.source == selection.name.source }
    val hasExtra = !selection.imported && !selection.bundled && library.hasDownload(chosen.xml)
    val downloading = busy || activeProgress?.active == true

    fun download(use: Boolean) {
        if (busy) return
        scope.launch {
            busy = true
            error = null
            val file = withContext(Dispatchers.IO) { library.resolve(chosen.xml, download = true, text = text) }
            busy = false
            if (file == null) error = library.lastError ?: context.getString(R.string.font_load_failed_body)
            else if (use) { library.remember(chosen.xml); onUse(chosen.xml) }
        }
    }

    Column(modifier.clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp)).background(Am.Panel).presence(slide = 0f).verticalScroll(rememberScrollState())) {
        Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 12.dp, top = 14.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ProviderTag(selection.name.source)
                    Text(selection.name.family, Modifier.padding(start = 8.dp), color = Am.OnDark, fontSize = 19.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(
                    listOfNotNull(
                        CategoryLabels[selection.category]?.let { stringResource(it) },
                        if (selection.weights.size > 1) stringResource(R.string.font_weights_available, selection.weights.size) else null,
                        if (selection.imported) stringResource(R.string.font_imported) else null,
                    ).joinToString(" · "),
                    Modifier.padding(top = 3.dp), color = Am.Caption, fontSize = 11.sp, maxLines = 1,
                )
            }
            Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
                Icon(ChromeIcons.CloseThick, stringResource(R.string.action_close), Modifier.size(17.dp), tint = Am.OnDarkDim)
            }
        }

        Box(Modifier.padding(horizontal = 16.dp).fillMaxWidth().height(166.dp).clip(RoundedCornerShape(14.dp)).background(Brush.verticalGradient(listOf(Am.Deepest, Am.PanelInset)))) {
            Canvas(Modifier.fillMaxSize()) {
                val step = this.size.height / 4f
                for (line in 1..3) drawLine(Am.Line.copy(alpha = .55f), androidx.compose.ui.geometry.Offset(0f, step * line), androidx.compose.ui.geometry.Offset(this.size.width, step * line), 1f)
                drawCircle(Am.Accent.copy(alpha = .055f), radius = this.size.minDimension * .72f, center = androidx.compose.ui.geometry.Offset(this.size.width * .82f, this.size.height * .18f))
            }
            if (!ready) {
                Row(Modifier.align(Alignment.TopEnd).padding(10.dp).clip(RoundedCornerShape(9.dp)).background(Am.Field.copy(alpha = .85f)).padding(horizontal = 7.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(app.absentmotion.ui.home.HomeIcons.Download, null, Modifier.size(12.dp), tint = Am.Cool)
                    Text(stringResource(R.string.font_downloads_when_chosen), Modifier.padding(start = 4.dp), color = Am.Caption, fontSize = 9.sp)
                }
            }
            LiveSpecimen(library, chosen.xml, text, size, animate && ready, Modifier.align(Alignment.Center).fillMaxWidth().padding(horizontal = 18.dp, vertical = 18.dp))
            Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(5.dp).clip(RoundedCornerShape(3.dp)).background(if (ready) Am.Accent else Am.Faint))
                Text(if (ready) stringResource(R.string.font_downloaded) else selection.name.family, Modifier.padding(start = 5.dp), color = if (ready) Am.Accent else Am.Faint, fontSize = 9.sp)
                Spacer(Modifier.width(10.dp))
                Text(if (animate) stringResource(R.string.font_live_preview) else stringResource(R.string.font_animate), Modifier.clip(RoundedCornerShape(6.dp)).clickable { animate = !animate }.background(if (animate) Am.AccentDeep else Am.Field).padding(horizontal = 6.dp, vertical = 2.dp),
                    color = if (animate) Am.Accent else Am.OnDarkDim, fontSize = 9.sp)
            }
        }

        Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Aa", color = Am.Accent, fontSize = 15.sp)
            BasicTextField(
                text, { text = it.take(60); onPreviewText(it) }, Modifier.weight(1f).padding(horizontal = 10.dp).height(30.dp),
                textStyle = TextStyle(color = Am.OnDark, fontSize = 13.sp).withUiFont(), singleLine = true,
                cursorBrush = SolidColor(Am.Accent),
                decorationBox = { inner -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) { if (text.isEmpty()) Text(stringResource(R.string.font_preview_placeholder), color = Am.OnDark.copy(alpha = .3f), fontSize = 13.sp); inner() } },
            )
            Text("${size.toInt()}", color = Am.Caption, fontSize = 11.sp, maxLines = 1)
        }
        if (!selection.imported) {
            val sorted = weights.sorted()
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.font_detail_weights), Modifier.padding(end = 3.dp), color = Am.Caption, fontSize = 11.sp, maxLines = 1)
                sorted.forEach { option ->
                    val active = option == weight
                    Box(Modifier.clip(RoundedCornerShape(9.dp)).background(if (active) Am.Accent else Am.Field).border(0.5.dp, if (active) Am.Accent else BrowserLine, RoundedCornerShape(9.dp))
                        .clickable { weight = option }.padding(horizontal = 9.dp, vertical = 4.dp), Alignment.Center) {
                        Text("$option", color = if (active) Am.OnAccent else Am.OnDarkDim, fontSize = 11.sp, maxLines = 1)
                    }
                }
                if (selection.italics.isNotEmpty()) {
                    val active = italic
                    Box(Modifier.clip(RoundedCornerShape(9.dp)).background(if (active) Am.AccentDeep else Am.Field).border(0.5.dp, if (active) Am.Accent else BrowserLine, RoundedCornerShape(9.dp))
                        .clickable { italic = !italic }.padding(horizontal = 9.dp, vertical = 4.dp), Alignment.Center) {
                        Text(stringResource(R.string.font_italic), color = if (active) Am.Accent else Am.OnDarkDim, fontSize = 11.sp, maxLines = 1)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.font_detail_size), color = Am.Caption, fontSize = 11.sp)
                app.absentmotion.ui.editor.panels.ThinSlider(
                    size, { size = it }, Modifier.weight(1f).padding(horizontal = 10.dp),
                    valueRange = 16f..56f,
                )
                Text("Aa", color = Am.OnDarkDim, fontSize = 12.sp)
            }
        }
        if (downloading) FontProgressSteps(
            activeProgress ?: FontProgress(selection.name.family, selection.name.source, FontStage.Lookup),
            Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
        )
        error?.let {
            Text(it, Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp), color = Am.Warning, fontSize = 11.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (hasExtra) Text(stringResource(R.string.font_remove_download), Modifier.clickable { onRemove(chosen.xml) }, color = Am.Caption, fontSize = 11.sp)
            Spacer(Modifier.weight(1f))
            if (ready) {
                Text(stringResource(R.string.font_saved_on_device), Modifier.padding(end = 10.dp), color = Am.Accent, fontSize = 10.sp, maxLines = 1)
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, bottom = 18.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            if (!ready) DialogPill(stringResource(R.string.font_download_and_preview), Modifier.weight(1f), primary = true, enabled = !busy) { download(false) }
            else DialogPill(stringResource(R.string.font_use_font), Modifier.weight(1f), primary = true) { onUse(chosen.xml) }
        }
    }
}

@Composable
private fun LiveSpecimen(library: FontLibrary, name: String, text: String, size: Float, animate: Boolean, modifier: Modifier = Modifier) {
    val family = rememberFontFamily(library, name, download = false)
    val sweep = if (animate) {
        val transition = rememberInfiniteTransition(label = "specimen")
        transition.animateFloat(
            0f, 1f, infiniteRepeatable(tween(2600, easing = LinearEasing), RepeatMode.Restart), label = "sweep",
        ).value
    } else 0f
    val brush = if (animate) {
        Brush.linearGradient(
            listOf(Am.OnDark, Am.AccentLit, Am.Gold, Am.Cool, Am.OnDark),
            start = androidx.compose.ui.geometry.Offset(-700f + sweep * 1600f, 0f),
            end = androidx.compose.ui.geometry.Offset(300f + sweep * 1600f, 400f),
        )
    } else SolidColor(Am.OnDark)
    val scale = if (animate) 1f + .012f * sin(sweep * Math.PI * 2).toFloat() else 1f
    Text(
        text.ifBlank { "Aa" }.let { if (it.length > 70) it.take(70) else it },
        modifier.fillMaxWidth().graphicsLayer { scaleX = scale; scaleY = scale },
        color = if (animate) Color.Unspecified else Am.OnDark,
        fontFamily = family,
        fontSize = size.sp,
        lineHeight = (size * 1.12f).sp,
        textAlign = TextAlign.Center,
        maxLines = 3,
        softWrap = true,
        style = TextStyle(brush = brush, platformStyle = app.absentmotion.platform.fontPreviewStyle(), textDirection = androidx.compose.ui.text.style.TextDirection.Content),
    )
}

@Composable
internal fun FontProgressSteps(progress: FontProgress?, modifier: Modifier = Modifier) {
    val stages = listOf(
        FontStage.Lookup to R.string.font_step_lookup,
        FontStage.Styles to R.string.font_step_styles,
        FontStage.Download to R.string.font_step_download,
        FontStage.Install to R.string.font_step_install,
        FontStage.Ready to R.string.font_step_ready,
    )
    val current = stageIndex(progress?.stage)
    Column(modifier.fillMaxWidth()) {
        stages.forEach { (stage, label) ->
            val index = stageIndex(stage)
            val finished = progress?.stage == FontStage.Ready
            val done = progress != null && current >= 0 && (index < current || finished)
            val active = progress != null && index == current && progress.stage != FontStage.Failed && !finished
            Row(Modifier.fillMaxWidth().height(24.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
                    when {
                        done -> Icon(TextIcons.Tick, null, Modifier.size(12.dp), tint = Am.Accent)
                        active -> CircularProgressIndicator(Modifier.size(11.dp), color = Am.Cool, strokeWidth = 1.4.dp)
                        else -> Box(Modifier.size(5.dp).clip(RoundedCornerShape(3.dp)).background(Am.Faint.copy(alpha = .5f)))
                    }
                }
                Text(stringResource(label), Modifier.padding(start = 8.dp).weight(1f), color = when { active -> Am.OnDark; done -> Am.Caption else -> Am.Faint }, fontSize = 11.sp, maxLines = 1)
                if (stage == FontStage.Download && active) {
                    val fraction = progress.fraction
                    Text(
                        if (progress.totalBytes > 0L)
                            "${(fraction ?: 0f).times(100).toInt()}% · ${formatBytes(progress.doneBytes)} / ${formatBytes(progress.totalBytes)}"
                        else stringResource(R.string.font_loading_fonts),
                        color = Am.Cool, fontSize = 10.sp, maxLines = 1,
                    )
                }
            }
            if (stage == FontStage.Download && active) {
                val fraction = progress.fraction
                Box(Modifier.fillMaxWidth().padding(start = 22.dp, bottom = 3.dp).height(3.dp).clip(RoundedCornerShape(2.dp)).background(Am.Well)) {
                    Box(Modifier.fillMaxWidth(fraction ?: 0f).height(3.dp).background(Brush.horizontalGradient(listOf(Am.Cool, Am.Accent))))
                }
            }
        }
        progress?.error?.takeIf { it.isNotBlank() }?.let {
            Text(it, Modifier.fillMaxWidth().padding(top = 3.dp), color = Am.Warning, fontSize = 10.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun stageIndex(stage: FontStage?): Int = when (stage) {
    FontStage.Lookup -> 0
    FontStage.Styles -> 1
    FontStage.Download -> 2
    FontStage.Install -> 3
    FontStage.Ready -> 4
    FontStage.Failed -> -1
    null -> -1
}

private fun FontSource.provider(): FontProvider? = when (this) {
    FontSource.Google -> FontProvider.Google
    FontSource.Fontsource -> FontProvider.Fontsource
    FontSource.Fontshare -> FontProvider.Fontshare
    else -> null
}

@Composable
private fun browserTitle(source: FontSource, categories: Set<Int>, language: Int): String = when {
    source == FontSource.Saved -> stringResource(R.string.font_title_saved)
    source == FontSource.Imported -> stringResource(R.string.font_title_imported)
    source == FontSource.Device -> stringResource(R.string.font_title_device)
    source == FontSource.App -> stringResource(R.string.font_title_app)
    source == FontSource.Google -> stringResource(R.string.font_title_google)
    source == FontSource.Fontsource -> stringResource(R.string.font_title_fontsource)
    source == FontSource.Fontshare -> stringResource(R.string.font_title_fontshare)
    categories.size == 1 && language == 0 -> stringResource(R.string.font_title_category, stringResource(CategoryLabels.getValue(categories.single())))
    language != 0 -> stringResource(R.string.font_title_language, stringResource(LanguageLabels[language] ?: R.string.all_languages))
    else -> stringResource(R.string.font_title_all)
}

@Composable
private fun subtitle(source: FontSource, local: LocalFonts, remote: Map<FontSource, List<GoogleFamily>>, loading: Boolean): String = when {
    loading -> stringResource(R.string.font_loading_fonts)
    source == FontSource.All -> "Google · Fontsource · Fontshare"
    source == FontSource.Saved -> stringResource(R.string.font_use_anytime)
    source == FontSource.Imported -> "${local.imported.size} · TTF · OTF · WOFF"
    source == FontSource.Device -> "${local.device.size} · system fonts"
    source == FontSource.App -> "${local.app.size} · bundled fonts"
    else -> remote[source]?.size?.let { "$it ${stringResource(R.string.font_title_all).lowercase()}" } ?: stringResource(R.string.font_loading_fonts)
}

private val DrawerShape = RoundedCornerShape(8.dp)

@Composable
private fun DrawerLabel(text: String) {
    Text(text, Modifier.padding(start = 2.dp, bottom = 8.dp), color = Am.Caption, fontSize = 12.sp, maxLines = 1)
}

private class FontError(@StringRes val title: Int, @StringRes val body: Int, val detail: String = "")

private val FontReasons = mapOf(
    FontProblem.NotFont to R.string.font_reason_not_font, FontProblem.Unsupported to R.string.font_reason_unsupported,
    FontProblem.TooLarge to R.string.font_reason_too_large, FontProblem.AlreadyImported to R.string.font_reason_duplicate,
    FontProblem.Corrupted to R.string.font_reason_corrupted, FontProblem.Unreadable to R.string.font_reason_unreadable,
    FontProblem.NoFonts to R.string.font_reason_zip_empty, FontProblem.ZipTooBig to R.string.font_reason_zip_too_big,
)

private val CategoryLabels = mapOf(
    1 to R.string.font_category_sans_serif, 2 to R.string.font_category_serif, 3 to R.string.font_category_display,
    4 to R.string.font_category_handwriting, 5 to R.string.font_category_monospace, 110 to R.string.font_favorite, 100 to R.string.font_imported,
    101 to R.string.font_source_device,
)

private val SourceLabels = mapOf(
    FontSource.All to R.string.font_source_all, FontSource.Saved to R.string.font_source_saved,
    FontSource.Imported to R.string.font_imported, FontSource.App to R.string.font_source_app,
    FontSource.Device to R.string.font_source_device, FontSource.Google to R.string.font_source_google,
    FontSource.Fontsource to R.string.font_source_fontsource, FontSource.Fontshare to R.string.font_source_fontshare,
)

private val SortingLabels = linkedMapOf("Popular" to R.string.font_sort_popular, "Alphabetical" to R.string.font_sort_alphabetical)

private val LanguageLabels = mapOf(
    1 to R.string.font_language_arabic, 3 to R.string.font_language_bengali, 5 to R.string.font_language_chinese_simplified,
    6 to R.string.font_language_chinese_traditional, 7 to R.string.font_language_cyrillic, 8 to R.string.font_language_cyrillic_extended,
    9 to R.string.font_language_devanagari, 12 to R.string.font_language_greek, 13 to R.string.font_language_greek_extended,
    16 to R.string.font_language_hebrew, 17 to R.string.font_language_japanese, 20 to R.string.font_language_korean,
    22 to R.string.font_language_latin, 23 to R.string.font_language_latin_extended, 31 to R.string.font_language_thai,
    33 to R.string.font_language_vietnamese,
)

private fun daFontUrl(query: String) = "https://www.dafont.com/search.php?q=" + java.net.URLEncoder.encode(query.ifBlank { "modern" }, "UTF-8")

private fun commercialFontUrl(query: String) = "https://www.1001fonts.com/search.html?search=" + java.net.URLEncoder.encode(query.ifBlank { "script" }, "UTF-8")

@Composable
internal fun FontIconButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, modifier: Modifier = Modifier, tint: Color = Am.OnDark, onClick: () -> Unit) {
    Box(modifier.size(42.dp).tutorialGuard().clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, label, Modifier.size(24.dp), tint = tint)
        HoldName(label)
    }
}

@Composable
internal fun rememberFontFamily(library: FontLibrary, name: String, download: Boolean = true): FontFamily? {
    val downloads by library.revision.collectAsState()
    return produceState<FontFamily?>(null, name, downloads) {
        if (download) library.resolve(name)
        value = withContext(Dispatchers.IO) { library.composeFamily(name) }
    }.value
}

@Composable
internal fun FontPreview(
    library: FontLibrary,
    name: String,
    content: String,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = 20.sp,
    maxLines: Int = 1,
) {
    val downloads by library.revision.collectAsState()
    val state by produceState<Pair<FontFamily?, Boolean>>(null to false, name, downloads) {
        value = withContext(Dispatchers.IO) { library.composeFamily(name) to library.uppercaseOnly(name) }
    }
    val shown = if (state.second) content.uppercase() else content
    Box(modifier, contentAlignment = Alignment.Center) {
        Text(shown, fontFamily = state.first, color = Am.OnDark, fontSize = fontSize, maxLines = maxLines, softWrap = false,
            style = TextStyle(platformStyle = app.absentmotion.platform.fontPreviewStyle(), textDirection = androidx.compose.ui.text.style.TextDirection.Content))
    }
}
