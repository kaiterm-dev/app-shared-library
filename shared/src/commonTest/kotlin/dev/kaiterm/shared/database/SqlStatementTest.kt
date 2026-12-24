package dev.kaiterm.shared.database

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SqlStatementTest {
    @Test
    fun aDelimiterInsideACommentOrStringDoesNotEndTheStatement() {
        assertTrue(sqlEndsInsideQuoteOrComment("DELETE FROM sessions\n-- only expired ones"))
        assertTrue(sqlEndsInsideQuoteOrComment("SELECT 1 # trailing"))
        assertTrue(sqlEndsInsideQuoteOrComment("SELECT /* open"))
        assertTrue(sqlEndsInsideQuoteOrComment("INSERT INTO t VALUES ('a"))
        assertTrue(sqlEndsInsideQuoteOrComment("INSERT INTO t VALUES ('it''s"))
        assertTrue(sqlEndsInsideQuoteOrComment("INSERT INTO t VALUES ('a\\'"))
        assertTrue(sqlEndsInsideQuoteOrComment("SELECT `a"))
    }

    @Test
    fun aDelimiterAfterClosedQuotesAndCommentsEndsTheStatement() {
        assertFalse(sqlEndsInsideQuoteOrComment("DELETE FROM sessions\n-- only expired ones;\nWHERE expires < NOW()"))
        assertFalse(sqlEndsInsideQuoteOrComment("SELECT 'a;b', \"c\", `d` /* e; */"))
        assertFalse(sqlEndsInsideQuoteOrComment("SELECT 'it''s', 'a\\'b'"))
        assertFalse(sqlEndsInsideQuoteOrComment("SELECT 5--2"))
        assertFalse(sqlEndsInsideQuoteOrComment(""))
    }

    @Test
    fun controlCharactersInACellAreShownEscaped() {
        val table = DatabaseResultFormatter.format(listOf("value"), listOf(listOf("\u001b]52;c;eA==\u0007")), vertical = false, elapsed = "0.00")

        assertTrue("\\x1b]52;c;eA==\\x07" in table, table)
        assertFalse('\u001b' in table)
    }
}
