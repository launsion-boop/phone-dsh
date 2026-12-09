// SPDX-License-Identifier: MIT
package com.phonedsh.bot.deviceapp

import java.text.Normalizer

/** First violation of the §9 static check. `line` is 0 for `size` and `exit_path`. */
public data class DeviceAppCheckFailure(
    public val code: Code,
    public val path: String,
    public val line: Int,
) {
    public enum class Code(public val wire: String) {
        SIZE("size"),
        LEX("lex"),
        FSTRING("fstring"),
        IMPORT("import"),
        NAME("name"),
        UNDERSCORE("underscore"),
        PERM("perm"),
        EXCEPT("except"),
        EXIT_PATH("exit_path"),
    }
}

/**
 * Token-level static check of a device app (`device-app.md` §9).
 * Conservative: may reject harmless code, never accepts forbidden patterns.
 */
public object DeviceAppValidator {
    private val BASE_MODULES: Set<String> = setOf(
        "time", "math", "random", "json", "gc", "struct", "array",
        "micropython", "lcd", "keys", "ui", "kit", "audio", "battery",
    )

    private val FORBIDDEN_NAMES: Set<String> = setOf(
        "exec", "eval", "compile", "execfile", "open", "__import__",
        "getattr", "setattr", "delattr", "globals", "locals", "vars",
        "dir", "breakpoint", "input", "__builtins__", "machine", "os",
        "sys", "socket", "network", "bluetooth", "_thread", "esp32",
        "_passport", "apprt", "settings",
    )

    private val MIC_NAMES: Set<String> = setOf("record_wav", "readinto", "mic_gain")

    private data class Hit(
        val path: String,
        val line: Int,
        val rule: Int,
        val code: DeviceAppCheckFailure.Code,
    )

    /**
     * Returns `null` when the program passes, else the first violation:
     * `size` (line 0) first, then token violations ordered by `(path, line, rule)`,
     * then `exit_path` (line 0, `main.py`) only when nothing else failed.
     */
    public fun check(files: Map<String, String>, perms: List<String>): DeviceAppCheckFailure? {
        val paths = files.keys.sortedWith(::compareCodePoints)
        for (path in paths) {
            val text = files.getValue(path)
            if (text.toByteArray(Charsets.UTF_8).size > DeviceAppRules.FILE_MAX_BYTES || text.indexOf('\u0000') >= 0) {
                return DeviceAppCheckFailure(DeviceAppCheckFailure.Code.SIZE, path, 0)
            }
        }
        val siblings = paths
            .filter { it.endsWith(".py") && '/' !in it }
            .mapTo(HashSet()) { it.removeSuffix(".py") }
        val allowed = BASE_MODULES + siblings
        val granted = perms.toHashSet()
        val hits = ArrayList<Hit>()
        var exitPath = false
        for (path in paths) {
            if (!path.endsWith(".py")) continue
            val lexed = DeviceAppPythonLexer.tokenize(files.getValue(path))
            val errLine = lexed.errorLine
            if (errLine != null) {
                hits.add(Hit(path, errLine, 1, DeviceAppCheckFailure.Code.LEX))
            }
            if (scan(lexed.tokens, path, allowed, granted, hits)) {
                exitPath = true
            }
        }
        val first = hits.minWithOrNull(
            Comparator { a, b ->
                val p = compareCodePoints(a.path, b.path)
                if (p != 0) p
                else if (a.line != b.line) a.line.compareTo(b.line)
                else a.rule.compareTo(b.rule)
            },
        )
        if (first != null) {
            return DeviceAppCheckFailure(first.code, first.path, first.line)
        }
        return if (exitPath) null else DeviceAppCheckFailure(DeviceAppCheckFailure.Code.EXIT_PATH, "main.py", 0)
    }

    /** Identifiers compare after NFKC so fullwidth `ｅxec` never slips through. */
    private fun normalized(s: String): String {
        for (i in s.indices) {
            if (s[i].code >= 0x80) return Normalizer.normalize(s, Normalizer.Form.NFKC)
        }
        return s
    }

    private fun scan(
        toks: List<DeviceAppToken>,
        path: String,
        allowed: Set<String>,
        perms: Set<String>,
        hits: MutableList<Hit>,
    ): Boolean {
        val n = toks.size
        fun add(line: Int, rule: Int, code: DeviceAppCheckFailure.Code) {
            hits.add(Hit(path, line, rule, code))
        }
        fun isOp(i: Int, s: String): Boolean = i < n && toks[i].kind == DeviceAppToken.Kind.OP && toks[i].text == s
        fun isName(i: Int, s: String? = null): Boolean =
            i < n && toks[i].kind == DeviceAppToken.Kind.NAME && (s == null || normalized(toks[i].text) == s)
        fun isSeparator(i: Int): Boolean {
            val k = toks[i].kind
            return k == DeviceAppToken.Kind.NEWLINE || k == DeviceAppToken.Kind.INDENT || k == DeviceAppToken.Kind.DEDENT
        }

        var exitPath = false
        var prevStart = true
        var i = 0
        while (i < n) {
            val t = toks[i]
            if (t.kind == DeviceAppToken.Kind.STRING && t.isFString) {
                add(t.line, 2, DeviceAppCheckFailure.Code.FSTRING)
            }
            if (t.kind == DeviceAppToken.Kind.NAME) {
                val s = normalized(t.text)
                if (prevStart && (s == "import" || s == "from")) {
                    var j = i + 1
                    if (s == "from") {
                        if (isOp(j, ".") || isOp(j, "...")) {
                            add(t.line, 3, DeviceAppCheckFailure.Code.IMPORT)
                        } else if (j < n && toks[j].kind == DeviceAppToken.Kind.NAME && normalized(toks[j].text) !in allowed) {
                            add(t.line, 3, DeviceAppCheckFailure.Code.IMPORT)
                        }
                        while (j < n && !isName(j, "import") && !isSeparator(j)) j++
                        if (isOp(j + 1, "*")) {
                            add(t.line, 3, DeviceAppCheckFailure.Code.IMPORT)
                        }
                    } else {
                        while (j < n) {
                            if (toks[j].kind != DeviceAppToken.Kind.NAME) break
                            if (normalized(toks[j].text) !in allowed) {
                                add(toks[j].line, 3, DeviceAppCheckFailure.Code.IMPORT)
                            }
                            j++
                            while (j + 1 < n && isOp(j, ".") && toks[j + 1].kind == DeviceAppToken.Kind.NAME) j += 2
                            if (j + 1 < n && isName(j, "as")) j += 2
                            if (isOp(j, ",")) {
                                j++
                                continue
                            }
                            break
                        }
                    }
                }
                if (s in FORBIDDEN_NAMES) add(t.line, 4, DeviceAppCheckFailure.Code.NAME)
                if (s.startsWith("__") && s.endsWith("__") && s.codePointCount(0, s.length) > 4 &&
                    s != "__name__" && s != "__init__"
                ) {
                    add(t.line, 5, DeviceAppCheckFailure.Code.UNDERSCORE)
                }
                if (i > 0 && isOp(i - 1, ".") && s.startsWith("_")) {
                    add(t.line, 5, DeviceAppCheckFailure.Code.UNDERSCORE)
                }
                if (s == "audio" && "audio" !in perms) add(t.line, 6, DeviceAppCheckFailure.Code.PERM)
                if (s == "battery" && "battery" !in perms) add(t.line, 6, DeviceAppCheckFailure.Code.PERM)
                if (s in MIC_NAMES && "mic" !in perms) add(t.line, 6, DeviceAppCheckFailure.Code.PERM)
                if (s == "except") {
                    var j = i + 1
                    var depth = 0
                    var bad = isOp(j, ":")
                    while (j < n && !isSeparator(j)) {
                        val tj = toks[j]
                        if (tj.kind == DeviceAppToken.Kind.OP && (tj.text == "(" || tj.text == "[" || tj.text == "{")) {
                            depth++
                        } else if (tj.kind == DeviceAppToken.Kind.OP && (tj.text == ")" || tj.text == "]" || tj.text == "}")) {
                            depth--
                        } else if (tj.kind == DeviceAppToken.Kind.OP && tj.text == ":" && depth == 0) {
                            break
                        } else if (tj.kind == DeviceAppToken.Kind.NAME) {
                            val name = normalized(tj.text)
                            if (name == "BaseException" || name == "KeyboardInterrupt") bad = true
                        }
                        j++
                    }
                    if (bad) add(t.line, 7, DeviceAppCheckFailure.Code.EXCEPT)
                }
                if (s == "keys" && isOp(i + 1, ".") && i + 2 < n && toks[i + 2].kind == DeviceAppToken.Kind.NAME) {
                    val member = normalized(toks[i + 2].text)
                    if (member == "get" || member == "pressed") exitPath = true
                }
            }
            prevStart = isSeparator(i) || (t.kind == DeviceAppToken.Kind.OP && (t.text == ";" || t.text == ":"))
            i++
        }
        return exitPath
    }

    private fun compareCodePoints(lhs: String, rhs: String): Int {
        var i = 0
        var j = 0
        while (i < lhs.length && j < rhs.length) {
            val cpL = lhs.codePointAt(i)
            val cpR = rhs.codePointAt(j)
            if (cpL != cpR) return cpL.compareTo(cpR)
            i += Character.charCount(cpL)
            j += Character.charCount(cpR)
        }
        return (lhs.length - i).compareTo(rhs.length - j)
    }
}
