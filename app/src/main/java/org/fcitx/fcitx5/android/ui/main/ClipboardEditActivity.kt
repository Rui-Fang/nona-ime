/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.addTextChangedListener
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.clipboard.ClipboardManager
import org.fcitx.fcitx5.android.data.clipboard.CommonPhraseManager
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.databinding.ActivityClipboardEditBinding
import org.fcitx.fcitx5.android.utils.clipboardManager
import org.fcitx.fcitx5.android.utils.inputMethodManager
import org.fcitx.fcitx5.android.utils.str

class ClipboardEditActivity : AppCompatActivity() {

    private val scope: CoroutineScope = MainScope()

    private lateinit var titleText: TextView
    private lateinit var inputLayout: TextInputLayout
    private lateinit var editText: EditText
    private lateinit var copyButton: Button

    private var mode: Int = MODE_CLIPBOARD
    private var entryId: Int = -1
    private var phraseId: Long = -1L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.attributes.gravity = Gravity.TOP
        val binding = ActivityClipboardEditBinding.inflate(layoutInflater).apply {
            titleText = clipboardEditTitle
            inputLayout = clipboardEditLayout
            editText = clipboardEditText
            copyButton = clipboardEditCopy
            editText.addTextChangedListener { inputLayout.error = null }
            clipboardEditCancel.setOnClickListener { finish() }
            clipboardEditOk.setOnClickListener { finishEditing() }
            clipboardEditCopy.setOnClickListener { finishEditing(copy = true) }
        }
        setContentView(binding.root)
        window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        inputMethodManager.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
        processIntent(intent)
    }

    private fun finishEditing(copy: Boolean = false) {
        val str = editText.str
        when (mode) {
            MODE_PHRASE_ADD -> {
                if (str.isBlank()) {
                    inputLayout.error = getString(R.string.cannot_be_empty)
                    editText.requestFocus()
                    return
                }
                CommonPhraseManager.launch {
                    CommonPhraseManager.add(str)
                }
            }
            MODE_PHRASE_EDIT -> {
                if (str.isBlank()) {
                    inputLayout.error = getString(R.string.cannot_be_empty)
                    editText.requestFocus()
                    return
                }
                if (phraseId >= 0L) {
                    CommonPhraseManager.launch {
                        CommonPhraseManager.update(phraseId, str)
                    }
                }
            }
            else -> {
                scope.launch {
                    ClipboardManager.updateText(entryId, str)
                }
            }
        }
        if (copy && str.isNotEmpty()) {
            clipboardManager.setPrimaryClip(ClipData.newPlainText("", str))
        }
        finish()
    }

    private fun setEntry(entry: ClipboardEntry) {
        entryId = entry.id
        editText.setText(entry.text)
        editText.setSelection(entry.text.length)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        processIntent(intent)
    }

    private fun processIntent(intent: Intent) {
        inputLayout.error = null
        mode = intent.getIntExtra(MODE, MODE_CLIPBOARD)
        when (mode) {
            MODE_PHRASE_ADD -> {
                phraseId = -1L
                titleText.setText(R.string.add_common_phrase)
                inputLayout.hint = getString(R.string.common_phrase_edit_hint)
                editText.setText("")
                copyButton.visibility = View.GONE
            }
            MODE_PHRASE_EDIT -> {
                phraseId = intent.getLongExtra(PHRASE_ID, -1L)
                titleText.setText(R.string.edit_common_phrase)
                inputLayout.hint = getString(R.string.common_phrase_edit_hint)
                copyButton.visibility = View.VISIBLE
                CommonPhraseManager.get(phraseId)?.let {
                    editText.setText(it.text)
                    editText.setSelection(it.text.length)
                }
            }
            else -> {
                titleText.setText(R.string.edit_clipboard)
                inputLayout.hint = getString(R.string.clipboard_edit_text_hint)
                copyButton.visibility = View.VISIBLE
                scope.launch {
                    intent.run {
                        if (getBooleanExtra(LAST_ENTRY, false)) {
                            ClipboardManager.lastEntry
                        } else {
                            ClipboardManager.get(getIntExtra(ENTRY_ID, -1))
                        }
                    }?.let { setEntry(it) }
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    companion object {
        const val MODE = "mode"
        const val MODE_CLIPBOARD = 0
        const val MODE_PHRASE_ADD = 1
        const val MODE_PHRASE_EDIT = 2
        const val ENTRY_ID = "id"
        const val PHRASE_ID = "phrase_id"
        const val LAST_ENTRY = "last_entry"
    }
}
