/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2024-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Parcelable
import android.view.Menu
import android.view.ViewGroup
import android.widget.LinearLayout
import android.webkit.MimeTypeMap
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.graphics.drawable.DrawerArrowDrawable
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.canhub.cropper.CropImageOptions
import com.canhub.cropper.CropImageView
import com.google.android.material.appbar.MaterialToolbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.IgnoredOnParcel
import kotlinx.parcelize.Parcelize
import online.rayf.nonaime.R
import online.rayf.nonaime.ui.common.withLoadingDialog
import online.rayf.nonaime.utils.dp
import online.rayf.nonaime.utils.item
import online.rayf.nonaime.utils.m3Color
import online.rayf.nonaime.utils.parcelable
import online.rayf.nonaime.utils.subMenu
import online.rayf.nonaime.utils.toast
import timber.log.Timber
import java.io.File

class CropImageActivity : AppCompatActivity() {

    companion object {
        const val CROP_OPTIONS = "crop_options"
        const val CROP_RESULT = "crop_result"
    }

    sealed class CropOption : Parcelable {
        abstract val width: Int
        abstract val height: Int

        @Parcelize
        data class New(override val width: Int, override val height: Int) : CropOption()

        @Parcelize
        data class Edit(
            override val width: Int,
            override val height: Int,
            val sourceUri: Uri,
            val initialRect: Rect? = null,
            val initialRotation: Int = 0
        ) : CropOption()
    }

    sealed class CropResult : Parcelable {
        @Parcelize
        data object Fail : CropResult()

        @Parcelize
        data class Success(
            val rect: Rect,
            val rotation: Int,
            val file: File,
            val srcUri: Uri,
            val srcTempFile: File? = null,
            val srcExtension: String? = null
        ) : CropResult() {
            @IgnoredOnParcel
            private var _bitmap: Bitmap? = null
            val bitmap: Bitmap?
                get() {
                    _bitmap?.let { return it }
                    val decoded = BitmapFactory.decodeFile(file.path)
                    _bitmap = decoded
                    file.delete()
                    return decoded
                }
        }
    }

    class CropContract : ActivityResultContract<CropOption, CropResult>() {
        override fun createIntent(context: Context, input: CropOption): Intent =
            Intent(context, CropImageActivity::class.java).putExtra(CROP_OPTIONS, input)

        override fun parseResult(resultCode: Int, intent: Intent?): CropResult {
            val result = intent?.parcelable<CropResult.Success>(CROP_RESULT)
            return if (resultCode != RESULT_OK || result == null) CropResult.Fail else result
        }
    }

    private lateinit var cropOption: CropOption
    private lateinit var root: LinearLayout
    private lateinit var toolbar: MaterialToolbar
    private lateinit var cropView: CropImageView
    private var sourceImageUri: Uri? = null

    private val launcher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) {
            setResult(RESULT_CANCELED)
            finish()
        } else {
            sourceImageUri = uri
            cropView.setImageUriAsync(uri)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        sourceImageUri?.let { outState.putParcelable(STATE_SOURCE_URI, it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cropOption = intent.parcelable<CropOption>(CROP_OPTIONS) ?: CropOption.New(1, 1)
        sourceImageUri = savedInstanceState?.parcelable(STATE_SOURCE_URI)
        enableEdgeToEdge()
        setupRootView()
        setContentView(root)
        setupCropView(cropOption, restored = savedInstanceState != null)
        onBackPressedDispatcher.addCallback {
            setResult(RESULT_CANCELED)
            finish()
        }
        toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
    }

    private fun setupRootView() {
        val surfaceColor = m3Color(com.google.android.material.R.attr.colorSurface)
        toolbar = MaterialToolbar(this).apply {
            setBackgroundColor(surfaceColor)
            elevation = 0f
            navigationIcon = DrawerArrowDrawable(context).apply { progress = 1f }
            setupToolbarMenu(menu)
        }
        cropView = CropImageView(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surfaceColor)
            addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(cropView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, windowInsets ->
            val statusBars = windowInsets.getInsets(WindowInsetsCompat.Type.statusBars())
            val navBars = windowInsets.getInsets(WindowInsetsCompat.Type.navigationBars())
            root.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                leftMargin = navBars.left
                rightMargin = navBars.right
                bottomMargin = navBars.bottom
            }
            toolbar.updatePadding(top = statusBars.top)
            windowInsets
        }
    }

    private fun setupToolbarMenu(menu: Menu) {
        val iconTint = m3Color(com.google.android.material.R.attr.colorOnSurfaceVariant)
        menu.item(R.string.rotate, R.drawable.ic_baseline_rotate_right_24, iconTint, true) {
            cropView.rotateImage(90)
        }
        menu.subMenu(R.string.flip, R.drawable.ic_baseline_flip_24, iconTint, true) {
            item(R.string.flip_vertically) { cropView.flipImageVertically() }
            item(R.string.flip_horizontally) { cropView.flipImageHorizontally() }
        }
        menu.item(R.string.crop, R.drawable.ic_baseline_check_24, iconTint, true) {
            onCropImage()
        }
    }

    private fun setupCropView(option: CropOption, restored: Boolean) {
        cropView.setImageCropOptions(
            CropImageOptions(
                snapRadius = 0f,
                guidelines = CropImageView.Guidelines.ON_TOUCH,
                showProgressBar = true,
                progressBarColor = m3Color(androidx.appcompat.R.attr.colorPrimary),
                borderLineThickness = dp(1f),
                borderCornerOffset = 0f
            )
        )
        cropView.setAspectRatio(option.width, option.height)
        val savedUri = sourceImageUri
        if (restored && savedUri != null) {
            cropView.setImageUriAsync(savedUri)
            return
        }
        when (option) {
            is CropOption.New -> launcher.launch("image/*")
            is CropOption.Edit -> {
                sourceImageUri = option.sourceUri
                cropView.setOnSetImageUriCompleteListener { view, _, _ ->
                    view.cropRect = option.initialRect
                    view.rotatedDegrees = option.initialRotation
                    cropView.setOnSetImageUriCompleteListener(null)
                }
                cropView.setImageUriAsync(option.sourceUri)
            }
        }
    }

    private fun onCropImage() {
        val srcUri = sourceImageUri ?: run {
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        val cropRect = cropView.cropRect ?: run {
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        val rotation = cropView.rotatedDegrees
        val bitmap = cropView.getCroppedImage(
            reqWidth = cropOption.width,
            reqHeight = cropOption.height,
            options = CropImageView.RequestSizeOptions.RESIZE_INSIDE
        ) ?: run {
            setResult(RESULT_CANCELED)
            finish()
            return
        }
        lifecycleScope.withLoadingDialog(this) {
            val tempOutFile = File.createTempFile("cropped", ".png", cacheDir)
            var tempSrcFile: File? = null
            try {
                val srcExt = MimeTypeMap.getSingleton()
                    .getExtensionFromMimeType(contentResolver.getType(srcUri))
                withContext(Dispatchers.IO) {
                    tempOutFile.outputStream().buffered().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    // Copy original image into app cache while temporary SAF/gallery URI read grant is still active
                    if (cropOption is CropOption.New) {
                        val copy = File.createTempFile("crop_src_", ".tmp", cacheDir)
                        tempSrcFile = copy
                        contentResolver.openInputStream(srcUri)?.use { inp ->
                            copy.outputStream().buffered().use { out -> inp.copyTo(out) }
                        } ?: throw IllegalStateException("Cannot read source image URI")
                    }
                }
                val success = CropResult.Success(
                    rect = cropRect,
                    rotation = rotation,
                    file = tempOutFile,
                    srcUri = srcUri,
                    srcTempFile = tempSrcFile,
                    srcExtension = srcExt
                )
                setResult(RESULT_OK, Intent().putExtra(CROP_RESULT, success))
            } catch (e: Exception) {
                tempOutFile.delete()
                tempSrcFile?.delete()
                Timber.e(e, "Exception when cropping image")
                toast(e)
                setResult(RESULT_CANCELED)
            }
            finish()
        }
    }

    private val STATE_SOURCE_URI = "state_source_uri"
}
