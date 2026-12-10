// SPDX-License-Identifier: MIT
package com.phonedsh.ui.bot.state

/**
 * Grok-Bot-parity pacing state machine (`JZt` + `d_t` + `u_t` + `qZt` + `exitUntilMs`)
 * for the live chat activity bubble above `BotComposer` (mirrors iOS `BotActivityPacer`):
 * - Semantic same-step dedup (same category + base text preserves dwell & 60s timer)
 * - 800ms minimum dwell + single-slot latest-wins queue
 * - 800ms gap hold when a concrete tool / SetStatus briefly drops to nil or generic thinking while turnActive
 * - Pre-reveal quiet window: pure thinking 2,500ms, generic working 5,000ms; concrete tool / SetStatus / reviewing / waiting / problem = 0ms
 * - 220ms exit freeze so fade-out preserves the last visible sentence
 * - No 2.4s mid-step rotation; single earliest wake deadline
 */
public class BotActivityPacer {

    public companion object {
        public const val MINIMUM_DWELL_MILLIS: Long = 800L
        public const val GAP_HOLD_MILLIS: Long = 800L
        public const val THINKING_QUIET_MILLIS: Long = 2_500L
        public const val GENERIC_QUIET_MILLIS: Long = 5_000L
        public const val EXIT_FREEZE_MILLIS: Long = 220L
        public const val MINUTE_MILLIS: Long = 60_000L

        private val GENERIC_THINKING_BODIES: Set<String> = setOf(
            "", "思考中", "思考中…", "正在思考", "正在思考…",
            "整理思绪", "整理思绪…", "准备下一步", "准备下一步…",
            "Thinking", "Thinking…",
        )
        private val GENERIC_WORKING_BODIES: Set<String> = setOf(
            "", "等待响应", "处理中", "处理中…", "正在处理", "正在处理…",
            "马上就好", "马上就好…", "Working", "Working…",
        )
        private val SUPPRESSED_REPLYING_BODIES: Set<String> = setOf(
            "正在回复", "正在回复…", "正在回复...",
            "组织语言", "组织语言…", "组织语言...",
            "写回复中", "写回复中…", "写回复中...",
            "正在输入", "正在输入…", "正在输入...",
            "Replying", "Replying…", "Replying...",
            "Typing", "Typing…", "Typing...",
        )

        public fun baseText(activity: BotActivity): String {
            val trimmed = activity.detail.trim()
            return trimmed.ifEmpty { BotActivityPhrases.primaryPhrase(activity.category) }
        }

        public fun isSameStep(left: BotActivity?, right: BotActivity?): Boolean {
            if (left == null || right == null) return left == null && right == null
            return left.category == right.category && baseText(left) == baseText(right)
        }

        public fun quietWindowMillis(activity: BotActivity): Long? {
            if (activity.status == BotActivityStatus.TOOL_RUNNING) return null
            if (activity.category == BotActivityCategory.WAITING ||
                activity.category == BotActivityCategory.REVIEWING
            ) {
                return null
            }
            val base = baseText(activity)
            if (activity.category == BotActivityCategory.THINKING && base in GENERIC_THINKING_BODIES) {
                return THINKING_QUIET_MILLIS
            }
            if (activity.category == BotActivityCategory.GENERIC && base in GENERIC_WORKING_BODIES) {
                return GENERIC_QUIET_MILLIS
            }
            return null
        }

        public fun isConcrete(activity: BotActivity): Boolean =
            quietWindowMillis(activity) == null && activity.category != BotActivityCategory.REPLYING

        private fun isSuppressedReplying(activity: BotActivity): Boolean {
            if (activity.category == BotActivityCategory.REPLYING) return true
            val base = baseText(activity)
            return base in SUPPRESSED_REPLYING_BODIES
        }
    }

    public var shown: BotActivity? = null
        private set
    public var displayText: String = ""
        private set
    public var isVisible: Boolean = false
        private set
    public var isExiting: Boolean = false
        private set
    public var nextDeadline: Long? = null
        private set

    private var turnStartedAt: Long? = null
    private var displayedAt: Long = 0L
    private var stepStartedAt: Long = 0L
    private var queued: BotActivity? = null
    private var gapHoldUntil: Long? = null
    private var pendingGapFallback: BotActivity? = null
    private var exitUntil: Long? = null
    private var currentProblem: Boolean = false

    public fun receive(
        rawNext: BotActivity?,
        turnActive: Boolean,
        urgent: Boolean = false,
        problem: Boolean = false,
        now: Long,
    ) {
        currentProblem = problem
        val effectiveNext: BotActivity? = rawNext?.let { candidate ->
            if (problem || urgent) {
                candidate
            } else if (isSuppressedReplying(candidate)) {
                null
            } else {
                candidate
            }
        }

        if ((problem || urgent) && effectiveNext != null) {
            exitUntil = null
            isExiting = false
            gapHoldUntil = null
            pendingGapFallback = null
            queued = null
            if (turnStartedAt == null) turnStartedAt = now
            commitShown(effectiveNext, now, preserveTimer = isSameStep(shown, effectiveNext))
            recompute(now, urgent = true, problem = problem)
            return
        }

        if (effectiveNext == null) {
            val current = shown
            if (turnActive && current != null && isConcrete(current) && !isExiting) {
                queued = null
                pendingGapFallback = null
                if (gapHoldUntil == null) {
                    gapHoldUntil = now + GAP_HOLD_MILLIS
                }
                val holdUntil = gapHoldUntil
                if (holdUntil != null && now < holdUntil) {
                    recompute(now, urgent = false, problem = false)
                    return
                }
            }
            gapHoldUntil = null
            pendingGapFallback = null
            queued = null
            enterExitOrIdle(now, turnActive)
            return
        }

        if (isExiting) {
            isExiting = false
            exitUntil = null
        }

        val existingStart = turnStartedAt
        if (existingStart == null) {
            turnStartedAt = if (effectiveNext.startedAt > 0L) minOf(now, effectiveNext.startedAt) else now
        } else if (effectiveNext.startedAt > 0L && effectiveNext.startedAt < existingStart) {
            turnStartedAt = effectiveNext.startedAt
        }

        if (isSameStep(shown, effectiveNext)) {
            gapHoldUntil = null
            pendingGapFallback = null
            queued = null
            shown = effectiveNext
            recompute(now, urgent = false, problem = false)
            return
        }

        val current = shown
        if (turnActive && current != null && isConcrete(current) && !isConcrete(effectiveNext)) {
            queued = null
            pendingGapFallback = effectiveNext
            if (gapHoldUntil == null) {
                gapHoldUntil = now + GAP_HOLD_MILLIS
            }
            val holdUntil = gapHoldUntil
            if (holdUntil != null && now < holdUntil) {
                recompute(now, urgent = false, problem = false)
                return
            }
            gapHoldUntil = null
            pendingGapFallback = null
        } else {
            gapHoldUntil = null
            pendingGapFallback = null
        }

        val currentlyQuiet = shown != null && !isVisible
        val canCommitNow = shown == null ||
            (currentlyQuiet && isConcrete(effectiveNext)) ||
            (now - displayedAt >= MINIMUM_DWELL_MILLIS)

        if (canCommitNow) {
            queued = null
            commitShown(effectiveNext, now, preserveTimer = false)
        } else {
            queued = effectiveNext
        }
        recompute(now, urgent = false, problem = false)
    }

    public fun tick(now: Long) {
        val exit = exitUntil
        if (exit != null && now >= exit) {
            resetToIdle(keepTurnStart = false)
            return
        }
        val holdUntil = gapHoldUntil
        if (holdUntil != null && now >= holdUntil) {
            gapHoldUntil = null
            val fallback = pendingGapFallback
            pendingGapFallback = null
            if (fallback != null) {
                commitShown(fallback, now, preserveTimer = false)
            } else {
                enterExitOrIdle(now, turnActive = false)
                return
            }
        }
        val pendingQueued = queued
        if (pendingQueued != null && now - displayedAt >= MINIMUM_DWELL_MILLIS) {
            queued = null
            commitShown(pendingQueued, now, preserveTimer = false)
        }
        recompute(now, urgent = false, problem = currentProblem)
    }

    private fun commitShown(next: BotActivity, now: Long, preserveTimer: Boolean) {
        shown = next
        if (!preserveTimer) {
            displayedAt = now
            stepStartedAt = if (next.startedAt > 0L) next.startedAt else now
        }
    }

    private fun enterExitOrIdle(now: Long, turnActive: Boolean) {
        if (isVisible && displayText.isNotEmpty()) {
            isExiting = true
            isVisible = false
            exitUntil = now + EXIT_FREEZE_MILLIS
            nextDeadline = exitUntil
        } else if (isExiting && exitUntil != null && now < exitUntil!!) {
            isVisible = false
            nextDeadline = exitUntil
        } else {
            resetToIdle(keepTurnStart = turnActive)
        }
    }

    private fun resetToIdle(keepTurnStart: Boolean) {
        shown = null
        displayText = ""
        isVisible = false
        isExiting = false
        nextDeadline = null
        displayedAt = 0L
        stepStartedAt = 0L
        queued = null
        gapHoldUntil = null
        pendingGapFallback = null
        exitUntil = null
        if (!keepTurnStart) {
            turnStartedAt = null
        }
    }

    private fun recompute(now: Long, urgent: Boolean, problem: Boolean) {
        val current = shown
        if (current == null) {
            if (!isExiting) {
                displayText = ""
                isVisible = false
                nextDeadline = null
            }
            return
        }

        val quietMs = if (urgent || problem) null else quietWindowMillis(current)
        val origin = turnStartedAt ?: displayedAt
        val quietUntil = quietMs?.let { origin + it }
        val inQuiet = quietUntil != null && now < quietUntil

        if (inQuiet) {
            isVisible = false
            displayText = ""
        } else {
            isVisible = true
            val base = baseText(current)
            val minutes = if (stepStartedAt > 0L && now >= stepStartedAt + MINUTE_MILLIS) {
                maxOf(1, ((now - stepStartedAt) / MINUTE_MILLIS).toInt())
            } else {
                0
            }
            displayText = if (minutes > 0) "$base · $minutes 分钟" else base
        }

        val deadlines = mutableListOf<Long>()
        if (quietUntil != null && quietUntil > now) {
            deadlines += quietUntil
        }
        val hold = gapHoldUntil
        if (hold != null && hold > now) {
            deadlines += hold
        }
        if (queued != null) {
            deadlines += maxOf(now, displayedAt + MINIMUM_DWELL_MILLIS)
        }
        if (!inQuiet && stepStartedAt > 0L) {
            val elapsed = maxOf(0L, now - stepStartedAt)
            val nextMin = (elapsed / MINUTE_MILLIS) + 1L
            deadlines += stepStartedAt + nextMin * MINUTE_MILLIS
        }
        val exit = exitUntil
        if (exit != null && exit > now) {
            deadlines += exit
        }
        nextDeadline = deadlines.filter { it > now }.minOrNull()
    }
}
