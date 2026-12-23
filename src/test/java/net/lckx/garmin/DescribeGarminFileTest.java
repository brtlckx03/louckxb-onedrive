package net.lckx.garmin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class DescribeGarminFileTest {

    @Test
    void jsStr_escapesEverythingThatCouldEndTheStringOrTheScript() {
        assertEquals("\"a\\\"b\\\\c\\u003c/script>\"", DescribeGarminFile.jsStr("a\"b\\c</script>"));
        assertEquals("\"x\\ny\\rz\\u2028w\\u2029\"", DescribeGarminFile.jsStr("x\ny\rz\u2028w\u2029"));
    }

    @Test
    void localize_translatesHeadersWithATitleToo() {
        String out = DescribeGarminFile.localize("<th>Distance</th><th title=\"Why\" data-nl-title=\"Waarom\">Corrected</th><th>Unknown words</th>");
        assertTrue(out.contains("<th data-nl=\"Afstand\">Distance</th>"), out);
        assertTrue(out.contains("<th title=\"Why\" data-nl-title=\"Waarom\" data-nl=\"Gecorrigeerd\">Corrected</th>"), out);
        assertTrue(out.contains("<th>Unknown words</th>"), out);
    }
}
