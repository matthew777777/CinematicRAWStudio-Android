// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.content.Context
import android.util.AtomicFile
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.matthew.crs.rapidraw.RapidDefaults
import com.matthew.crs.rapidraw.RapidGradeStore
import org.json.JSONObject
import java.io.File

enum class Flag(val title: String) { Pick("Picked"), Reject("Rejected") }
/** RapidRAW's colour labels. */
enum class ColorLabel(val title: String, val argb: Long) {
    Red("Red", 0xFFEF4444), Yellow("Yellow", 0xFFFACC15), Green("Green", 0xFF4ADE80), Blue("Blue", 0xFF60A5FA), Purple("Purple", 0xFFA78BFA);
    val color get() = Color(argb)
}
/** What the user thinks of a take or photo. Kept in the app: the files are never written. */
data class Mark(val rating: Int = 0, val flag: Flag? = null, val label: ColorLabel? = null)

object LibraryMarks {
    val marks: SnapshotStateMap<String, Mark> = mutableStateMapOf()
    private var loaded = false
    private fun file(context: Context) = AtomicFile(File(context.filesDir, "library-marks.json"))

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        runCatching { marks.putAll(decode(file(context).openRead().bufferedReader().use { it.readText() })) }
    }
    fun of(key: String) = marks[key] ?: Mark()
    fun change(context: Context, keys: Collection<String>, edit: (Mark) -> Mark) {
        keys.forEach { key -> edit(of(key)).let { if (it == Mark()) marks.remove(key) else marks[key] = it } }
        val out = file(context); val stream = out.startWrite()
        try { stream.write(encode(marks.toMap()).toByteArray()); out.finishWrite(stream) } catch (failure: Throwable) { out.failWrite(stream) }
    }
    fun encode(marks: Map<String, Mark>): String = JSONObject().apply {
        marks.forEach { (key, m) -> put(key, JSONObject().put("rating", m.rating).put("flag", m.flag?.name ?: "").put("label", m.label?.name ?: "")) }
    }.toString()
    fun decode(text: String): Map<String, Mark> = JSONObject(text).let { all ->
        all.keys().asSequence().associateWith { key ->
            val m = all.getJSONObject(key)
            Mark(m.getInt("rating").coerceIn(0, 5), Flag.entries.find { it.name == m.optString("flag") }, ColorLabel.entries.find { it.name == m.optString("label") })
        }
    }
}

enum class GallerySort(val title: String) { Date("Date Modified"), Name("File Name"), Size("File Size"), Rating("Rating"), Length("Length") }
enum class RatingRule(val title: String) { AtLeast("or Higher"), Exactly("exactly"), AtMost("or Lower") }

/** RapidRAW's View Options. The filters reset when the gallery is left; the rest is remembered. */
data class GalleryOptions(
    val sort: GallerySort = GallerySort.Date, val ascending: Boolean = false,
    /** 0 small, 1 medium, 2 large. */
    val size: Int = 1, val whole: Boolean = false, val details: Boolean = true,
    val rating: Int? = null, val rule: RatingRule = RatingRule.AtLeast,
    val flags: Set<Flag?> = emptySet(), val labels: Set<ColorLabel?> = emptySet(),
    val edited: Boolean? = null, val types: Set<String> = emptySet(),
) {
    val filters: Int get() = listOf(rating != null, flags.isNotEmpty(), labels.isNotEmpty(), edited != null, types.isNotEmpty()).count { it }
    fun withoutFilters() = copy(rating = null, flags = emptySet(), labels = emptySet(), edited = null, types = emptySet())

    fun shows(mark: Mark, isEdited: Boolean, itemTypes: Set<String>?): Boolean {
        if (rating != null && !when (rule) {
                RatingRule.AtLeast -> mark.rating >= rating; RatingRule.Exactly -> mark.rating == rating; RatingRule.AtMost -> mark.rating <= rating
            }) return false
        // Types still being read are shown until they are known.
        return (flags.isEmpty() || mark.flag in flags) && (labels.isEmpty() || mark.label in labels) &&
            (edited == null || edited == isEdited) && (types.isEmpty() || itemTypes == null || itemTypes.any { it in types })
    }
    /** [list] filtered and in order; equal items stay newest first. */
    fun <T> arrange(list: List<T>, mark: (T) -> Mark, isEdited: (T) -> Boolean, itemTypes: (T) -> Set<String>?,
        name: (T) -> String, modified: (T) -> Long, bytes: (T) -> Long, length: (T) -> Double = { 0.0 }): List<T> {
        val order: Comparator<T> = when (sort) {
            GallerySort.Date -> compareBy(modified)
            GallerySort.Name -> compareBy { name(it).lowercase() }
            GallerySort.Size -> compareBy(bytes)
            GallerySort.Rating -> compareBy { mark(it).rating }
            GallerySort.Length -> compareBy(length)
        }
        return list.filter { shows(mark(it), isEdited(it), itemTypes(it)) }
            .sortedWith((if (ascending) order else order.reversed()).thenByDescending(modified))
    }

    fun save(context: Context, gallery: String) = context.getSharedPreferences("gallery-view", 0).edit()
        .putString("$gallery.sort", sort.name).putBoolean("$gallery.ascending", ascending).putInt("$gallery.size", size)
        .putBoolean("$gallery.whole", whole).putBoolean("$gallery.details", details).apply()
    companion object {
        fun load(context: Context, gallery: String): GalleryOptions = context.getSharedPreferences("gallery-view", 0).let { p ->
            GalleryOptions(GallerySort.entries.find { it.name == p.getString("$gallery.sort", "") } ?: GallerySort.Date,
                p.getBoolean("$gallery.ascending", false), p.getInt("$gallery.size", 1).coerceIn(0, 2),
                p.getBoolean("$gallery.whole", false), p.getBoolean("$gallery.details", true))
        }
    }
}

/** Which of [keys] have a grade that changes the picture. Blocking. */
fun editedAmong(context: Context, keys: List<String>): Set<String> {
    val untouched = listOf(true, false).map { RapidDefaults.grade(it).encode() }
    return keys.filterTo(HashSet()) { key -> runCatching { RapidGradeStore.load(context, key, RapidDefaults.schema) }.getOrNull()?.let { it.encode() !in untouched } == true }
}

@Composable private fun Heading(text: String) = Text(text, Modifier.padding(top = 14.dp, bottom = 4.dp),
    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable private fun Dot(label: ColorLabel?, selected: Boolean, onClick: () -> Unit) {
    Box(Modifier.size(40.dp).clickable(onClickLabel = label?.title ?: "No Label", onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.size(26.dp).background(label?.color ?: Color.Transparent, CircleShape)
            .border(if (selected) 3.dp else 1.dp, if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline, CircleShape),
            contentAlignment = Alignment.Center) { if (label == null) Icon(Icons.Default.Close, "No Label", Modifier.size(14.dp)) }
    }
}
@Composable private fun Stars(rating: Int, onRate: (Int) -> Unit) = Row {
    for (star in 1..5) IconButton({ onRate(star) }, Modifier.size(40.dp)) {
        Icon(if (star <= rating) Icons.Default.Star else Icons.Default.StarBorder, "$star stars",
            tint = if (star <= rating) Color(0xFFFACC15) else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable fun GalleryOptionsSheet(options: GalleryOptions, sorts: List<GallerySort>, types: List<String>, onChange: (GalleryOptions) -> Unit, onDismiss: () -> Unit) {
    fun <T> Set<T>.toggle(item: T) = if (item in this) this - item else this + item
    @Composable fun Chip(text: String, selected: Boolean, onClick: () -> Unit) = FilterChip(selected, onClick, { Text(text) })
    @Composable fun Chips(content: @Composable FlowRowScope.() -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
    ModalBottomSheet(onDismiss, containerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 28.dp).verticalScroll(rememberScrollState())) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("View Options", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (options.filters > 0) TextButton({ onChange(options.withoutFilters()) }) { Text("Clear Filters") }
            }
            Heading("SORT BY")
            Chips {
                sorts.forEach { s -> Chip(s.title, options.sort == s) { onChange(options.copy(sort = s, ascending = s == GallerySort.Name)) } }
            }
            Chips { Chip("Ascending", options.ascending) { onChange(options.copy(ascending = true)) }; Chip("Descending", !options.ascending) { onChange(options.copy(ascending = false)) } }
            Heading("THUMBNAILS")
            Chips {
                listOf("Small", "Medium", "Large").forEachIndexed { i, t -> Chip(t, options.size == i) { onChange(options.copy(size = i)) } }
                Chip("Whole Picture", options.whole) { onChange(options.copy(whole = !options.whole)) }
                Chip("Details", options.details) { onChange(options.copy(details = !options.details)) }
            }
            Heading("FILTER BY RATING")
            Stars(options.rating ?: 0) { onChange(options.copy(rating = if (options.rating == it) null else it)) }
            Chips {
                if (options.rating != null && options.rating > 0) RatingRule.entries.forEach { r -> Chip(r.title, options.rule == r) { onChange(options.copy(rule = r)) } }
                Chip("Not Rated", options.rating == 0) { onChange(if (options.rating == 0) options.copy(rating = null) else options.copy(rating = 0, rule = RatingRule.Exactly)) }
            }
            Heading("FILTER BY FLAG")
            Chips { (Flag.entries + null).forEach { f -> Chip(f?.title ?: "Unflagged", f in options.flags) { onChange(options.copy(flags = options.flags.toggle(f))) } } }
            Heading("FILTER BY COLOR LABEL")
            Row { (ColorLabel.entries + null).forEach { l -> Dot(l, l in options.labels) { onChange(options.copy(labels = options.labels.toggle(l))) } } }
            Heading("FILTER BY EDIT STATUS")
            Chips { listOf(true to "Edited", false to "Not Edited").forEach { (e, t) -> Chip(t, options.edited == e) { onChange(options.copy(edited = if (options.edited == e) null else e)) } } }
            if (types.size > 1) {
                Heading("FILTER BY TYPE")
                Chips { types.forEach { t -> Chip(t, t in options.types) { onChange(options.copy(types = options.types.toggle(t))) } } }
            }
        }
    }
}

/** Rating, flag and label of one or more items; a value shows when all of them share it. */
@Composable fun MarkEditor(keys: Collection<String>, modifier: Modifier = Modifier) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val marks = keys.map { LibraryMarks.of(it) }
    fun <T> shared(value: (Mark) -> T): T? = marks.map(value).distinct().singleOrNull()
    val rating = shared { it.rating }; val flag = shared { it.flag }; val label = shared { it.label }
    Column(modifier.padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Stars(rating ?: 0) { r -> LibraryMarks.change(context, keys) { it.copy(rating = if (rating == r) 0 else r) } }
            Spacer(Modifier.weight(1f))
            listOf(Flag.Pick to Icons.Default.Flag, Flag.Reject to Icons.Default.Block).forEach { (f, icon) ->
                IconButton({ LibraryMarks.change(context, keys) { it.copy(flag = if (flag == f) null else f) } }, Modifier.size(40.dp)) {
                    Icon(icon, if (f == Flag.Pick) "Pick" else "Reject", tint = when { flag != f -> MaterialTheme.colorScheme.onSurfaceVariant
                        f == Flag.Pick -> MaterialTheme.colorScheme.primary; else -> MaterialTheme.colorScheme.error })
                }
            }
        }
        Row { (ColorLabel.entries + null).forEach { l -> Dot(l, marks.all { it.label == l } && (l != null || label == null)) { LibraryMarks.change(context, keys) { it.copy(label = l) } } } }
    }
}

/** The mark of one item, over its thumbnail. */
@Composable fun MarkBadge(mark: Mark, modifier: Modifier = Modifier) {
    if (mark == Mark()) return
    Row(modifier.background(Color(0xB3000000), RoundedCornerShape(4.dp)).padding(horizontal = 5.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        when (mark.flag) {
            Flag.Pick -> Icon(Icons.Default.Flag, "Picked", Modifier.size(11.dp), tint = Color.White)
            Flag.Reject -> Icon(Icons.Default.Block, "Rejected", Modifier.size(11.dp), tint = Color(0xFFEF4444))
            null -> {}
        }
        if (mark.rating > 0) Text("★${mark.rating}", fontSize = 10.sp, lineHeight = 11.sp, color = Color(0xFFFACC15))
        mark.label?.let { Box(Modifier.size(9.dp).background(it.color, CircleShape)) }
    }
}

/** Replaces the actions of one item while several are selected. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable fun SelectionBar(keys: Set<String>, total: Int, onAll: () -> Unit, onClose: () -> Unit, onPaste: (() -> Unit)?, onPreset: () -> Unit, onReset: () -> Unit, onDelete: (() -> Unit)?) {
    var marking by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClose) { Icon(Icons.Default.Close, "Cancel Selection") }
            Text("${keys.size}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            IconButton(onAll, enabled = keys.size < total) { Icon(Icons.Default.SelectAll, "Select All") }
            IconButton({ marking = true }) { Icon(Icons.Default.StarBorder, "Rate, Flag and Label") }
            if (onPaste != null) IconButton(onPaste) { Icon(Icons.Default.ContentPaste, "Paste Settings") }
            IconButton(onPreset) { Icon(Icons.Default.AutoAwesome, "Apply Preset") }
            IconButton(onReset) { Icon(Icons.Default.RestartAlt, "Reset Edits") }
            if (onDelete != null) IconButton(onDelete) { Icon(Icons.Default.DeleteOutline, "Delete", tint = MaterialTheme.colorScheme.error) }
        }
    }
    if (marking) ModalBottomSheet({ marking = false }, containerColor = MaterialTheme.colorScheme.surface) { MarkEditor(keys, Modifier.padding(bottom = 28.dp)) }
}

@Composable fun ConfirmDialog(title: String, text: String, action: String, onDismiss: () -> Unit, onConfirm: () -> Unit) =
    AlertDialog(onDismiss, title = { Text(title) }, text = { Text(text) },
        confirmButton = { TextButton({ onDismiss(); onConfirm() }) { Text(action, color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } })
