// SPDX-License-Identifier: AGPL-3.0-or-later
package com.matthew.crs.rapidraw
import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import java.io.File
import java.security.MessageDigest

/** Imported resources are owned by the app so queued exports keep access after restart. */
object RapidResourceStore {
    data class Lut(val path: String, val name: String)
    private fun folder(context: Context) = File(context.filesDir, "rapidraw-resources")
    private fun index(context: Context) = AtomicFile(File(folder(context), "luts.json"))
    /** Imported LUTs in name order. Files from before the library existed have no entry and stay usable by their grades. */
    @Synchronized fun luts(context: Context): List<Lut> {
        val file = index(context)
        if (!file.baseFile.exists()) return emptyList()
        val names = runCatching { org.json.JSONObject(String(file.readFully(), Charsets.UTF_8)) }.getOrElse { return emptyList() }
        return names.keys().asSequence().map { Lut(File(folder(context), it).absolutePath, names.getString(it)) }
            .filter { File(it.path).exists() }.sortedBy { it.name.lowercase() }.toList()
    }
    /** [name] null takes the LUT off the list. Its file stays: saved grades and projects may still use it. */
    @Synchronized fun list(context: Context, path: String, name: String?) {
        val names = org.json.JSONObject(); luts(context).forEach { names.put(File(it.path).name, it.name) }
        if (name == null) names.remove(File(path).name) else names.put(File(path).name, name)
        val file = index(context); folder(context).mkdirs(); val stream = file.startWrite()
        try { stream.write(names.toString().toByteArray(Charsets.UTF_8)); file.finishWrite(stream) } catch (failure: Throwable) { file.failWrite(stream); throw failure }
    }
    fun importLut(context: Context,uri: Uri): String {
        val name=com.matthew.crs.project.ProjectMedia.name(context,uri)
        val ext=name.substringAfterLast('.',"cube").lowercase()
        require(ext in listOf("cube","3dl","png","jpg","jpeg","tiff","tif")) { "Choose a .cube, .3dl or Hald image LUT" }
        val bytes=read(context,uri)
        val hash=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val file=File(context.filesDir,"rapidraw-resources/$hash.$ext");file.parentFile!!.mkdirs()
        val atomic=AtomicFile(file);val stream=atomic.startWrite()
        try { stream.write(bytes);atomic.finishWrite(stream) } catch(failure: Throwable) { atomic.failWrite(stream);throw failure }
        list(context, file.absolutePath, name.substringBeforeLast('.'))
        return file.absolutePath
    }
    private fun read(context: Context,uri: Uri): ByteArray = context.contentResolver.openInputStream(uri)?.use { input ->
        val output=java.io.ByteArrayOutputStream();val buffer=ByteArray(65536)
        while(true) { val n=input.read(buffer);if(n<0)break;require(output.size()+n<=32*1024*1024) { "Resource exceeds 32 MiB" };output.write(buffer,0,n) }
        output.toByteArray()
    } ?: error("Cannot read selected resource")
}
