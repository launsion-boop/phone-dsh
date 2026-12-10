// SPDX-License-Identifier: MIT
package com.phonedsh.bot.authz

/**
 * The risk class one tool call belongs to (`BotActionClass.swift`, `action-class-v1`).
 *
 * A [BotToolEffect] already carries the exact instance (`tool`, `operation`,
 * `resource`). A standing approval must not be stored against that instance:
 * `rm -rf build` and `rm -rf dist` are the same decision for the person, and
 * storing the path made every later delete ask again. The action class is the
 * coarser key a standing decision is stored under.
 *
 * Only classes whose consequence is understood and whose scope is one command
 * family are standable. [EXEC_UNKNOWN] is deliberately not: an unparsed
 * command must stay a per-call decision, never a class-wide one.
 */
public enum class BotActionClass(public val wire: String) {
    /**
     * A single, clearly read-only command. No card is drawn for it today; the
     * class exists so a standing read decision can never be confused with a
     * write.
     */
    EXEC_READ("exec:read"),

    /** Delete files or directories (`rm`, `find -delete`). */
    EXEC_DELETE("exec:delete"),

    /** Discard uncommitted Git changes (`git reset --hard`, `git checkout -- .`). */
    EXEC_GIT_RESET("exec:git-reset"),

    /**
     * A command the classifier cannot place (interpreter, pipe, unknown
     * binary, unparseable). It always keeps the one-shot answer.
     */
    EXEC_UNKNOWN("exec:unknown"),
    ;

    /** Whether "always allow" may persist this class. */
    public val isStandable: Boolean
        get() = when (this) {
            EXEC_READ, EXEC_DELETE, EXEC_GIT_RESET -> true
            EXEC_UNKNOWN -> false
        }

    /** The Chinese words under the approval card's standing button. */
    public val zhTitle: String
        get() = when (this) {
            EXEC_READ -> "只读命令"
            EXEC_DELETE -> "删除文件或目录"
            EXEC_GIT_RESET -> "丢弃 Git 未提交改动"
            EXEC_UNKNOWN -> "无法归类的命令"
        }

    /** The English words under the approval card's standing button. */
    public val enTitle: String
        get() = when (this) {
            EXEC_READ -> "read-only commands"
            EXEC_DELETE -> "deleting files or directories"
            EXEC_GIT_RESET -> "discarding uncommitted Git changes"
            EXEC_UNKNOWN -> "commands this build cannot classify"
        }

    public companion object {
        public fun fromWire(value: String): BotActionClass? =
            entries.firstOrNull { it.wire == value }
    }
}

/**
 * Conservative classification of one `bash -c` command (`BotShellActionClassifier`).
 *
 * The classifier is advisory: it never decides whether a command may run, it
 * only decides which class a standing approval may cover. A command it cannot
 * prove is read-only or one known destructive family becomes
 * [BotActionClass.EXEC_UNKNOWN], whose standing answer is refused by
 * construction.
 */
public object BotShellActionClassifier {
    private val readOnlyCommands: Set<String> = setOf(
        "ls", "pwd", "cat", "head", "tail", "grep", "rg", "wc", "stat",
        "du", "df", "echo", "which", "date", "whoami", "true", "file",
        "realpath", "basename", "dirname", "jq", "jaq", "printf",
    )
    private val readOnlyGitSubcommands: Set<String> = setOf(
        "status", "diff", "log", "show", "rev-parse", "ls-files",
    )
    private val findWriteFlags: Set<String> = setOf(
        "-delete", "-exec", "-execdir", "-ok", "-fprint",
    )

    private val rmPattern = Regex("(?:^|[;&|]\\s*)rm\\s+(?:[^\\s;&|]+\\s+)*-", RegexOption.IGNORE_CASE)
    private val findDeletePattern = Regex("(?:^|[;&|]\\s*)find\\s+[^\\n]*(?:\\s|^)-delete(?:\\s|$)", RegexOption.IGNORE_CASE)
    private val gitResetPattern = Regex("(?:^|[;&|]\\s*)git\\s+reset\\s+[^\\n]*--hard", RegexOption.IGNORE_CASE)

    public fun classify(command: String, workspace: String? = null): BotActionClass {
        val text = command.trim()
        if (text.isEmpty()) return BotActionClass.EXEC_UNKNOWN
        // Destructive families first: `rm -rf x; ls` reads as a delete, not as
        // `ls`, and the class must cover the whole command.
        if (isDelete(text)) return BotActionClass.EXEC_DELETE
        if (isGitReset(text)) return BotActionClass.EXEC_GIT_RESET
        if (isPlainReadOnly(text)) return BotActionClass.EXEC_READ
        return BotActionClass.EXEC_UNKNOWN
    }

    /**
     * The delete destructive family the host already classifies for `bash`.
     * Kept in step with [BotApprovalPatternAnalyzer].
     */
    public fun isDelete(command: String): Boolean {
        if (rmPattern.containsMatchIn(command)) return true
        if (command.startsWith("rm ")) return true
        if (findDeletePattern.containsMatchIn(command)) return true
        return false
    }

    public fun isGitReset(command: String): Boolean =
        gitResetPattern.containsMatchIn(command)

    /**
     * Same shape as the DSH-side read-only rule: one simple command and
     * nothing that can redirect, substitute or chain. Deliberately stricter
     * than the analyzer's destructive patterns; a false negative only means
     * "ask again", never a widened grant.
     */
    public fun isPlainReadOnly(command: String): Boolean {
        val text = command.trim()
        if (text.isEmpty() ||
            text.contains(';') || text.contains('|') || text.contains('&') ||
            text.contains('<') || text.contains('>') || text.contains('`') ||
            text.contains("$(") || text.contains('\n') || text.contains('\r')
        ) {
            return false
        }
        val tokens = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val first = tokens.firstOrNull() ?: return false
        if (first == "git") {
            return tokens.size > 1 && tokens[1] in readOnlyGitSubcommands
        }
        if (first == "find") {
            return tokens.drop(1).none { it in findWriteFlags }
        }
        return first in readOnlyCommands
    }
}
