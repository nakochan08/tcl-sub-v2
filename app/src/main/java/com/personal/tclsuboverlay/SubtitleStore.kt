package com.personal.tclsuboverlay

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import java.io.File
import java.util.Locale

data class SubtitleStyle(
    val fontSizeSp: Float = 30f,
    val bottomMarginPx: Int = 72,
    val textColor: String = "#FFFFFF",
    val textAlpha: Int = 255,
    val bgAlpha: Int = 175,
    val fontName: String = "",
    val isBold: Boolean = true
)

object SubtitleStore {
    private const val PREFS = "tcl_sub_prefs"
    private const val SUB_DIR = "subs"
    private const val FONT_DIR = "fonts"
    private const val PUBLIC_FOLDER = "HDMI_Sub"

    fun hasPersistentStoragePermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun getBaseDir(context: Context): File {
        if (hasPersistentStoragePermission(context)) {
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val pub = File(downloads, PUBLIC_FOLDER)
            if (!pub.exists()) pub.mkdirs()
            if (pub.exists() && pub.canWrite()) {
                return pub
            }
        }
        return context.filesDir
    }

    fun isUsingPersistentStorage(context: Context): Boolean {
        return getBaseDir(context) != context.filesDir
    }

    fun getStorageLabel(context: Context): String {
        return if (isUsingPersistentStorage(context)) {
            "영구 보관 활성 (Download/HDMI_Sub — 앱 지워도 유지)"
        } else {
            "내부 보관 중 (저장 권한 켜면 앱 지워도 유지)"
        }
    }

    fun getSubsDir(context: Context): File {
        val dir = File(getBaseDir(context), SUB_DIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getFontsDir(context: Context): File {
        val dir = File(getBaseDir(context), FONT_DIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun listFiles(context: Context): List<File> {
        val allowed = setOf("srt", "vtt", "smi", "sami")
        return getSubsDir(context)
            .listFiles()
            ?.filter { it.isFile && allowed.contains(it.extension.lowercase(Locale.ROOT)) }
            ?.sortedWith(
                compareByDescending<File> { getLastPlayedAt(context, it.name) }
                    .thenByDescending { it.lastModified() }
            )
            ?: emptyList()
    }

    fun listFonts(context: Context): List<File> {
        val allowed = setOf("ttf", "otf")
        return getFontsDir(context)
            .listFiles()
            ?.filter { it.isFile && allowed.contains(it.extension.lowercase(Locale.ROOT)) }
            ?.sortedBy { it.name.lowercase(Locale.ROOT) }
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
        val deleted = target.exists() && target.delete()
        if (deleted) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val editor = prefs.edit()
                .remove(posKey(safe))
                .remove(playedKey(safe))
            if (prefs.getString("lastFile", null) == safe) {
                editor.remove("lastFile")
            }
            editor.apply()
        }
        return deleted
    }

    fun saveFont(context: Context, fileName: String, bytes: ByteArray): File {
        val safe = sanitizeFileName(fileName)
        val out = File(getFontsDir(context), safe)
        out.writeBytes(bytes)
        return out
    }

    fun deleteFont(context: Context, fileName: String): Boolean {
        val safe = sanitizeFileName(fileName)
        val target = File(getFontsDir(context), safe)
        return target.exists() && target.delete()
    }

    fun loadStyle(context: Context): SubtitleStyle {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return SubtitleStyle(
            fontSizeSp = p.getFloat("fontSizeSp", 30f),
            bottomMarginPx = p.getInt("bottomMarginPx", 72),
            textColor = p.getString("textColor", "#FFFFFF") ?: "#FFFFFF",
            textAlpha = p.getInt("textAlpha", 255).coerceIn(102, 255),
            bgAlpha = p.getInt("bgAlpha", 175),
            fontName = p.getString("fontName", "") ?: "",
            isBold = p.getBoolean("isBold", true)
        )
    }

    fun saveStyle(context: Context, style: SubtitleStyle) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putFloat("fontSizeSp", style.fontSizeSp)
            .putInt("bottomMarginPx", style.bottomMarginPx)
            .putString("textColor", style.textColor)
            .putInt("textAlpha", style.textAlpha.coerceIn(102, 255))
            .putInt("bgAlpha", style.bgAlpha)
            .putString("fontName", style.fontName)
            .putBoolean("isBold", style.isBold)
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

    private fun posKey(fileName: String): String = "pos_${sanitizeFileName(fileName)}"
    private fun playedKey(fileName: String): String = "played_${sanitizeFileName(fileName)}"

    fun savePlaybackState(context: Context, fileName: String, posMs: Long) {
        val safe = sanitizeFileName(fileName)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("lastFile", safe)
            .putLong(posKey(safe), maxOf(0L, posMs))
            .putLong(playedKey(safe), System.currentTimeMillis())
            .apply()
    }

    fun getSavedPositionMs(context: Context, fileName: String): Long {
        val safe = sanitizeFileName(fileName)
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(posKey(safe), 0L)
    }

    fun getLastPlayedAt(context: Context, fileName: String): Long {
        val safe = sanitizeFileName(fileName)
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getLong(playedKey(safe), 0L)
    }
}
