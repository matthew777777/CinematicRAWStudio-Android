// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw

import android.content.Context
import android.util.AtomicFile
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

private val whiteBalanceKeys = setOf("whiteBalance", "temperature", "tint")

/** The value as it is saved, where 0.0 and 0 are the same. */
internal fun settingText(value: Any) = JSONObject().put("v", value).toString()

/** What a preset can hold; [tools] are the engine's on/off switches that belong to it. */
enum class PresetPart(val title: String, vararg val tools: String) {
    Look("Look"), Light("Light", "basic"), WhiteBalance("White Balance", "whiteBalance"),
    Color("Color", "colorPresence", "hue", "colorMixer", "colorGrading", "colorCalibration"), Curves("Curves", "curves"),
    Details("Details", "presence", "sharpening", "noiseReduction", "chromaticAberration"),
    Effects("Effects", "creative", "grain", "vignette", "pixelate"), Lut("LUT"), Masks("Masks"), Crop("Crop");

    internal val keys: List<String> get() {
        val schema = RapidDefaults.schema
        return when (this) {
            Look -> listOf("toneMapper")
            Light -> schema.sectionKeys(RapidSection.Basic) - "toneMapper"
            WhiteBalance -> whiteBalanceKeys.toList()
            Color -> schema.sectionKeys(RapidSection.Color) - whiteBalanceKeys
            Curves -> schema.sectionKeys(RapidSection.Curves)
            Details -> schema.sectionKeys(RapidSection.Details)
            Effects -> schema.sectionKeys(RapidSection.Effects)
            Lut -> schema.sectionKeys(RapidSection.Luts)
            Masks -> schema.sectionKeys(RapidSection.Masks)
            Crop -> schema.sectionKeys(RapidSection.Crop)
        }
    }

    companion object {
        /** The look and everything edited, without what usually fits one picture only. */
        fun suggested(grade: RapidRawGrade): Set<PresetPart> = entries.filter { part ->
            part == Look || part !in listOf(WhiteBalance, Masks, Crop) &&
                (part.keys.any { settingText(grade.value(it)) != settingText(RapidDefaults.schema.defaultValue(it)) } || part.tools.any { !grade.active(it) })
        }.toSet()
    }
}

/** Named settings. Only [parts] of [grade] are used; the rest of a picture's edits stay. */
data class EditPreset(val name: String, val parts: Set<PresetPart>, val grade: RapidGradeSnapshot, val id: String = UUID.randomUUID().toString()) {
    fun applyTo(target: RapidRawGrade): RapidRawGrade {
        val from = grade.grade(); val values = target.parameters()
        parts.forEach { part -> part.keys.forEach { values.put(it, from.value(it)) } }
        val source = from.value("activeTools") as JSONObject; val switches = values.getJSONObject("activeTools")
        parts.flatMap { it.tools.toList() }.forEach { if (source.has(it)) switches.put(it, source.get(it)) else switches.remove(it) }
        return RapidDefaults.schema.create(values, if (PresetPart.Look in parts) from.output else target.output,
            if (PresetPart.Lut in parts) from.lutInput else target.lutInput)
    }

    fun encode(): JSONObject = JSONObject().put("id", id).put("name", name).put("parts", JSONArray(parts.map { it.name })).put("grade", grade.encoded)

    companion object {
        fun decode(o: JSONObject) = EditPreset(o.getString("name"),
            o.getJSONArray("parts").let { a -> (0 until a.length()).map { PresetPart.valueOf(a.getString(it)) }.toSet() },
            RapidGradeSnapshot(o.getString("grade")), o.getString("id"))
    }
}

/** The user's presets in name order, kept in the app's own storage. */
object EditPresets {
    var all by mutableStateOf<List<EditPreset>>(emptyList()); private set
    /** Entries this version cannot read are written back as they were. */
    private var unread: List<Any> = emptyList()
    private var loaded = false
    private fun file(context: Context) = AtomicFile(File(context.filesDir, "presets.json"))

    @Synchronized fun load(context: Context) {
        if (loaded) return
        val file = file(context)
        if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()) {
            val text = String(file.readFully(), Charsets.UTF_8)
            val entries = runCatching { JSONArray(text) }.getOrElse {
                // Keep a damaged file aside instead of writing over it.
                File(context.filesDir, "presets.damaged.json").writeText(text); JSONArray()
            }
            val good = mutableListOf<EditPreset>(); val bad = mutableListOf<Any>()
            for (i in 0 until entries.length()) runCatching { EditPreset.decode(entries.getJSONObject(i)) }.onSuccess(good::add).onFailure { bad.add(entries.get(i)) }
            all = sorted(good); unread = bad
        }
        loaded = true
    }

    fun named(name: String) = all.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
    /** Adds [preset], in place of one with the same id or name. */
    fun save(context: Context, preset: EditPreset) =
        store(context) { list -> list.filterNot { it.id == preset.id || it.name.equals(preset.name, ignoreCase = true) } + preset }
    fun delete(context: Context, preset: EditPreset) = store(context) { list -> list.filterNot { it.id == preset.id } }

    /** Applies [preset] to the saved grade of each source; returns how many could not be changed. */
    fun applyTo(context: Context, preset: EditPreset, sources: Collection<String>): Int = sources.count { source ->
        runCatching {
            val schema = RapidDefaults.schema
            RapidGradeStore.save(context, source, preset.applyTo(RapidGradeStore.load(context, source, schema) ?: RapidDefaults.grade(com.matthew.crs.project.ProjectMedia.isVideo(context, android.net.Uri.parse(source)))))
        }.isFailure
    }

    private fun sorted(list: List<EditPreset>) = list.sortedBy { it.name.lowercase() }
    @Synchronized private fun store(context: Context, edit: (List<EditPreset>) -> List<EditPreset>) {
        load(context)
        val next = sorted(edit(all)); val entries = JSONArray()
        next.forEach { entries.put(it.encode()) }; unread.forEach { entries.put(it) }
        val file = file(context); val stream = file.startWrite()
        try { stream.write(entries.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(stream) } catch (failure: Throwable) { file.failWrite(stream); throw failure }
        all = next
    }
}
