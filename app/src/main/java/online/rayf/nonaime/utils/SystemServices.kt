package online.rayf.nonaime.utils

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Resources
import android.media.AudioManager
import android.os.Build
import android.os.UserManager
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.WindowManager
import android.view.inputmethod.InputMethodInfo
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype

val Context.audioManager: AudioManager
    get() = getSystemService(Context.AUDIO_SERVICE) as AudioManager

val Context.clipboardManager: ClipboardManager
    get() = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

val Context.inputMethodManager: InputMethodManager
    get() = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager

val Context.notificationManager: NotificationManager
    get() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

val Context.userManager: UserManager
    get() = getSystemService(Context.USER_SERVICE) as UserManager

val Context.windowManager: WindowManager
    get() = getSystemService(Context.WINDOW_SERVICE) as WindowManager

val Context.vibrator: Vibrator
    get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    }

@SuppressLint("PrivateApi")
fun getSystemProperty(key: String): String = try {
    Class.forName("android.os.SystemProperties")
        .getMethod("get", String::class.java)
        .invoke(null, key) as String
} catch (_: Exception) {
    ""
}

inline fun <reified T> getSecureSettings(name: String): T = when (T::class.java) {
    String::class.java -> Settings.Secure.getString(appContext.contentResolver, name)
    Float::class.javaObjectType -> Settings.Secure.getFloat(appContext.contentResolver, name, 0f)
    Long::class.javaObjectType -> Settings.Secure.getLong(appContext.contentResolver, name, 0L)
    Int::class.javaObjectType -> Settings.Secure.getInt(appContext.contentResolver, name, 0)
    else -> throw IllegalArgumentException("Invalid settings type ${T::class.java.name}")
} as T

inline fun <reified T> getSystemSettings(name: String): T = when (T::class.java) {
    String::class.java -> Settings.System.getString(appContext.contentResolver, name)
    Float::class.javaObjectType -> Settings.System.getFloat(appContext.contentResolver, name, 0f)
    Long::class.javaObjectType -> Settings.System.getLong(appContext.contentResolver, name, 0L)
    Int::class.javaObjectType -> Settings.System.getInt(appContext.contentResolver, name, 0)
    else -> throw IllegalArgumentException("Invalid settings type ${T::class.java.name}")
} as T

private const val FALLBACK_NAVBAR_HEIGHT_DP = 48

fun Context.navbarFrameHeight(): Int {
    @SuppressLint("DiscouragedApi")
    val resId = resources.getIdentifier("navigation_bar_frame_height", "dimen", "android")
    return try {
        resources.getDimensionPixelSize(resId)
    } catch (_: Resources.NotFoundException) {
        dp(FALLBACK_NAVBAR_HEIGHT_DP)
    }
}

fun InputMethodInfo.firstVoiceSubtype(): InputMethodSubtype? {
    for (index in 0 until subtypeCount) {
        val subtype = getSubtypeAt(index)
        if (subtype.mode.equals("voice", ignoreCase = true)) {
            return subtype
        }
    }
    return null
}
