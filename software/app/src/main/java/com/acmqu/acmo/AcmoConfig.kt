package com.acmqu.acmo

/**
 * The monorepo's `acmo.conf`: prompts, models, voices and defaults. The build copies the file onto the
 * classpath (see `copyAcmoConfig` in app/build.gradle.kts), so it is read the same way on the tablet and
 * in JVM unit tests, and an edit takes effect on the next build -- never at run time.
 *
 * The format is `key = value` lines, `#` comments, and multi-line values written as
 * `key = <<<`, the raw lines, then a line `>>>`. A missing key fails loudly with its name the first
 * time it is read, rather than letting ACMO talk with an empty prompt.
 */
object AcmoConfig {
    private val values: Map<String, String> by lazy {
        val stream = javaClass.classLoader?.getResourceAsStream("acmo.conf")
            ?: error("acmo.conf is not on the classpath: it lives at the monorepo root and is copied in by the build")
        parse(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    fun string(key: String): String = values[key] ?: error("acmo.conf has no '$key'")
    fun int(key: String): Int = string(key).toIntOrNull() ?: error("acmo.conf: '$key' is not a whole number")
    fun long(key: String): Long = string(key).toLongOrNull() ?: error("acmo.conf: '$key' is not a whole number")
    fun double(key: String): Double = string(key).toDoubleOrNull() ?: error("acmo.conf: '$key' is not a number")
    fun boolean(key: String): Boolean = string(key).toBooleanStrictOrNull() ?: error("acmo.conf: '$key' is not true or false")

    /** The file's text as a map. Only the first `=` splits, so a value may hold `=`; a heredoc's body is kept raw. */
    fun parse(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val lines = text.lines()
        var i = 0
        while (i < lines.size) {
            val line = lines[i++].trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            require(eq > 0) { "acmo.conf line $i: expected 'key = value', got '$line'" }
            val key = line.substring(0, eq).trim()
            var value = line.substring(eq + 1).trim()
            if (value == "<<<") {
                val start = i
                val body = mutableListOf<String>()
                while (true) {
                    require(i < lines.size) { "acmo.conf line $start: '$key = <<<' has no closing '>>>'" }
                    val raw = lines[i++]
                    if (raw.trim() == ">>>") break
                    body += raw
                }
                value = body.joinToString("\n")
            }
            require(out.put(key, value) == null) { "acmo.conf: '$key' is set twice" }
        }
        return out
    }
}
