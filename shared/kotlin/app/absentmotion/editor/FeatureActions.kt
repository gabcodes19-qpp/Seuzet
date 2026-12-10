package app.absentmotion.editor

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import app.absentmotion.R
import app.absentmotion.i18n.AppText
import app.absentmotion.library.openableUri
import app.absentmotion.media.decodePicture
import app.absentmotion.model.Easing
import app.absentmotion.model.Keyframe
import app.absentmotion.model.Layer
import app.absentmotion.model.PropRef
import app.absentmotion.model.XmlNode
import app.absentmotion.model.copyLayers
import app.absentmotion.model.formatFloats
import app.absentmotion.model.shownName
import app.absentmotion.model.withKeyframes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * One-tap Ken Burns move for the selected layer. It always writes two smooth
 * keyframes across the clip, so the result is a slow push-in with a small pan
 * instead of a static layer. The direction alternates by layer id to keep
 * repeated photos from looking identical.
 */
fun EditorState.kenBurns(): Boolean {
    val layer = selectedLayer ?: return false
    if (!layer.canMove) return false
    val scene = scene
    val scale = layer.transform("scale", 1f, 1f)
    val location = layer.transform("location", scene.width / 2f, scene.height / 2f, 0f)
    val zoom = 1.075f
    val direction = (layer.id % 4).toInt()
    val dx = scene.width * 0.018f * if (direction % 2 == 0) -1f else 1f
    val dy = scene.height * 0.014f * if (direction < 2) -1f else 1f
    val startScale = formatFloats(floatArrayOf(scale[0], scale[1]))
    val endScale = formatFloats(floatArrayOf(scale[0] * zoom, scale[1] * zoom))
    val startLocation = formatFloats(floatArrayOf(location[0] + dx, location[1] + dy, location[2]))
    val endLocation = formatFloats(floatArrayOf(location[0] - dx, location[1] - dy, location[2]))
    val ease = Easing("cubicBezier", listOf(0.33f, 0f, 0.2f, 1f)).toString()
    val before = scene.node
    edit { current ->
        current.update(layer.id) { target ->
            target
                .withElement(PropRef.Scale, target.keys(PropRef.Scale, startScale).withKeyframes(
                    listOf(Keyframe(0f, startScale), Keyframe(1f, endScale, ease)),
                ))
                .withElement(PropRef.Location, target.keys(PropRef.Location, startLocation).withKeyframes(
                    listOf(Keyframe(0f, startLocation), Keyframe(1f, endLocation, ease)),
                ))
        }
    }
    return this.scene.node !== before
}

/**
 * Echo Trail repeats the selected layer a few times just after it, each copy
 * slightly later and more transparent. Because the copies keep the original
 * animation, moving, scaling or fading clips leave a readable trail behind.
 */
fun EditorState.echoTrail(): Boolean {
    val layer = selectedLayer ?: return false
    if (!layer.canMove) return false
    val scene = scene
    val length = layer.endTime - layer.startTime
    if (length < 120) return false
    val step = (length / 9).coerceIn(45, 160)
    val sceneEnd = scene.totalTime.takeIf { it > 0 } ?: Int.MAX_VALUE
    // Trail into the empty part of the project when possible; otherwise run
    // backwards so the effect still works on a clip that ends at the last frame.
    val forward = layer.endTime + step * 3 <= sceneEnd
    val copies = copyLayers(listOf(layer), preserveOutsideParents = true, newId = scene::freeLayerId)
    val base = copies.single()
    val made = (1..3).mapNotNull { index ->
        val shift = step * index * if (forward) 1 else -1
        val start = (base.startTime + shift).coerceAtLeast(0)
        val end = (base.endTime + shift).coerceAtMost(sceneEnd)
        if (end - start < 2) return@mapNotNull null
        val moved = base.withTimes(start, end)
        val faded = moved.copy(node = moved.node.mapTransform("opacity") { values -> values[0] *= 0.58f / index })
        faded.withLabel(
            listOf(AppText.get(R.string.feature_echo), layer.label.ifBlank { layer.shownName() }, "$index")
                .filter { it.isNotBlank() }.joinToString(" "),
        )
    }
    if (made.isEmpty()) return false
    val layers = scene.layers.toMutableList()
    val at = layers.indexOfFirst { it.id == layer.id }
    if (at < 0) return false
    layers.addAll(at, made)
    edit { it.withLayers(layers) }
    return true
}

private val Layer.canMove: Boolean
    get() = kind !in setOf("audio", "camera", "nullobj", "light")

private fun Layer.keys(ref: PropRef, fallback: String): XmlNode =
    element(ref) ?: XmlNode(ref.name, mapOf("value" to fallback))

/**
 * Reads a small palette from the selected photo and drops four rounded colour
 * cards above it on the timeline. The cards are ordinary shape layers, so they
 * can be moved, animated, grouped or deleted like anything else.
 */
suspend fun EditorState.colorStory(context: Context, id: Long): Int {
    val layer = scene.layer(id) ?: return 0
    val media = layer.mediaFill?.takeIf { !it.video } ?: return 0
    val colors = withContext(Dispatchers.IO) {
        val bitmap = runCatching {
            decodePicture(context.contentResolver, Uri.parse(openableUri(media.uri)), 128)
        }.getOrNull() ?: return@withContext emptyList()
        try { palette(bitmap, 4) } finally { bitmap.recycle() }
    }
    if (colors.isEmpty()) return 0
    val scene = scene
    val card = min(scene.width, scene.height) * 0.14f
    val gap = card * 0.18f
    val total = card * colors.size + gap * (colors.size - 1)
    val left = scene.width / 2f - total / 2f + card / 2f
    val y = scene.height * 0.79f
    val start = layer.startTime
    val end = layer.endTime
    val swatches = colors.mapIndexed { index, color ->
        val x = left + index * (card + gap)
        Layer(
            XmlNode(
                "shape",
                linkedMapOf(
                    "id" to "${Layer.newId()}",
                    "label" to "${AppText.get(R.string.feature_palette)} ${index + 1}",
                    "startTime" to "$start",
                    "endTime" to "$end",
                    "fillType" to "color",
                    "s" to ".roundrect",
                    "mediaFillMode" to "fill",
                ),
            ),
        )
            .withTransform("location", x, y, 0f)
            .withFill("color", 0xFF000000.toInt() or (color and 0xFFFFFF))
            .withProp("size", "vec2", card / 2f, card / 2f)
            .withProp("cornerRadius", "float", decimal(card * 0.18f))
    }
    edit { it.withLayers(it.layers + swatches) }
    return swatches.size
}

private fun decimal(value: Float): String = String.format(Locale.US, "%.6f", value)

/**
 * Coarse but fast palette extraction. Pixels are bucketed into 4 bits per
 * channel, the biggest buckets win, and near-duplicate colours are skipped so
 * the four cards actually tell the photo's colour story.
 */
private fun palette(bitmap: Bitmap, count: Int): List<Int> {
    if (bitmap.width <= 0 || bitmap.height <= 0) return emptyList()
    val stepX = max(1, bitmap.width / 96)
    val stepY = max(1, bitmap.height / 96)
    val buckets = HashMap<Int, LongArray>()
    var y = 0
    while (y < bitmap.height) {
        var x = 0
        while (x < bitmap.width) {
            val color = bitmap.getPixel(x, y)
            if (color ushr 24 >= 128) {
                val r = color shr 16 and 0xFF
                val g = color shr 8 and 0xFF
                val b = color and 0xFF
                val key = (r shr 4 shl 8) or (g shr 4 shl 4) or (b shr 4)
                val bucket = buckets.getOrPut(key) { LongArray(4) }
                bucket[0]++
                bucket[1] += r.toLong()
                bucket[2] += g.toLong()
                bucket[3] += b.toLong()
            }
            x += stepX
        }
        y += stepY
    }
    val ordered = buckets.values.sortedByDescending { it[0] }.map { bucket ->
        val n = max(1L, bucket[0])
        (bucket[1] / n).toInt() shl 16 or ((bucket[2] / n).toInt() shl 8) or (bucket[3] / n).toInt()
    }
    val picked = ArrayList<Int>(count)
    for (color in ordered) {
        if (picked.none { distance(it, color) < 42 * 42 }) picked += color
        if (picked.size == count) break
    }
    // Very flat photos (a white wall, a single-colour logo) still deserve a
    // usable strip: derive lighter and darker steps from the first colour.
    var level = 0
    while (picked.isNotEmpty() && picked.size < count) {
        val base = picked[level % picked.size]
        val factor = if (level % 2 == 0) 1.22f else 0.78f
        val r = ((base shr 16 and 0xFF) * factor).roundToInt().coerceIn(0, 255)
        val g = ((base shr 8 and 0xFF) * factor).roundToInt().coerceIn(0, 255)
        val b = ((base and 0xFF) * factor).roundToInt().coerceIn(0, 255)
        val shade = r shl 16 or (g shl 8) or b
        if (picked.none { it == shade }) picked += shade
        level++
        if (level > 16) break
    }
    return picked
}

private fun distance(a: Int, b: Int): Int {
    val dr = (a shr 16 and 0xFF) - (b shr 16 and 0xFF)
    val dg = (a shr 8 and 0xFF) - (b shr 8 and 0xFF)
    val db = (a and 0xFF) - (b and 0xFF)
    return dr * dr + dg * dg + db * db
}
