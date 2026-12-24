package com.personal.tclsuboverlay

import android.content.Context
import java.io.File
import java.util.Locale

data class SubtitleStyle(
    val fontSizeSp: Float = 28f,
    val bottomMarginPx: Int = 72,
    val textColor: String = "#FFFFFF",
    val bgAlpha: Int = 175
)

object SubtitleStore {
    private const val PREFS = "tcl_sub_prefs"
    private const val SUB_DIR = "subs"

    fun getSubsDir(context: Context): File {
        val dir = File(context.filesDir, SUB_DIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun listFiles(context: Context): List<File> {
        val allowed = setOf("srt", "vtt", "smi", "sami")
        return getSubsDir(context)
            .listFiles()
            ?.filter { it.isFile && allowed.contains(it.extension.lowercase(Locale.ROOT)) }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    fun sanitizeFileName(raw: String): String {
        val base = raw.substringAfterLast("/").substringAfterLast("\\").trim()
        val cleaned = base.replace(Regex("[<>:\"|?*\\x00-\\x1F]"), "_")
        return if (cleaned.isEmpty()) "subtitle.srt" else cleaned
    }

    fun saveFile(context: Context, fileName: String, bytes: ByteArray): File {
        val safe = sanitizeFileName(fileName)
        val out = File(getSubsDir(context), safe)
        out.writeBytes(bytes)
        return out
    }

    fun deleteFile(context: Context, fileName: String): Boolean {
        val safe = sanitizeFileName(fileName)
        val target = File(getSubsDir(context), safe)
        return target.exists() && target.delete()
    }

    fun loadStyle(context: Context): SubtitleStyle {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return SubtitleStyle(
            fontSizeSp = p.getFloat("fontSizeSp", 28f),
            bottomMarginPx = p.getInt("bottomMarginPx", 72),
            textColor = p.getString("textColor", "#FFFFFF") ?: "#FFFFFF",
            bgAlpha = p.getInt("bgAlpha", 175)
        )
    }

    fun saveStyle(context: Context, style: SubtitleStyle) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putFloat("fontSizeSp", style.fontSizeSp)
            .putInt("bottomMarginPx", style.bottomMarginPx)
            .putString("textColor", style.textColor)
            .putInt("bgAlpha", style.bgAlpha)
            .apply()
    }

    fun getLastFileName(context: Context): String? {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("lastFile", null)
    }

    fun setLastFileName(context: Context, fileName: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("lastFile", fileName)
            .apply()
    }
}
