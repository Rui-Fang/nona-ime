/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 T9 Contributors
 */
package org.fcitx.fcitx5.android.data.theme

import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.os.Build
import android.widget.TextView
import org.fcitx.fcitx5.android.FcitxApplication
import timber.log.Timber
import java.io.File
import java.io.InputStream

object FontManager {

    private val fontDir: File
        get() = File(
            FcitxApplication.getInstance().directBootAwareContext.filesDir,
            "fonts"
        ).also { it.mkdirs() }

    private val customFontFile: File
        get() = File(fontDir, "custom_keyboard_font.ttf")

    private val lock = Any()
    private var loaded = false
    private var cachedBase: Typeface? = null
    private val styledCache = HashMap<Int, Typeface>()

    fun hasCustomFont(): Boolean = runCatching {
        val f = customFontFile
        f.isFile && f.length() > 0L
    }.getOrDefault(false)

    fun getCustomTypeface(style: Int = Typeface.NORMAL): Typeface? {
        synchronized(lock) {
            if (!loaded) {
                cachedBase = loadFromDiskLocked()
                loaded = true
            }
            val base = cachedBase ?: return null
            if (style == Typeface.NORMAL) return base
            return styledCache.getOrPut(style) {
                Typeface.create(base, style)
            }
        }
    }

    fun applyTypeface(textView: TextView, style: Int = Typeface.NORMAL) {
        val custom = getCustomTypeface(style)
        if (custom != null) {
            textView.typeface = custom
        } else {
            textView.setTypeface(textView.typeface, style)
        }
    }

    fun importFont(inputStream: InputStream, displayName: String): Result<String> = runCatching {
        val tmp = File(fontDir, "custom_keyboard_font.tmp")
        try {
            tmp.outputStream().use { out ->
                inputStream.copyTo(out)
            }
            // Validate font file before replacing the active font.
            val candidate = buildTypefaceWithFallback(tmp)
            val target = customFontFile
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            synchronized(lock) {
                cachedBase = candidate
                styledCache.clear()
                loaded = true
            }
            displayName
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }

    fun clearCustomFont() {
        runCatching { customFontFile.delete() }
        synchronized(lock) {
            cachedBase = null
            styledCache.clear()
            loaded = true
        }
    }

    fun reload() {
        synchronized(lock) {
            cachedBase = null
            styledCache.clear()
            loaded = false
        }
    }

    private fun loadFromDiskLocked(): Typeface? {
        val file = runCatching { customFontFile }.getOrNull() ?: return null
        if (!file.isFile || file.length() == 0L) return null
        return runCatching {
            buildTypefaceWithFallback(file)
        }.onFailure { e ->
            Timber.w(e, "Failed to load custom keyboard font; falling back to system font")
        }.getOrNull()
    }

    private fun buildTypefaceWithFallback(file: File): Typeface {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val font = Font.Builder(file).build()
            val family = FontFamily.Builder(font).build()
            Typeface.CustomFallbackBuilder(family)
                .setSystemFallback("sans-serif")
                .build()
        } else {
            Typeface.createFromFile(file)
        }
    }
}
