package app.absentmotion.ui.editor

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.absentmotion.R
import app.absentmotion.ai.AiAction
import app.absentmotion.ai.AiTools
import app.absentmotion.editor.EditorPanel
import app.absentmotion.editor.EditorState
import app.absentmotion.editor.colorStory
import app.absentmotion.editor.echoTrail
import app.absentmotion.editor.kenBurns
import app.absentmotion.editor.split
import app.absentmotion.editor.addText
import app.absentmotion.editor.duplicateSelected
import app.absentmotion.editor.deleteSelected
import app.absentmotion.model.shownName
import app.absentmotion.platform.BackHandler
import app.absentmotion.ui.editor.effects.AiProgressDialog
import app.absentmotion.ui.theme.Am
import kotlinx.coroutines.launch

/**
 * A deliberately smaller, CapCut-style phone workspace. It keeps the same
 * project, preview, timeline and undo stack as the classic AM editor, but
 * puts the everyday actions on one scrolling rail so a new editor can cut,
 * add text, remove a background and export without hunting through panels.
 * Every advanced control still lives behind More, which opens the same
 * layer tools as the classic layout.
 */
@Composable
internal fun CapCutEditorBody(state: EditorState, onExit: () -> Unit, addLibrary: AddLibrary) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ai = remember(state, context, scope) { AiTools(context.applicationContext, state, scope) }
    val layer = state.selectedLayer
    val image = layer?.mediaFill?.video == false
    BackHandler(state.addOpen) { state.addOpen = false }
    BackHandler(!state.addOpen && state.panel != EditorPanel.Tools) { state.panel = EditorPanel.Tools }

    BoxWithConstraints(Modifier.fillMaxSize().background(Am.TopBar).systemBarsPadding().displayCutoutPadding().imePadding()) {
        val availableHeight = maxHeight
        Column(Modifier.fillMaxSize()) {
            CapCutTopBar(state, onExit)
            Box(Modifier.fillMaxWidth().weight(1f)) {
                Preview(state, Modifier.fillMaxSize())
                (state.drawing as? app.absentmotion.editor.PointMode)?.let { PointOverlay(state, it, Modifier.fillMaxSize()) }
                if (state.settings.transitionInPreview) TransitionButton(state, Modifier.align(Alignment.BottomStart).padding(12.dp))
                HistoryNotes(state, Modifier.align(Alignment.BottomCenter))
            }
            Box(Modifier.fillMaxWidth().height(46.dp)) {
                PlayBar(state, Modifier.fillMaxSize())
                LevelMeter(state, Modifier.align(Alignment.BottomStart).fillMaxWidth().height(2.1.dp))
            }
            val wanted = state.settings.timelineHeightDp.takeIf { it >= 180 }?.dp ?: 240.dp
            // The rail, selection bar and two 46 dp bars already use vertical
            // space, so give the timeline only what is left above a usable preview.
            val chrome = 46.dp + 46.dp + 16.dp + 42.dp + 76.dp
            val lower = minOf(wanted, (availableHeight - chrome - 120.dp).coerceAtLeast(140.dp))
            val scroll = rememberScrollState()
            LaunchedEffect(scroll) { snapshotFlow { scroll.maxValue }.collect { scroll.scrollTo(it) } }
            TimelineResizeHandle(state, lower, (availableHeight * 0.62f).coerceAtLeast(320.dp))
            Box(
                Modifier.fillMaxWidth().height(lower).background(Am.TimelineBg)
                    .verticalScroll(scroll, enabled = lower < wanted && !(state.settings.timelineDeckSwitch && state.timelineDeck != 0)),
            ) {
                Box(Modifier.fillMaxWidth().height(wanted)) {
                    TimelineDeckContent(state, Modifier.fillMaxSize()) { Timeline(state, Modifier.fillMaxSize()) }
                    LowerPanels(state, addLibrary)
                }
            }
            if (layer != null) CapCutSelectionBar(state)
            CapCutRail(
                image = image,
                selected = layer != null,
                aiBusy = ai.running != null,
                onAdd = { state.playing = false; state.requestedAddTab = 0; state.addOpen = true },
                onSplit = { state.playing = false; state.addOpen = false; state.split() },
                onText = { state.playing = false; state.addOpen = false; state.addText() },
                onAudio = { state.playing = false; state.requestedAddTab = 2; state.addOpen = true },
                onEffects = { state.playing = false; state.addOpen = false; state.effectCategory = null; state.effectBrowserOpen = true },
                onCutout = {
                    val target = state.selectedId
                    if (target == null || !image) {
                        Toast.makeText(context, context.getString(R.string.ai_select_image_layer), Toast.LENGTH_SHORT).show()
                    } else {
                        state.playing = false
                        state.addOpen = false
                        ai.apply(AiAction.Background, confirmed = true, target = target)
                    }
                },
                onMotion = {
                    state.addOpen = false
                    if (state.kenBurns()) {
                        Toast.makeText(context, context.getString(R.string.feature_kenburns_done), Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(context, context.getString(R.string.ai_select_media_layer), Toast.LENGTH_SHORT).show()
                    }
                },
                onEcho = {
                    state.addOpen = false
                    if (state.echoTrail()) {
                        Toast.makeText(context, context.getString(R.string.feature_echo_done), Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(context, context.getString(R.string.ai_select_media_layer), Toast.LENGTH_SHORT).show()
                    }
                },
                onPalette = {
                    state.addOpen = false
                    if (layer == null || !image) {
                        Toast.makeText(context, context.getString(R.string.ai_select_image_layer), Toast.LENGTH_SHORT).show()
                    } else {
                        val id = layer.id
                        state.playing = false
                        scope.launch {
                            val added = runCatching { state.colorStory(context, id) }.getOrDefault(0)
                            Toast.makeText(
                                context,
                                context.getString(if (added > 0) R.string.feature_palette_done else R.string.feature_palette_failed),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    }
                },
                onMore = { state.addOpen = false; state.panel = EditorPanel.Tools },
            )
        }
    }
    AiProgressDialog(ai)
}

@Composable
private fun CapCutTopBar(state: EditorState, onExit: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(46.dp).background(Am.TopBar), verticalAlignment = Alignment.CenterVertically) {
        CapCutIcon(ChromeIcons.Exit, stringResource(R.string.topbar_exit_to_project_list), Modifier.size(42.dp)) { onExit() }
        Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
            Text(
                state.selectedLayer?.let { it.label.ifBlank { it.shownName() } } ?: state.scene.title,
                color = Am.OnDark, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(stringResource(R.string.settings_editor_layout_capcut), color = Am.Caption, fontSize = 10.sp, maxLines = 1)
        }
        CapCutIcon(ChromeIcons.Undo, stringResource(R.string.play_undo), Modifier.size(38.dp)) { state.undo() }
        CapCutIcon(ChromeIcons.Redo, stringResource(R.string.play_redo), Modifier.size(38.dp)) { state.redo() }
        Box(
            Modifier.padding(end = 8.dp).height(30.dp).clip(RoundedCornerShape(7.dp)).background(Am.Accent)
                .clickable { state.playing = false; state.exportOpen = true }.padding(horizontal = 13.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(stringResource(R.string.export), color = Am.OnAccent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun CapCutSelectionBar(state: EditorState) {
    Row(
        Modifier.fillMaxWidth().height(42.dp).background(Am.Panel).horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CapCutPill(stringResource(R.string.a11y_split)) { state.playing = false; state.addOpen = false; state.split() }
        CapCutPill(stringResource(R.string.home_duplicate)) { state.addOpen = false; state.duplicateSelected() }
        CapCutPill(stringResource(R.string.topbar_delete_layer)) { state.addOpen = false; state.deleteSelected() }
        CapCutPill(stringResource(R.string.topbar_layer_menu), selected = true) { state.addOpen = false; state.panel = EditorPanel.Tools }
    }
}

@Composable
private fun CapCutPill(label: String, selected: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(50)).background(if (selected) Am.Accent else Am.Field)
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (selected) Am.OnAccent else Am.OnDark, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun CapCutRail(
    image: Boolean,
    selected: Boolean,
    aiBusy: Boolean,
    onAdd: () -> Unit,
    onSplit: () -> Unit,
    onText: () -> Unit,
    onAudio: () -> Unit,
    onEffects: () -> Unit,
    onCutout: () -> Unit,
    onMotion: () -> Unit,
    onEcho: () -> Unit,
    onPalette: () -> Unit,
    onMore: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(76.dp).background(Am.Button).horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CapCutTool(ChromeIcons.Plus, stringResource(R.string.add_layer), true, onAdd)
        CapCutTool(PanelIcons.Split, stringResource(R.string.a11y_split), selected, onSplit)
        CapCutTool(ChromeIcons.TextTool, stringResource(R.string.add_quick_text), true, onText)
        CapCutTool(ChromeIcons.AudioTab, stringResource(R.string.add_tab_audio), true, onAudio)
        CapCutTool(PanelIcons.Effects, stringResource(R.string.layer_tool_effects), true, onEffects)
        CapCutTool(PanelIcons.Bot, stringResource(R.string.capcut_cutout), image && !aiBusy, onCutout)
        CapCutTool(PanelIcons.Camera, stringResource(R.string.feature_kenburns), true, onMotion)
        CapCutTool(ChromeIcons.Duplicate, stringResource(R.string.feature_echo), selected, onEcho)
        CapCutTool(PanelIcons.Palette, stringResource(R.string.feature_palette), image, onPalette)
        CapCutTool(ChromeIcons.More, stringResource(R.string.topbar_layer_menu), true, onMore)
    }
}

@Composable
private fun CapCutTool(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    Column(
        Modifier.width(68.dp).height(68.dp).clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick).padding(top = 8.dp, bottom = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, Modifier.size(24.dp), tint = if (enabled) Am.OnDark else Am.OnDarkDim.copy(alpha = 0.4f))
        Spacer(Modifier.height(5.dp))
        Text(
            label, Modifier.fillMaxWidth().padding(horizontal = 2.dp),
            color = if (enabled) Am.OnDark else Am.OnDarkDim.copy(alpha = 0.4f),
            fontSize = 9.sp, lineHeight = 10.sp, textAlign = TextAlign.Center, maxLines = 2,
        )
    }
}

@Composable
private fun CapCutIcon(icon: ImageVector, description: String, modifier: Modifier, onClick: () -> Unit) {
    Box(modifier.clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, description, Modifier.size(20.dp), tint = Am.OnDark)
    }
}
