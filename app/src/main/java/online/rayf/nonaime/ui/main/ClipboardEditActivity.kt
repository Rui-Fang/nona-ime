/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2026 Nona IME Contributors
 */
package online.rayf.nonaime.ui.main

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
import online.rayf.nonaime.R
import online.rayf.nonaime.data.clipboard.ClipboardManager
import online.rayf.nonaime.data.clipboard.CommonPhraseManager
import online.rayf.nonaime.data.clipboard.db.ClipboardEntry
import online.rayf.nonaime.databinding.ActivityClipboardEditBinding
import online.rayf.nonaime.utils.clipboardManager
import online.rayf.nonaime.utils.inputMethodManager
import online.rayf.nonaime.utils.str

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
        if (savedInstanceState != null) {
            mode = savedInstanceState.getInt(STATE_MODE, MODE_CLIPBOARD)
            entryId = savedInstanceState.getInt(STATE_ENTRY_ID, -1)
            phraseId = savedInstanceState.getLong(STATE_PHRASE_ID, -1L)
            applyModeChrome()
        } else {
            processIntent(intent)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_MODE, mode)
        outState.putInt(STATE_ENTRY_ID, entryId)
        outState.putLong(STATE_PHRASE_ID, phraseId)
    }

    private fun applyModeChrome() {
        when (mode) {
            MODE_PHRASE_ADD -> {
                titleText.setText(R.string.add_common_phrase)
                inputLayout.hint = getString(R.string.common_phrase_edit_hint)
                copyButton.visibility = View.GONE
            }
            MODE_PHRASE_EDIT -> {
                titleText.setText(R.string.edit_common_phrase)
                inputLayout.hint = getString(R.string.common_phrase_edit_hint)
                copyButton.visibility = View.VISIBLE
            }
            else -> {
                titleText.setText(R.string.edit_clipboard)
                inputLayout.hint = getString(R.string.clipboard_edit_text_hint)
                copyButton.visibility = View.VISIBLE
            }
        }
    }

    private fun finishEditing(copy: Boolean = false) {
        val str = editText.str
        if (str.isBlank()) {
            inputLayout.error = getString(R.string.cannot_be_empty)
            editText.requestFocus()
            return
        }
        when (mode) {
            MODE_PHRASE_ADD -> {
                CommonPhraseManager.launch { CommonPhraseManager.add(str) }
            }
            MODE_PHRASE_EDIT -> {
                if (phraseId >= 0L) {
                    CommonPhraseManager.launch { CommonPhraseManager.update(phraseId, str) }
                }
            }
            else -> {
                val idToUpdate = entryId
                if (idToUpdate >= 0) {
                    // Use process-scoped ClipboardManager coroutine scope so finish() does not cancel the DB write
                    ClipboardManager.launch { ClipboardManager.updateText(idToUpdate, str) }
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
        applyModeChrome()
        when (mode) {
            MODE_PHRASE_ADD -> {
                phraseId = -1L
                editText.setText("")
            }
            MODE_PHRASE_EDIT -> {
                phraseId = intent.getLongExtra(PHRASE_ID, -1L)
                CommonPhraseManager.get(phraseId)?.let {
                    editText.setText(it.text)
                    editText.setSelection(it.text.length)
                }
            }
            else -> {
                scope.launch {
                    val entry = if (intent.getBooleanExtra(LAST_ENTRY, false)) {
                        ClipboardManager.lastEntry
                    } else {
                        ClipboardManager.get(intent.getIntExtra(ENTRY_ID, -1))
                    }
                    // Never load sensitive clipboard entries (e.g. OTP/passwords) into plaintext editor
                    if (entry == null || entry.sensitive) {
                        finish()
                        return@launch
                    }
                    setEntry(entry)
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            finish()
        }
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
        private const val STATE_MODE = "state_mode"
        private const val STATE_ENTRY_ID = "state_entry_id"
        private const val STATE_PHRASE_ID = "state_phrase_id"
    }
}
