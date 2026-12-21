package online.rayf.nonaime.utils

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.provider.OpenableColumns
import android.view.Menu
import android.view.MenuItem
import android.view.SubMenu
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.fragment.app.Fragment
import androidx.navigation.NavController
import androidx.navigation.fragment.findNavController
import androidx.navigation.navOptions
import androidx.navigation.toRoute
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import online.rayf.nonaime.NonaApplication
import online.rayf.nonaime.R
import java.io.File
import java.io.Serializable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.WeakHashMap

val appContext: Context
    get() = NonaApplication.getInstance().directBootAwareContext

fun Context.defaultPrefs(): SharedPreferences =
    getSharedPreferences("${packageName}_preferences", Context.MODE_PRIVATE)

fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
fun Context.dp(value: Float): Float = value * resources.displayMetrics.density
fun View.dp(value: Int): Int = context.dp(value)
fun View.dp(value: Float): Float = context.dp(value)
fun Fragment.dp(value: Int): Int = requireContext().dp(value)
fun Fragment.dp(value: Float): Float = requireContext().dp(value)

fun Configuration.isDarkMode(): Boolean =
    (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

val EditText.str: String
    get() = editableText?.toString().orEmpty()

inline fun <reified T : Activity> Context.startActivity(noinline init: Intent.() -> Unit = {}) {
    startActivity(Intent(this, T::class.java).apply(init))
}

inline fun <reified T : Activity> Fragment.startActivity(noinline init: Intent.() -> Unit = {}) {
    requireContext().startActivity<T>(init)
}

fun Context.toast(text: CharSequence, duration: Int = Toast.LENGTH_SHORT) {
    Toast.makeText(this, text, duration).show()
}

fun Context.toast(@StringRes resId: Int, duration: Int = Toast.LENGTH_SHORT) {
    Toast.makeText(this, resId, duration).show()
}

fun Context.toast(throwable: Throwable, duration: Int = Toast.LENGTH_SHORT) {
    toast(throwable.localizedMessage ?: throwable.javaClass.simpleName, duration)
}

fun <T> Context.toast(result: Result<T>, duration: Int = Toast.LENGTH_SHORT) {
    result.onSuccess { toast(R.string.done, duration) }
        .onFailure { toast(it, duration) }
}

fun Context.materialTextInput(
    init: TextInputLayout.() -> Unit = {}
): Pair<TextInputLayout, TextInputEditText> {
    val layout = TextInputLayout(this).apply(init)
    val editText = TextInputEditText(layout.context)
    layout.addView(editText)
    return layout to editText
}

fun AlertDialog.onPositiveButtonClick(onClick: () -> Boolean) {
    getButton(DialogInterface.BUTTON_POSITIVE)?.setOnClickListener {
        if (onClick()) dismiss()
    }
}

fun Context.errorDialog(@StringRes titleRes: Int, message: CharSequence) {
    MaterialAlertDialogBuilder(this)
        .setTitle(titleRes)
        .setMessage(message)
        .setPositiveButton(android.R.string.ok, null)
        .show()
}

fun Context.importErrorDialog(t: Throwable) {
    errorDialog(R.string.import_error, t.localizedMessage ?: t.stackTraceToString())
}

fun Context.importErrorDialog(@StringRes messageRes: Int, vararg args: Any) {
    errorDialog(R.string.import_error, getString(messageRes, *args))
}

fun rippleDrawable(
    @ColorInt color: Int,
    mask: Drawable = ColorDrawable(Color.WHITE)
): Drawable = RippleDrawable(ColorStateList.valueOf(color), null, mask)

fun Menu.item(
    title: CharSequence,
    @DrawableRes iconRes: Int = 0,
    @ColorInt iconTint: Int? = null,
    showAsAction: Boolean = false,
    onClick: () -> Unit
): MenuItem = add(title).apply {
    if (iconRes != 0) {
        val drawable = ContextCompat.getDrawable(appContext, iconRes)?.mutate()
        if (drawable != null && iconTint != null) {
            DrawableCompat.setTint(drawable, iconTint)
        }
        icon = drawable
    }
    if (showAsAction) {
        setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
    }
    setOnMenuItemClickListener {
        onClick()
        true
    }
}

fun Menu.item(
    @StringRes titleRes: Int,
    @DrawableRes iconRes: Int = 0,
    @ColorInt iconTint: Int? = null,
    showAsAction: Boolean = false,
    onClick: () -> Unit
): MenuItem = item(appContext.getString(titleRes), iconRes, iconTint, showAsAction, onClick)

fun Menu.subMenu(
    @StringRes titleRes: Int,
    @DrawableRes iconRes: Int = 0,
    @ColorInt iconTint: Int? = null,
    showAsAction: Boolean = false,
    init: SubMenu.() -> Unit
): SubMenu = addSubMenu(titleRes).apply {
    if (iconRes != 0) {
        val drawable = ContextCompat.getDrawable(appContext, iconRes)?.mutate()
        if (drawable != null && iconTint != null) {
            DrawableCompat.setTint(drawable, iconTint)
        }
        item.icon = drawable
    }
    if (showAsAction) {
        item.setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
    }
    init()
}

fun <T : Any> NavController.navigateWithAnim(route: T) {
    navigate(route, navOptions {
        anim {
            enter = androidx.navigation.ui.R.animator.nav_default_enter_anim
            exit = androidx.navigation.ui.R.animator.nav_default_exit_anim
            popEnter = androidx.navigation.ui.R.animator.nav_default_pop_enter_anim
            popExit = androidx.navigation.ui.R.animator.nav_default_pop_exit_anim
        }
    })
}

fun <T : Any> Fragment.navigateWithAnim(route: T) {
    findNavController().navigateWithAnim(route)
}

inline fun <reified T : Any> Fragment.lazyRoute() = lazy {
    findNavController().getBackStackEntry<T>().toRoute<T>()
}

@Suppress("DEPRECATION")
inline fun <reified T : Parcelable> Bundle.parcelable(key: String): T? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelable(key, T::class.java)
    } else {
        getParcelable(key)
    }

@Suppress("DEPRECATION")
inline fun <reified T : Serializable> Bundle.serializable(key: String): T? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getSerializable(key, T::class.java)
    } else {
        getSerializable(key) as? T
    }

@Suppress("DEPRECATION")
inline fun <reified T : Parcelable> Intent.parcelable(key: String): T? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(key, T::class.java)
    } else {
        getParcelableExtra(key)
    }

fun ContentResolver.queryFileName(uri: Uri): String? =
    query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) cursor.getString(idx) else null
        } else null
    }

fun <T> withTempDir(block: (File) -> T): T {
    val dir = File(appContext.cacheDir, "tmp_${System.nanoTime()}").apply { mkdirs() }
    return try {
        block(dir)
    } finally {
        dir.deleteRecursively()
    }
}

val PackageInfo.versionCodeCompat: Long
    get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        longVersionCode
    } else {
        @Suppress("DEPRECATION")
        versionCode.toLong()
    }

fun errorRuntime(@StringRes resId: Int, vararg args: Any): Nothing =
    throw RuntimeException(appContext.getString(resId, *args))

fun errorState(@StringRes resId: Int, vararg args: Any): Nothing =
    throw IllegalStateException(appContext.getString(resId, *args))

fun formatDateTime(timeMillis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timeMillis))

fun iso8601UTCDateTime(timeMillis: Long = System.currentTimeMillis()): String =
    SimpleDateFormat("yyyy-MM-dd'T'HH-mm-ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(timeMillis))

fun android.content.ClipData.timestamp(): Long =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        description.timestamp.takeIf { it > 0L } ?: System.currentTimeMillis()
    } else {
        System.currentTimeMillis()
    }

class WeakHashSet<E> : MutableSet<E> by java.util.Collections.newSetFromMap(WeakHashMap())
