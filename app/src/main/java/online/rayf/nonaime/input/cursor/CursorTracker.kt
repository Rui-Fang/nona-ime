/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package online.rayf.nonaime.input.cursor

import timber.log.Timber
import java.util.ArrayDeque

class CursorTracker {

    val current = CursorRange()

    private val predictions = ArrayDeque<CursorRange>(16)

    /** Start index of the active host composing span, or -1 if none is active. */
    var composingAnchor: Int = -1
        private set

    private var lastOwnCommitTimeMs: Long = 0L
    private var lastOwnCommitLen: Int = 0
    private var lastOwnCommitReplacedComposing: Boolean = false

    private var lastOwnComposingTimeMs: Long = 0L
    private var lastOwnComposingLen: Int = -1
    private var lastOwnComposingActive: Boolean = false
    private var lastOwnDeleteTimeMs: Long = 0L

    val latest: CursorRange
        get() = predictions.peekLast() ?: current

    fun resetTo(start: Int, end: Int = start) {
        predictions.clear()
        current.update(start, end)
        composingAnchor = -1
        lastOwnCommitLen = 0
        lastOwnCommitReplacedComposing = false
        lastOwnComposingLen = -1
        lastOwnComposingActive = false
        lastOwnDeleteTimeMs = 0L
    }

    fun predict(new: CursorRange) {
        if (!latest.rangeEquals(new)) {
            predictions.add(new)
        }
        Timber.d("current: $current; predicted: ${predictions.joinToString()}")
    }

    fun predict(start: Int, end: Int = start) {
        predict(CursorRange(start, end))
    }

    fun predictOffset(offsetStart: Int, offsetEnd: Int = offsetStart) {
        predict(CursorRange(latest.start + offsetStart, latest.end + offsetEnd))
    }

    fun onCommitText(textLength: Int, nowMs: Long) {
        val replacedComposing = composingAnchor >= 0
        val start = if (replacedComposing) composingAnchor else minOf(latest.start, latest.end)
        val endPos = start + textLength
        composingAnchor = -1
        lastOwnComposingActive = false
        predict(endPos, endPos)
        val withinBurst = lastOwnCommitLen > 0 && (nowMs - lastOwnCommitTimeMs) in 0..50L
        lastOwnCommitTimeMs = nowMs
        lastOwnCommitLen = if (withinBurst) lastOwnCommitLen + textLength else textLength
        lastOwnCommitReplacedComposing =
            if (withinBurst) lastOwnCommitReplacedComposing || replacedComposing else replacedComposing
    }

    fun onSetComposingText(textLength: Int, nowMs: Long) {
        if (composingAnchor < 0) {
            composingAnchor = minOf(latest.start, latest.end)
        }
        val endPos = composingAnchor + textLength
        if (textLength == 0) {
            composingAnchor = -1
        }
        predict(endPos, endPos)
        lastOwnComposingTimeMs = nowMs
        lastOwnComposingLen = textLength
        lastOwnComposingActive = textLength > 0
    }

    fun onFinishComposingText(nowMs: Long) {
        composingAnchor = -1
        lastOwnComposingTimeMs = nowMs
        lastOwnComposingLen = 0
        lastOwnComposingActive = false
        predict(latest.end, latest.end)
    }

    fun onDelete(nowMs: Long) {
        lastOwnDeleteTimeMs = nowMs
    }

    /**
     * Reconciles a host `onUpdateSelection` callback against pending own-edit predictions.
     * Returns true if the selection change was caused by our own commit/composing edit.
     */
    fun onHostSelectionUpdate(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
        nowMs: Long
    ): Boolean {
        if (candidatesStart >= 0 && candidatesEnd >= candidatesStart) {
            composingAnchor = candidatesStart
        } else if (candidatesStart == -1 && candidatesEnd == -1) {
            composingAnchor = -1
        }

        var matchedOwn = consume(newSelStart, newSelEnd)
        if (matchedOwn) {
            lastOwnCommitLen = 0
            lastOwnCommitReplacedComposing = false
            lastOwnDeleteTimeMs = 0L
            return true
        }

        if (newSelStart == newSelEnd) {
            // Own setComposingText / finishComposingText tolerance (e.g. hosts with initialSelStart = -1 or stacked partials)
            val compElapsed = nowMs - lastOwnComposingTimeMs
            if (lastOwnComposingLen >= 0 && compElapsed in 0..600L) {
                val matchesActiveSpan = lastOwnComposingActive &&
                    candidatesStart >= 0 &&
                    candidatesEnd == newSelStart &&
                    (candidatesEnd - candidatesStart) > 0
                val matchesClearedSpan = !lastOwnComposingActive &&
                    candidatesStart == -1 &&
                    candidatesEnd == -1 &&
                    (newSelStart == oldSelStart || oldSelStart < 0)
                if (matchesActiveSpan || matchesClearedSpan) {
                    matchedOwn = true
                    predictions.clear()
                    current.update(newSelStart, newSelEnd)
                }
            }

            // Own commitText tolerance (including replacing an active composing span)
            if (!matchedOwn && lastOwnCommitLen > 0) {
                val commitElapsed = nowMs - lastOwnCommitTimeMs
                val deltaStart = newSelStart - oldSelStart
                val deltaEnd = newSelStart - oldSelEnd
                val matchesNormalCommit = deltaStart == lastOwnCommitLen ||
                    deltaEnd == lastOwnCommitLen ||
                    oldSelStart < 0
                val matchesComposingReplace = lastOwnCommitReplacedComposing &&
                    candidatesStart == -1 &&
                    candidatesEnd == -1
                if (commitElapsed in 0..350L && (matchesNormalCommit || matchesComposingReplace)) {
                    matchedOwn = true
                    lastOwnCommitLen = 0
                    lastOwnCommitReplacedComposing = false
                    predictions.clear()
                    current.update(newSelStart, newSelEnd)
                }
            }

            // Own delete tolerance (covers multi-code-unit emoji / ZWJ grapheme deletion)
            if (!matchedOwn && lastOwnDeleteTimeMs > 0L) {
                val delElapsed = nowMs - lastOwnDeleteTimeMs
                val backwardStep = oldSelStart - newSelStart
                if (delElapsed in 0..350L &&
                    candidatesStart == -1 &&
                    candidatesEnd == -1 &&
                    (oldSelStart < 0 || backwardStep in 1..16)
                ) {
                    matchedOwn = true
                    lastOwnDeleteTimeMs = 0L
                    predictions.clear()
                    current.update(newSelStart, newSelEnd)
                }
            }
        }
        return matchedOwn
    }

    fun consume(start: Int, end: Int = start): Boolean {
        if (current.rangeEquals(start, end)) {
            return true
        }
        var matched = false
        while (predictions.isNotEmpty()) {
            if (predictions.removeFirst().rangeEquals(start, end)) {
                matched = true
                break
            }
        }
        current.update(start, end)
        if (!matched) {
            Timber.d("unable to consume [$start,$end]")
        }
        return matched
    }
}
