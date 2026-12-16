package com.allnetworktools

import com.allnetworktools.util.Csv
import org.junit.Assert.assertEquals
import org.junit.Test

class CsvTest {
    @Test fun formulasBecomeText() {
        assertEquals("a,'=1+1,b\r\n", Csv.guard("a,=1+1,b\r\n"))
        assertEquals("'@SUM(A1),'+cmd|' /C calc'!A0,'-2+3\n", Csv.guard("@SUM(A1),+cmd|' /C calc'!A0,-2+3\n"))
        assertEquals("x,\"'=HYPERLINK(\"\"http://e\"\")\",y\r\n", Csv.guard("x,\"=HYPERLINK(\"\"http://e\"\")\",y\r\n"))
        assertEquals("'\tcmd\n", Csv.guard("\tcmd\n"))
    }

    @Test fun numbersAndPlainTextAreLeftAlone() {
        val s = "t,-12.5,+3,1e-3,-0.5,\"-7\",abc,a=b,\"x,=y\"\r\n"
        assertEquals(s, Csv.guard(s))
    }

    @Test fun aCellAfterAQuotedCommaIsStillChecked() {
        assertEquals("\"a,b\",'=1\n", Csv.guard("\"a,b\",=1\n"))
    }

    @Test fun accentsSurvive() {
        val s = "é,ü,日本\n"
        assertEquals(s, Csv.guard(s))
        assertEquals("'=é\n", Csv.guard("=é\n"))
    }

    /** A spreadsheet with ';' (French locale) or a tab as list separator starts a cell after each of them, in or out of quotes. */
    @Test fun semicolonAndTabStartACellToo() {
        assertEquals("x;'=cmd|'/c calc'!A1\n", Csv.guard("x;=cmd|'/c calc'!A1\n"))
        assertEquals("x\t'=cmd|'/c calc'!A1\n", Csv.guard("x\t=cmd|'/c calc'!A1\n"))
        assertEquals("a,\"x;'=cmd|'/c calc'!A1\",b\r\n", Csv.guard("a,\"x;=cmd|'/c calc'!A1\",b\r\n"))
        assertEquals("a,\"x\t'@SUM(A1)\"\n", Csv.guard("a,\"x\t@SUM(A1)\"\n"))
        assertEquals("a;\"'+1+1\";b\n", Csv.guard("a;\"+1+1\";b\n"))
        // A ';' reader sees a,"b on one side and =1+1 on the other.
        assertEquals("a,\"b;'=1+1;\"\"\"\n", Csv.guard("a,\"b;=1+1;\"\"\"\n"))
        val plain = "a;-12,5;\"-7\";b=c\t+3\tx\n"
        assertEquals(plain, Csv.guard(plain))
    }

    /** A comma reader sees `-1;=1+1` as one cell starting with '-' that is not a number: it gets the apostrophe as before. */
    @Test fun aNumberBeforeASemicolonDoesNotHideTheWholeCell() {
        assertEquals("'-1;'=1+1\n", Csv.guard("-1;=1+1\n"))
        assertEquals("'-1\t'+x'!A1\n", Csv.guard("-1\t+x'!A1\n"))
        assertEquals("a,\"'-12;'=1+1\"\n", Csv.guard("a,\"-12;=1+1\"\n"))
        assertEquals("-12,5\n", Csv.guard("-12,5\n"))
    }

    @Test fun aQuoteInsideAnUnquotedCellIsText() {
        // The spreadsheet opens quotes only at the start of a cell: the comma after a"b still starts a new one.
        assertEquals("a\"b,'=1+1\n", Csv.guard("a\"b,=1+1\n"))
    }
}
