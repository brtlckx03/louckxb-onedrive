package net.lckx.garmin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ElevationCorrectionTest {

    private static Map<String, Object> act(String sport, double metres, Double up, Integer device) {
        Map<String, Object> m = new HashMap<>();
        m.put("sport", sport);
        m.put("name", "Hallerbos Hardlopen");
        m.put("distance", metres);
        if (up != null) m.put("elevationGain", up);
        if (device != null) m.put("device", device);
        return m;
    }

    @Test
    void believesOrdinaryAndMountainActivities() {
        assertFalse(ElevationCorrection.suspect(act("running", 10_000, 120.0, 4000)));
        // An Alpine hike at 60 m per km with a barometer is real.
        assertFalse(ElevationCorrection.suspect(act("hiking", 15_000, 900.0, 4000)));
        // A GPS-altitude watch at 20 m per km is still believed.
        assertFalse(ElevationCorrection.suspect(act("running", 10_000, 200.0, 5376)));
    }

    @Test
    void doubtsGpsAltitudeAboveItsLimit() {
        // Hallerbos 2012: 2 724 m for 22 km on the old Forerunner.
        assertTrue(ElevationCorrection.suspect(act("running", 22_000, 2724.0, 5376)));
        assertFalse(ElevationCorrection.suspect(act("running", 22_000, 2724.0 / 5, 4000)));
    }

    @Test
    void doubtsObstacleRacesAndAnythingAbsurd() {
        assertTrue(ElevationCorrection.suspect(act("obstacle_run", 1_900, 2045.0, 4000)));
        assertFalse(ElevationCorrection.suspect(act("obstacle_run", 5_000, 100.0, 4000)));
        assertTrue(ElevationCorrection.suspect(act("cycling", 10_000, 3000.0, 4000)));
    }

    @Test
    void leavesShortOrEmptyActivitiesAlone() {
        assertFalse(ElevationCorrection.suspect(act("running", 400, 500.0, 5376)));
        assertFalse(ElevationCorrection.suspect(act("running", 10_000, null, 5376)));
        assertFalse(ElevationCorrection.suspect(act("running", 10_000, 0.0, 5376)));
        assertEquals(0, ElevationCorrection.gainOf(act("running", 10_000, null, 5376)));
    }

    @Test
    void usesTheCorrectedDistance() {
        Map<String, Object> a = act("running", 1_000, 100.0, 5376);   // 100 m/km on the raw distance
        a.put("correctedDistance", 10_000.0);                        // 10 m/km on the corrected one
        assertFalse(ElevationCorrection.suspect(a));
    }

    @Test
    void gainOfKeepsGarminsNumberWhenBelieved() {
        assertEquals(120, ElevationCorrection.gainOf(act("running", 10_000, 120.0, 4000)));
        assertFalse(ElevationCorrection.corrected(act("running", 10_000, 120.0, 4000)));
    }

    @Test
    void climbedLeavesOutIndoorVirtualAndSwims() {
        assertEquals(0, ElevationCorrection.climbed(act("indoor_cycling", 30_000, 1967.0, 4000)));
        assertEquals(0, ElevationCorrection.climbed(act("virtual_ride", 30_000, 500.0, 4000)));
        assertEquals(0, ElevationCorrection.climbed(act("treadmill_running", 8_000, 40.0, 4000)));
        assertEquals(0, ElevationCorrection.climbed(act("lap_swimming", 1_000, 3.0, 4000)));
        assertEquals(0, ElevationCorrection.climbed(act("open_water_swimming", 1_000, 3.0, 4000)));
        assertEquals(450, ElevationCorrection.climbed(act("cycling", 30_000, 450.0, 4000)));
        assertEquals(120, ElevationCorrection.climbed(act("running", 10_000, 120.0, 4000)));
    }

    @Test
    void utilReadsParsedJson() {
        Map<String, Object> j = Map.of("a", Map.of("b", 3), "s", "x", "l", List.of(1));
        assertEquals(3, Util.at(j, "a", "b"));
        assertNull(Util.at(j, "a", "c"));
        assertNull(Util.at(j, "s", "b"));
        assertEquals(3.0, Util.num(Util.at(j, "a", "b")));
        assertNull(Util.num("3"));
        assertEquals(7.5, Util.numOr(null, 7.5));
        assertEquals("", Util.str(null));
        assertEquals("x", Util.str(j.get("s")));
    }
}
