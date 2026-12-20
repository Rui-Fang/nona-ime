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
        var srcImageBuffer: ByteArray? = null
        var cropRect: Rect? = null
        var cropRotation: Int = 0
        lateinit var croppedBitmap: Bitmap
        lateinit var filteredDrawable: BitmapDrawable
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
        previewUi.setTheme(theme, filteredDrawable)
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val originTheme = intent?.parcelable<Theme.Custom>(ORIGIN_THEME)?.also { t ->
            theme = t
            whenHasBackground {
                croppedImageFile = File(it.croppedFilePath)
                srcImageFile = File(it.srcFilePath)
                cropRect = it.cropRect
                cropRotation = it.cropRotation
                croppedBitmap = BitmapFactory.decodeFile(it.croppedFilePath)
                filteredDrawable = BitmapDrawable(resources, croppedBitmap)
            }
            newCreated = false
        }
        if (originTheme == null) {
            val (n, c, s) = ThemeFilesManager.newCustomBackgroundImages()
            backgroundStates.croppedImageFile = c
            backgroundStates.srcImageFile = s
            theme = ThemePreset.TransparentDark.deriveCustomBackground(n, c.path, s.path)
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
            brightnessSlider.value = background.brightness.coerceIn(0, 100).toFloat()
            variantSwitch.isChecked = !theme.isDark
            launcher = registerForActivityResult(CropContract()) {
                when (it) {
                    CropResult.Fail -> if (newCreated) cancel()
                    is CropResult.Success -> {
                        if (newCreated) {
                            srcImageExtension = MimeTypeMap.getSingleton()
                                .getExtensionFromMimeType(contentResolver.getType(it.srcUri))
                            srcImageBuffer = contentResolver.openInputStream(it.srcUri)!!.use { s -> s.readBytes() }
                        }
                        cropRect = it.rect
                        cropRotation = it.rotation
                        croppedBitmap = it.bitmap
                        filteredDrawable = BitmapDrawable(resources, croppedBitmap)
                        updateState()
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
                previewUi.onSizeMeasured = { w, h -> launchCrop(w, h) }
            }
        } else {
            whenHasBackground { updateState() }
        }

        onBackPressedDispatcher.addCallback { cancel() }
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
        filteredDrawable.colorFilter = DarkenColorFilter(100 - progress)
        previewUi.setBackground(filteredDrawable)
    }

    private fun cancel() {
        setResult(RESULT_CANCELED, Intent().apply { putExtra(RESULT, null as BackgroundResult?) })
        finish()
    }

    private fun done() {
        lifecycleScope.withLoadingDialog(this) {
            whenHasBackground { bg ->
                withContext(Dispatchers.IO) {
                    croppedImageFile.delete()
                    croppedImageFile.outputStream().use { croppedBitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    if (newCreated) {
                        if (srcImageExtension != null) {
                            srcImageFile = File("${srcImageFile.absolutePath}.$srcImageExtension")
                            theme = theme.copy(backgroundImage = bg.copy(srcFilePath = srcImageFile.absolutePath))
                        }
                        srcImageFile.writeBytes(srcImageBuffer!!)
                    }
                }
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
    }
}
