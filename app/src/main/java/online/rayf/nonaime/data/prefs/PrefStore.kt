/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Nona IME Contributors
 */
package online.rayf.nonaime.data.prefs

import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.core.content.edit
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.data.theme.ThemeManager
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.reflect.KProperty

interface LabeledEnum {
    @get:StringRes
    val stringRes: Int
}

interface PrefCodec<T> {
    fun encode(x: T): String
    fun decode(raw: String): T?
}

sealed class Pref<T : Any>(
    protected val sp: SharedPreferences,
    val key: String,
    val defaultValue: T
) {
    fun interface OnChangeListener<T> {
        fun onChange(key: String, value: T)
    }

    private val listeners = CopyOnWriteArraySet<OnChangeListener<T>>()

    abstract fun getValue(): T
    abstract fun setValue(value: T)
    abstract fun copyTo(editor: SharedPreferences.Editor)

    operator fun getValue(thisRef: Any?, property: KProperty<*>): T = getValue()
    operator fun setValue(thisRef: Any?, property: KProperty<*>, value: T) = setValue(value)

    fun registerOnChangeListener(listener: OnChangeListener<T>) {
        listeners.add(listener)
    }

    fun unregisterOnChangeListener(listener: OnChangeListener<T>) {
        listeners.remove(listener)
    }

    internal fun notifyChanged() {
        val current = getValue()
        listeners.forEach { it.onChange(key, current) }
    }
}

class BoolPref(sp: SharedPreferences, key: String, defaultValue: Boolean) :
    Pref<Boolean>(sp, key, defaultValue) {
    override fun getValue(): Boolean = try {
        sp.getBoolean(key, defaultValue)
    } catch (_: ClassCastException) {
        defaultValue
    }
    override fun setValue(value: Boolean) = sp.edit { putBoolean(key, value) }
    override fun copyTo(editor: SharedPreferences.Editor) {
        editor.putBoolean(key, getValue())
    }
}

class IntPref(
    sp: SharedPreferences,
    key: String,
    defaultValue: Int,
    val min: Int = Int.MIN_VALUE,
    val max: Int = Int.MAX_VALUE,
    val step: Int = 1,
    val unit: String = ""
) : Pref<Int>(sp, key, defaultValue) {
    override fun getValue(): Int = try {
        sp.getInt(key, defaultValue)
    } catch (_: ClassCastException) {
        defaultValue
    }.coerceIn(min, max)
    override fun setValue(value: Int) = sp.edit { putInt(key, value.coerceIn(min, max)) }
    override fun copyTo(editor: SharedPreferences.Editor) {
        editor.putInt(key, getValue())
    }
}

class StringPref(sp: SharedPreferences, key: String, defaultValue: String) :
    Pref<String>(sp, key, defaultValue) {
    override fun getValue(): String = try {
        sp.getString(key, defaultValue) ?: defaultValue
    } catch (_: ClassCastException) {
        defaultValue
    }
    override fun setValue(value: String) = sp.edit { putString(key, value) }
    override fun copyTo(editor: SharedPreferences.Editor) {
        editor.putString(key, getValue())
    }
}

class EnumPref<E : Enum<E>>(
    sp: SharedPreferences,
    key: String,
    defaultValue: E,
    private val entries: List<E>
) : Pref<E>(sp, key, defaultValue) {
    override fun getValue(): E {
        val raw = try {
            sp.getString(key, null)
        } catch (_: ClassCastException) {
            null
        } ?: return defaultValue
        return entries.firstOrNull { it.name == raw } ?: defaultValue
    }

    override fun setValue(value: E) = sp.edit { putString(key, value.name) }

    override fun copyTo(editor: SharedPreferences.Editor) {
        editor.putString(key, getValue().name)
    }
}

class CodecPref<T : Any>(
    sp: SharedPreferences,
    key: String,
    defaultValue: T,
    private val codec: PrefCodec<T>
) : Pref<T>(sp, key, defaultValue) {
    override fun getValue(): T {
        val raw = try {
            sp.getString(key, null)
        } catch (_: ClassCastException) {
            null
        } ?: return defaultValue
        return codec.decode(raw) ?: defaultValue
    }

    override fun setValue(value: T) = sp.edit { putString(key, codec.encode(value)) }

    override fun copyTo(editor: SharedPreferences.Editor) {
        editor.putString(key, codec.encode(getValue()))
    }
}

class ThemePref(
    sp: SharedPreferences,
    key: String,
    defaultValue: Theme
) : Pref<Theme>(sp, key, defaultValue) {
    override fun getValue(): Theme {
        val name = try {
            sp.getString(key, null)
        } catch (_: ClassCastException) {
            null
        } ?: return defaultValue
        return ThemeManager.getTheme(name) ?: defaultValue
    }

    override fun setValue(value: Theme) = sp.edit { putString(key, value.name) }

    override fun copyTo(editor: SharedPreferences.Editor) {
        editor.putString(key, getValue().name)
    }
}

open class PrefGroup(protected val sp: SharedPreferences) {
    fun interface OnChangeListener {
        fun onChange(key: String)
    }

    private val byKey = LinkedHashMap<String, Pref<*>>()
    private val listeners = CopyOnWriteArraySet<OnChangeListener>()

    val allPrefs: Collection<Pref<*>>
        get() = byKey.values

    protected fun <P : Pref<*>> track(pref: P): P {
        byKey[pref.key] = pref
        return pref
    }

    protected fun bool(key: String, default: Boolean) = track(BoolPref(sp, key, default))

    protected fun int(
        key: String,
        default: Int,
        min: Int = Int.MIN_VALUE,
        max: Int = Int.MAX_VALUE,
        step: Int = 1,
        unit: String = ""
    ) = track(IntPref(sp, key, default, min, max, step, unit))

    protected fun string(key: String, default: String) = track(StringPref(sp, key, default))

    protected inline fun <reified E : Enum<E>> enum(key: String, default: E): EnumPref<E> =
        track(EnumPref(sp, key, default, enumValues<E>().toList()))

    protected fun <T : Any> codec(key: String, default: T, codec: PrefCodec<T>) =
        track(CodecPref(sp, key, default, codec))

    protected fun theme(key: String, default: Theme) = track(ThemePref(sp, key, default))

    fun registerOnChangeListener(listener: OnChangeListener) {
        listeners.add(listener)
    }

    fun unregisterOnChangeListener(listener: OnChangeListener) {
        listeners.remove(listener)
    }

    internal fun dispatchChange(key: String) {
        val pref = byKey[key] ?: return
        pref.notifyChanged()
        listeners.forEach { it.onChange(key) }
    }
}
