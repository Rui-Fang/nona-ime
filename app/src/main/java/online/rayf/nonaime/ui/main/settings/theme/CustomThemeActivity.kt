/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main.settings.theme

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Parcelable
import android.util.TypedValue
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.LabelFormatter
import com.google.android.material.slider.Slider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import online.rayf.nonaime.R
import online.rayf.nonaime.data.theme.Theme
import online.rayf.nonaime.data.theme.ThemeFilesManager
import online.rayf.nonaime.data.theme.ThemePreset
import online.rayf.nonaime.ui.common.withLoadingDialog
import online.rayf.nonaime.ui.main.CropImageActivity.CropContract
import online.rayf.nonaime.ui.main.CropImageActivity.CropOption
import online.rayf.nonaime.ui.main.CropImageActivity.CropResult
import online.rayf.nonaime.utils.DarkenColorFilter
import online.rayf.nonaime.utils.dp
import online.rayf.nonaime.utils.item
import online.rayf.nonaime.utils.m3BorderlessRipple
import online.rayf.nonaime.utils.m3Color
import online.rayf.nonaime.utils.parcelable
import online.rayf.nonaime.utils.toast
import java.io.File
import kotlin.math.roundToInt

class CustomThemeActivity : AppCompatActivity() {

    sealed interface BackgroundResult : Parcelable {
        @Parcelize data class Updated(val theme: Theme.Custom) : BackgroundResult
        @Parcelize data class Created(val theme: Theme.Custom) : BackgroundResult
        @Parcelize data class Deleted(val name: String) : BackgroundResult
    }

    class Contract : ActivityResultContract<Theme.Custom?, BackgroundResult?>() {
        override fun createIntent(context: Context, input: Theme.Custom?): Intent =
            Intent(context, CustomThemeActivity::class.java).apply { putExtra(ORIGIN_THEME, input) }

        override fun parseResult(resultCode: Int, intent: Intent?): BackgroundResult? =
            intent?.parcelable(RESULT)
    }

    private lateinit var toolbar: MaterialToolbar
    private lateinit var previewUi: KeyboardPreviewUi
    private lateinit var scrollView: ScrollView
    private lateinit var cropLabel: TextView
    private lateinit var variantRow: LinearLayout
    private lateinit var variantSwitch: MaterialSwitch
    private lateinit var brightnessRow: LinearLayout
    private lateinit var brightnessValue: TextView
    private lateinit var brightnessSlider: Slider

    private var newCreated = true
    private lateinit var theme: Theme.Custom

    private class BackgroundStates {
        lateinit var launcher: ActivityResultLauncher<CropOption>
        var srcImageExtension: String? = null
        var srcTempFile: File? = null
        var cropRect: Rect? = null
        var cropRotation: Int = 0
        var croppedBitmap: Bitmap? = null
        var filteredDrawable: BitmapDrawable? = null
        lateinit var srcImageFile: File
        lateinit var croppedImageFile: File
    }

    private val backgroundStates by lazy { BackgroundStates() }

    private inline fun whenHasBackground(block: BackgroundStates.(Theme.Custom.CustomBackground) -> Unit) {
        theme.backgroundImage?.let { block(backgroundStates, it) }
    }

    private fun BackgroundStates.setKeyVariant(background: Theme.Custom.CustomBackground, darkKeys: Boolean) {
        val template = if (darkKeys) ThemePreset.TransparentLight else ThemePreset.TransparentDark
        theme = template.deriveCustomBackground(
            theme.name,
            background.croppedFilePath,
            background.srcFilePath,
            brightnessSlider.value.roundToInt(),
            background.cropRect,
            background.cropRotation
        )
        filteredDrawable?.let { previewUi.setTheme(theme, it) } ?: previewUi.setTheme(theme)
    }

    private fun makeRowLabel(@StringRes stringRes: Int? = null, clickable: Boolean = false): TextView =
        TextView(this).apply {
            if (stringRes != null) setText(stringRes)
            gravity = Gravity.CENTER_VERTICAL
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(m3Color(com.google.android.material.R.attr.colorOnSurface))
            setPadding(dp(16), 0, dp(16), 0)
            if (clickable) background = m3BorderlessRipple(8f)
        }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_BRIGHTNESS, brightnessSlider.value.roundToInt())
        outState.putBoolean(STATE_DARK_KEYS, variantSwitch.isChecked)
        outState.putBoolean(STATE_CROP_LAUNCHED, cropLaunchedOnce)
        backgroundStates.srcTempFile?.let { outState.putString(STATE_SRC_TEMP, it.absolutePath) }
        backgroundStates.srcImageExtension?.let { outState.putString(STATE_SRC_EXT, it) }
        backgroundStates.cropRect?.let { outState.putParcelable(STATE_CROP_RECT, it) }
        outState.putInt(STATE_CROP_ROT, backgroundStates.cropRotation)
    }

    private var cropLaunchedOnce = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val originTheme = intent?.parcelable<Theme.Custom>(ORIGIN_THEME)?.also { t ->
            theme = t
            whenHasBackground {
                croppedImageFile = File(it.croppedFilePath)
                srcImageFile = File(it.srcFilePath)
                cropRect = it.cropRect
                cropRotation = it.cropRotation
            }
            newCreated = false
        }
        if (originTheme == null) {
            val (n, c, s) = ThemeFilesManager.newCustomBackgroundImages()
            backgroundStates.croppedImageFile = c
            backgroundStates.srcImageFile = s
            theme = ThemePreset.TransparentDark.deriveCustomBackground(n, c.path, s.path)
        }
        if (savedInstanceState != null) {
            cropLaunchedOnce = savedInstanceState.getBoolean(STATE_CROP_LAUNCHED, false)
            savedInstanceState.getString(STATE_SRC_TEMP)?.let { backgroundStates.srcTempFile = File(it) }
            backgroundStates.srcImageExtension = savedInstanceState.getString(STATE_SRC_EXT)
            savedInstanceState.parcelable<Rect>(STATE_CROP_RECT)?.let { backgroundStates.cropRect = it }
            backgroundStates.cropRotation = savedInstanceState.getInt(STATE_CROP_ROT, backgroundStates.cropRotation)
        }

        previewUi = KeyboardPreviewUi(this, theme)
        val surfaceColor = m3Color(com.google.android.material.R.attr.colorSurface)

        toolbar = MaterialToolbar(this).apply {
            setBackgroundColor(surfaceColor)
            elevation = 0f
        }
        cropLabel = makeRowLabel(R.string.recrop_image, clickable = true)
        variantSwitch = MaterialSwitch(this).apply { isChecked = false }
        variantRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = m3BorderlessRipple(8f)
            addView(makeRowLabel(R.string.dark_keys), LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(variantSwitch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(16)
            })
        }
        brightnessValue = makeRowLabel()
        brightnessRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(makeRowLabel(R.string.brightness), LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(brightnessValue, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
        }
        brightnessSlider = Slider(this).apply {
            valueFrom = 0f
            valueTo = 100f
            stepSize = 1f
            value = 70f
            labelBehavior = LabelFormatter.LABEL_GONE
        }

        val hMargin = dp(24)
        val scrollBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(8), 0, dp(24))
            addView(previewUi.root, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            })
            addView(cropLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply {
                marginStart = hMargin
                marginEnd = hMargin
            })
            addView(variantRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = hMargin
                marginEnd = hMargin
            })
            addView(brightnessRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = hMargin
                marginEnd = hMargin
            })
            addView(brightnessSlider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = hMargin
                marginEnd = hMargin
            })
        }
        scrollView = ScrollView(this).apply {
            isFillViewport = true
            addView(scrollBody, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surfaceColor)
            addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(scrollView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }

        if (theme.backgroundImage == null) {
            cropLabel.visibility = View.GONE
            variantRow.visibility = View.GONE
            brightnessRow.visibility = View.GONE
            brightnessSlider.visibility = View.GONE
        }

        enableEdgeToEdge()
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val statusBars = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            val navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            root.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                leftMargin = navBars.left
                rightMargin = navBars.right
            }
            toolbar.updatePadding(top = statusBars.top)
            scrollView.updatePadding(bottom = navBars.bottom)
            insets
        }
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        setContentView(root)

        whenHasBackground { background ->
            val initBrightness = savedInstanceState?.getInt(STATE_BRIGHTNESS, background.brightness) ?: background.brightness
            val initDarkKeys = savedInstanceState?.getBoolean(STATE_DARK_KEYS, !theme.isDark) ?: !theme.isDark
            brightnessSlider.value = initBrightness.coerceIn(0, 100).toFloat()
            variantSwitch.isChecked = initDarkKeys
            launcher = registerForActivityResult(CropContract()) { res ->
                when (res) {
                    CropResult.Fail -> if (newCreated && croppedBitmap == null) cancel()
                    is CropResult.Success -> {
                        lifecycleScope.launch {
                            val decoded = withContext(Dispatchers.IO) { res.bitmap }
                            if (decoded == null) {
                                toast(R.string.import_error)
                                if (newCreated && croppedBitmap == null) cancel()
                                return@launch
                            }
                            if (newCreated) {
                                srcImageExtension = res.srcExtension ?: MimeTypeMap.getSingleton()
                                    .getExtensionFromMimeType(contentResolver.getType(res.srcUri))
                                srcTempFile?.delete()
                                srcTempFile = res.srcTempFile
                            }
                            cropRect = res.rect
                            cropRotation = res.rotation
                            croppedBitmap = decoded
                            filteredDrawable = BitmapDrawable(resources, decoded)
                            updateState()
                        }
                    }
                }
            }
            cropLabel.setOnClickListener { launchCrop(previewUi.intrinsicWidth, previewUi.intrinsicHeight) }
            variantRow.setOnClickListener { variantSwitch.isChecked = !variantSwitch.isChecked }
            variantSwitch.setOnCheckedChangeListener { _, isChecked -> setKeyVariant(background, darkKeys = isChecked) }
            brightnessSlider.addOnChangeListener { _, _, fromUser -> if (fromUser) updateState() }
        }

        if (newCreated) {
            cropLabel.visibility = View.GONE
            whenHasBackground {
                if (!cropLaunchedOnce) {
                    previewUi.onSizeMeasured = { w, h ->
                        if (!cropLaunchedOnce) {
                            cropLaunchedOnce = true
                            launchCrop(w, h)
                        }
                    }
                }
            }
        } else {
            whenHasBackground { bg ->
                lifecycleScope.launch {
                    val decoded = withContext(Dispatchers.IO) {
                        BitmapFactory.decodeFile(bg.croppedFilePath)
                    }
                    if (decoded == null) {
                        toast(R.string.import_error)
                        cancel()
                        return@launch
                    }
                    croppedBitmap = decoded
                    filteredDrawable = BitmapDrawable(resources, decoded)
                    updateState()
                }
            }
        }

        onBackPressedDispatcher.addCallback { cancel() }
    }

    override fun onDestroy() {
        if (isFinishing) {
            backgroundStates.srcTempFile?.delete()
        }
        super.onDestroy()
    }

    private fun BackgroundStates.launchCrop(w: Int, h: Int) {
        if (newCreated) {
            launcher.launch(CropOption.New(w, h))
        } else {
            launcher.launch(CropOption.Edit(w, h, Uri.fromFile(srcImageFile), cropRect, cropRotation))
        }
    }

    @SuppressLint("SetTextI18n")
    private fun BackgroundStates.updateState() {
        val progress = brightnessSlider.value.roundToInt()
        brightnessValue.text = "$progress%"
        filteredDrawable?.let { d ->
            d.colorFilter = DarkenColorFilter(100 - progress)
            previewUi.setBackground(d)
        }
    }

    private fun cancel() {
        backgroundStates.srcTempFile?.delete()
        setResult(RESULT_CANCELED, Intent().apply { putExtra(RESULT, null as BackgroundResult?) })
        finish()
    }

    private fun done() {
        lifecycleScope.withLoadingDialog(this) {
            var failed = false
            whenHasBackground { bg ->
                val bmp = croppedBitmap
                if (bmp == null) {
                    failed = true
                    return@whenHasBackground
                }
                withContext(Dispatchers.IO) {
                    croppedImageFile.delete()
                    croppedImageFile.outputStream().buffered().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    if (newCreated) {
                        val tmpSrc = srcTempFile ?: throw IllegalStateException("Missing staged source image")
                        if (!srcImageExtension.isNullOrBlank()) {
                            srcImageFile = File("${srcImageFile.absolutePath}.$srcImageExtension")
                            theme = theme.copy(backgroundImage = bg.copy(srcFilePath = srcImageFile.absolutePath))
                        }
                        if (!tmpSrc.renameTo(srcImageFile)) {
                            tmpSrc.copyTo(srcImageFile, overwrite = true)
                            tmpSrc.delete()
                        }
                        srcTempFile = null
                    }
                }
            }
            if (failed) {
                toast(R.string.import_error)
                return@withLoadingDialog
            }
            var newTheme = theme
            whenHasBackground { bg ->
                newTheme = theme.copy(
                    backgroundImage = bg.copy(
                        brightness = brightnessSlider.value.roundToInt(),
                        cropRect = cropRect,
                        cropRotation = cropRotation
                    )
                )
            }
            setResult(
                RESULT_OK,
                Intent().apply {
                    putExtra(RESULT, if (newCreated) BackgroundResult.Created(newTheme) else BackgroundResult.Updated(newTheme))
                }
            )
            finish()
        }
    }

    private fun promptDelete() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_theme)
            .setMessage(getString(R.string.delete_theme_msg, theme.name))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                setResult(RESULT_OK, Intent().apply { putExtra(RESULT, BackgroundResult.Deleted(theme.name)) })
                finish()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        if (!newCreated) {
            val delTint = ContextCompat.getColor(this, R.color.red_400)
            menu.item(R.string.delete, R.drawable.ic_baseline_delete_24, delTint, true) { promptDelete() }
        }
        val iconTint = m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant)
        menu.item(R.string.save, R.drawable.ic_baseline_check_24, iconTint, true) { done() }
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        android.R.id.home -> { cancel(); true }
        else -> super.onOptionsItemSelected(item)
    }

    companion object {
        const val RESULT = "result"
        const val ORIGIN_THEME = "origin_theme"
        private const val STATE_BRIGHTNESS = "state_brightness"
        private const val STATE_DARK_KEYS = "state_dark_keys"
        private const val STATE_CROP_LAUNCHED = "state_crop_launched"
        private const val STATE_SRC_TEMP = "state_src_temp"
        private const val STATE_SRC_EXT = "state_src_ext"
        private const val STATE_CROP_RECT = "state_crop_rect"
        private const val STATE_CROP_ROT = "state_crop_rot"
    }
}
