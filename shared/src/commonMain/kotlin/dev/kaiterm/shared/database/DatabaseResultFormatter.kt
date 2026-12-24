package dev.kaiterm.shared.database

object DatabaseResultFormatter {
    fun format(columns: List<String>, rows: List<List<String>>, vertical: Boolean, elapsed: String): String {
        val values = rows.map { row -> row.map(::displayValue) }
        val output = StringBuilder()
        if (vertical) {
            values.forEachIndexed { index, row ->
                output.append("*************************** ${index + 1}. row ***************************\r\n")
                columns.forEachIndexed { column, name -> output.append("$name: ${row[column]}\r\n") }
            }
        } else {
            val widths = columns.indices.map { column ->
                maxOf(columns[column].length, values.maxOfOrNull { it[column].length } ?: 0).coerceAtMost(80)
            }
            val border = widths.joinToString("+", "+", "+\r\n") { "-".repeat(it + 2) }
            fun row(cells: List<String>) = cells.mapIndexed { index, value ->
                " ${value.take(widths[index]).padEnd(widths[index])} "
            }.joinToString("|", "|", "|\r\n")
            output.append(border).append(row(columns)).append(border)
            values.forEach { output.append(row(it)) }
            output.append(border)
        }
        return output.append("${rows.size} rows in set ($elapsed sec)\r\n").toString()
    }

    private val controlCharacter = Regex("[\u0000-\u001f\u007f-\u009f]")

    // Stored data is untrusted: an escape sequence in a cell would otherwise be run by the terminal that shows it.
    private fun displayValue(value: String) = value.replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t")
        .replace(controlCharacter) { "\\x" + it.value[0].code.toString(16).padStart(2, '0') }
}
