// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs.project

import com.matthew.crs.StudioSlider
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.matthew.crs.rapidraw.RapidOutput
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** RawLens's JPEG output settings. */
enum class ChromaSubsampling(val title: String, val value: Int) { Yuv422("4:2:2", 422), Yuv444("4:4:4", 444), Yuv420("4:2:0", 420) }
data class JpegOptions(val quality: Int = 100, val subsampling: ChromaSubsampling = ChromaSubsampling.Yuv422, val displayP3: Boolean = false, val ultraHdr: Boolean = false)

/** RawLens's JPEG XL output settings, which follow darktable's. */
enum class JxlDepth(val title: String, val bits: Int) { Bit8("8 Bit", 8), Bit10("10 Bit", 10), Bit12("12 Bit", 12), Bit16("16 Bit", 16), Float32("32 Bit Float", 32) }
data class JxlOptions(val pq: Boolean = false, val depth: JxlDepth = JxlDepth.Bit16, val halfFloat: Boolean = false,
    val quality: Int = 100, val effort: Int = 7, val decodingSpeed: Int = 0, val displayP3: Boolean = false) {
    /** The half-float choice exists for 16 bit only; PQ needs 10 bits or more. */
    fun resolved() = copy(quality = quality.coerceIn(4, 100), effort = effort.coerceIn(1, 9), decodingSpeed = decodingSpeed.coerceIn(0, 4),
        halfFloat = halfFloat && depth == JxlDepth.Bit16, depth = if (pq && depth == JxlDepth.Bit8) JxlDepth.Bit10 else depth, displayP3 = displayP3 && !pq)
    val isFloat get() = depth == JxlDepth.Float32 || halfFloat && depth == JxlDepth.Bit16
    val exponentBits get() = when { depth == JxlDepth.Float32 -> 8; isFloat -> 5; else -> 0 }
    val isLossless get() = quality == 100 && !isFloat
}

data class StillOptions(val format: StillFormat = StillFormat.JPEG, val jpeg: JpegOptions = JpegOptions(), val jxl: JxlOptions = JxlOptions()) {
    fun encode(): String = JSONObject().put("format", format.name)
        .put("jpeg", JSONObject().put("quality", jpeg.quality).put("subsampling", jpeg.subsampling.name).put("p3", jpeg.displayP3).put("ultraHdr", jpeg.ultraHdr))
        .put("jxl", JSONObject().put("pq", jxl.pq).put("depth", jxl.depth.name).put("half", jxl.halfFloat).put("quality", jxl.quality)
            .put("effort", jxl.effort).put("speed", jxl.decodingSpeed).put("p3", jxl.displayP3)).toString()
    fun save(context: Context) = context.getSharedPreferences("still-export", 0).edit().putString("options", encode()).apply()
    companion object {
        fun load(context: Context): StillOptions = context.getSharedPreferences("still-export", 0).getString("options", null)
            ?.let { runCatching { decode(it) }.getOrNull() } ?: StillOptions()
        fun decode(text: String): StillOptions = JSONObject(text).let { o ->
            val j = o.getJSONObject("jpeg"); val x = o.getJSONObject("jxl")
            StillOptions(StillFormat.valueOf(o.getString("format")),
                JpegOptions(j.getInt("quality").coerceIn(1, 100), ChromaSubsampling.valueOf(j.getString("subsampling")), j.getBoolean("p3"), j.getBoolean("ultraHdr")),
                JxlOptions(x.getBoolean("pq"), JxlDepth.valueOf(x.getString("depth")), x.getBoolean("half"), x.getInt("quality"), x.getInt("effort"), x.getInt("speed"), x.getBoolean("p3")).resolved())
        }
    }
}

/** Capture information written into exported pictures. */
data class StillMetadata(val make: String = "", val model: String = "", val lens: String = "", val iso: Int? = null, val exposureSeconds: Double? = null,
    val aperture: Double? = null, val focalLength: Double? = null, val taken: String? = null) {
    /** As a little-endian TIFF block, the content of an EXIF segment. [srgb] false: any other colour space. */
    fun exif(width: Int, height: Int, srgb: Boolean): ByteArray {
        class Field(val tag: Int, val type: Int, val count: Int, val data: ByteArray)
        fun bytes(size: Int, put: ByteBuffer.() -> Unit) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(put).array()
        fun text(tag: Int, value: String?) = value?.takeIf { it.isNotBlank() }?.let { val b = (it.trim() + "\u0000").toByteArray(Charsets.US_ASCII); Field(tag, 2, b.size, b) }
        fun short(tag: Int, value: Int) = Field(tag, 3, 1, bytes(2) { putShort(value.toShort()) })
        fun long(tag: Int, value: Int) = Field(tag, 4, 1, bytes(4) { putInt(value) })
        fun ratio(tag: Int, value: Double?) = value?.takeIf { it.isFinite() && it > 0 }?.let {
            val (n, d) = if (it < 1) 1_000_000 to Math.round(1_000_000 / it).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() else Math.round(it * 1000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() to 1000
            Field(tag, 5, 1, bytes(8) { putInt(n); putInt(d) })
        }
        fun ifd(at: Int, fields: List<Field>): ByteArray {
            val head = 2 + fields.size * 12 + 4
            val out = ByteBuffer.allocate(head + fields.sumOf { if (it.data.size > 4) (it.data.size + 1) and -2 else 0 }).order(ByteOrder.LITTLE_ENDIAN)
            out.putShort(fields.size.toShort()); var next = head
            fields.sortedBy { it.tag }.forEachIndexed { i, f ->
                out.position(2 + i * 12); out.putShort(f.tag.toShort()).putShort(f.type.toShort()).putInt(f.count)
                if (f.data.size <= 4) out.put(f.data) else { out.putInt(at + next); out.position(next); out.put(f.data); next += (f.data.size + 1) and -2 }
            }
            return out.array()
        }
        val main = listOfNotNull(text(0x010F, make), text(0x0110, model), short(0x0112, 1), text(0x0131, "Cinematic RAW Studio"), text(0x0132, taken))
        val size = ifd(8, main + long(0x8769, 0)).size
        val sub = listOfNotNull(ratio(0x829A, exposureSeconds), ratio(0x829D, aperture), iso?.let { short(0x8827, it.coerceIn(0, 65535)) },
            Field(0x9000, 7, 4, "0232".toByteArray()), text(0x9003, taken), ratio(0x920A, focalLength), short(0xA001, if (srgb) 1 else 65535),
            long(0xA002, width), long(0xA003, height), text(0xA434, lens))
        return bytes(8) { put('I'.code.toByte()); put('I'.code.toByte()); putShort(42); putInt(8) } + ifd(8, main + long(0x8769, 8 + size)) + ifd(8 + size, sub)
    }
}

/** Format and encoder choices for a photo or a frame of a take ([raw]: its DNG can be saved too; [photo]: not a frame of a video). */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable fun StillExportSheet(initial: StillOptions, raw: Boolean, photo: Boolean, look: RapidOutput, onDismiss: () -> Unit, onExport: (StillOptions) -> Unit) {
    var options by remember { mutableStateOf(if (!raw && initial.format == StillFormat.DNG) initial.copy(format = StillFormat.JPEG) else initial) }
    @Composable fun <T> Pick(title: String, items: List<T>, selected: T, name: (T) -> String, pick: (T) -> Unit) {
        Text(title, Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodyMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { items.forEach { FilterChip(it == selected, { pick(it) }, { Text(name(it)) }) } }
    }
    @Composable fun Number(title: String, value: Int, range: IntRange, display: String = "$value", set: (Int) -> Unit) {
        Row(Modifier.fillMaxWidth().padding(top = 12.dp)) { Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium); Text(display, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
        StudioSlider(value.toFloat(), { set(Math.round(it)) }, valueRange = range.first.toFloat()..range.last.toFloat(), steps = if (range.last - range.first < 12) range.last - range.first - 1 else 0)
    }
    @Composable fun Toggle(title: String, on: Boolean, set: (Boolean) -> Unit) = Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { set(!on) }, verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium); Switch(on, null)
    }
    @Composable fun Note(text: String) = Text(text, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    ModalBottomSheet(onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Text(if (photo) "Export Photo" else "Save Frame", style = MaterialTheme.typography.titleMedium)
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                Pick("Format", StillFormat.entries.filter { raw || it != StillFormat.DNG }, options.format, { it.title }) { options = options.copy(format = it) }
                val hdrNote = if (look == RapidOutput.Upstream) "Highlights above SDR white are kept for HDR screens." else "The ${look.title} look ends at SDR white. Choose the RapidRAW look to keep brighter highlights."
                when (options.format) {
                    StillFormat.JPEG -> { val j = options.jpeg; fun set(next: JpegOptions) { options = options.copy(jpeg = next) }
                        Number("JPEG Quality", j.quality, 1..100, "${j.quality}%") { set(j.copy(quality = it)) }
                        Pick("Chroma Subsampling", ChromaSubsampling.entries, j.subsampling, { it.title }) { set(j.copy(subsampling = it)) }
                        Toggle("Display P3", j.displayP3) { set(j.copy(displayP3 = it)) }
                        Toggle("Ultra HDR (gain Map)", j.ultraHdr) { set(j.copy(ultraHdr = it)) }
                        if (j.ultraHdr) Note("$hdrNote Other screens show the normal JPEG.")
                    }
                    StillFormat.JXL -> { val x = options.jxl; fun set(next: JxlOptions) { options = options.copy(jxl = next.resolved()) }
                        Pick("Brightness Range", listOf(false, true), x.pq, { if (it) "HDR PQ" else "SDR" }) { set(x.copy(pq = it)) }
                        if (x.pq) Note(hdrNote)
                        Pick("Bit Depth", JxlDepth.entries.filter { !x.pq || it != JxlDepth.Bit8 }, x.depth, { it.title }) { set(x.copy(depth = it)) }
                        if (x.depth == JxlDepth.Bit16) Pick("Pixel Type", listOf(false, true), x.halfFloat, { if (it) "Floating Point" else "Unsigned Integer" }) { set(x.copy(halfFloat = it)) }
                        Number("Quality", x.quality, 4..100, if (x.isLossless) "Lossless" else "${x.quality}%") { set(x.copy(quality = it)) }
                        Number("Encoding Effort", x.effort, 1..9) { set(x.copy(effort = it)) }
                        if (x.effort > 7) Note("Efforts 8 and 9 can take minutes for a large photo.")
                        Number("Decoding Speed", x.decodingSpeed, 0..4) { set(x.copy(decodingSpeed = it)) }
                        if (!x.pq) Toggle("Display P3", x.displayP3) { set(x.copy(displayP3 = it)) }
                    }
                    StillFormat.TIFF16 -> Note("Uncompressed 16-bit sRGB, about 6 MB for every megapixel.")
                    StillFormat.DNG -> Note("The frame as it was recorded, without the grade.")
                }
            }
            Button({ onExport(options) }, Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 24.dp)) { Text(if (photo) "Export" else "Save") }
        }
    }
}
