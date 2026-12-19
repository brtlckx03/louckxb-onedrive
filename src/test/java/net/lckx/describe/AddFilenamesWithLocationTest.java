package net.lckx.describe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AddFilenamesWithLocationTest {

    @Test
    void dayPrefix_readsPhoneAndWhatsAppNames() {
        assertEquals("20260218", AddFilenamesWithLocation.dayPrefix(Path.of("20260218-IMG-WA0012.jpg")));
        assertEquals("20260218", AddFilenamesWithLocation.dayPrefix(Path.of("20260218_132836.jpg")));
        assertNull(AddFilenamesWithLocation.dayPrefix(Path.of("PXL_20260806_203730657.TS.mp4")));
        assertNull(AddFilenamesWithLocation.dayPrefix(Path.of("DSC00676.JPG")));
    }

    @Test
    void mostCommon_picksTheDaysMainLocation() {
        Map<List<String>, Integer> counts = new LinkedHashMap<>();
        counts.put(List.of("Gennep", "Stiemensweg"), 2);
        counts.put(List.of("Gennep", "Heijen", "Het Heijderbos"), 40);

        assertEquals(List.of("Gennep", "Heijen", "Het Heijderbos"),
                AddFilenamesWithLocation.mostCommon(counts).orElseThrow());
        assertTrue(AddFilenamesWithLocation.mostCommon(Map.of()).isEmpty());
    }
}
