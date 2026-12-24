package dev.kaiterm.shared.database

/** The largest SQL source file a database terminal runs. */
const val MAX_SQL_SOURCE_BYTES = 32L * 1024 * 1024

/** Whether [sql] ends inside a quoted string, a quoted identifier or a comment, where a delimiter does not end the statement. */
fun sqlEndsInsideQuoteOrComment(sql: String): Boolean {
    var index = 0
    while (index < sql.length) {
        val character = sql[index]
        when {
            character == '\'' || character == '"' || character == '`' -> {
                index++
                while (true) {
                    if (index >= sql.length) return true
                    if (sql[index] == '\\' && character != '`') index++
                    else if (sql[index] == character) { if (sql.getOrNull(index + 1) == character) index++ else break }
                    index++
                }
                index++
            }
            sql.startsWith("/*", index) -> {
                val end = sql.indexOf("*/", index + 2)
                if (end < 0) return true
                index = end + 2
            }
            character == '#' || (sql.startsWith("--", index) && (index + 2 == sql.length || sql[index + 2].isWhitespace())) -> {
                val end = sql.indexOf('\n', index)
                if (end < 0) return true
                index = end + 1
            }
            else -> index++
        }
    }
    return false
}
