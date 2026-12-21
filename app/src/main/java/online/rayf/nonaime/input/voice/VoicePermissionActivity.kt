/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package online.rayf.nonaime.input.voice

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.core.os.UserManagerCompat
import online.rayf.nonaime.R

class VoicePermissionActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
        } else {
            finish()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_RECORD_AUDIO) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            Toast.makeText(
                applicationContext,
                if (granted) R.string.voice_permission_granted else R.string.voice_permission_denied,
                Toast.LENGTH_SHORT
            ).show()
        }
        finish()
    }

    companion object {
        private const val REQ_RECORD_AUDIO = 9401

        fun launch(context: Context) {
            if (!UserManagerCompat.isUserUnlocked(context)) {
                Toast.makeText(context, "请先解锁屏幕后再授予麦克风权限", Toast.LENGTH_SHORT).show()
                return
            }
            val intent = Intent(context, VoicePermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            runCatching {
                context.startActivity(intent)
            }.onFailure {
                Toast.makeText(context, R.string.voice_permission_denied, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
