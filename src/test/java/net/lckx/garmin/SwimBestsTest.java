package net.lckx.garmin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import net.lckx.garmin.DescribeGarminFile.Activity;
import net.lckx.garmin.DescribeGarminFile.FitMessage;

class SwimBestsTest {

    /** A pool swim of these length times (0 = a rest), one lap holding them all. */
    private static Activity swim(double pool, double... times) {
        List<FitMessage> m = new ArrayList<>();
        m.add(Fits.poolSession(pool));
        for (double t : times) m.add(Fits.length(t > 0, t > 0 ? t : 60, t > 0 ? 15 : 0));
        m.add(Fits.lap(0, times.length));
        return Fits.activity("lap_swimming", Fits.file(m), null);
    }

    @Test
    void fastestConsecutiveLengthsPerDistance() {
        Map<Integer, Double> b = SwimBests.of(swim(25, 30, 30, 28, 26, 30, 30, 30, 30));
        assertEquals(54.0, b.get(50));       // 28 + 26
        assertEquals(114.0, b.get(100));     // 30 + 28 + 26 + 30
        assertEquals(234.0, b.get(200));     // all eight
        assertFalse(b.containsKey(400));
    }

    @Test
    void aRestEndsTheStretch() {
        Map<Integer, Double> b = SwimBests.of(swim(25, 30, 30, 30, 30, 0, 30, 30, 30, 30));
        assertEquals(120.0, b.get(100));
        assertFalse(b.containsKey(200), "eight lengths, but a rest between them");
    }

    @Test
    void aPhantomTurnOrAMissedTurnBreaksTheStretch() {
        // 15 s: a length split in two by a phantom turn; it must not make a 50 m of 45 s.
        Map<Integer, Double> b = SwimBests.of(swim(25, 30, 30, 15, 30, 30, 30));
        assertEquals(60.0, b.get(50));
        assertFalse(b.containsKey(100), "no four trusted lengths in a row");
        // 50 s: two lengths counted as one.
        b = SwimBests.of(swim(25, 30, 30, 50, 30, 30));
        assertEquals(60.0, b.get(50));
        assertFalse(b.containsKey(100));
    }

    @Test
    void onlyDistancesThatAreAWholeNumberOfLengths() {
        assertTrue(SwimBests.of(swim(14, 20, 20, 20, 20, 20, 20, 20, 20)).isEmpty(), "a 14 m pool has none of the distances");
        Map<Integer, Double> b = SwimBests.of(swim(20, 24, 24, 24, 24, 24));
        assertFalse(b.containsKey(50), "50 m is 2.5 lengths of 20 m");
        assertEquals(120.0, b.get(100));
    }

    @Test
    void roundsToATenthOfASecond() {
        assertEquals(60.3, SwimBests.of(swim(25, 30.14, 30.17, 31)).get(50));
    }

    @Test
    void nothingForOtherSportsOrAHandSetDistance() {
        Activity a = swim(25, 30, 30, 30, 30);
        a.sport = "open_water_swimming";
        assertTrue(SwimBests.of(a).isEmpty());

        Activity m = swim(25, 30, 30, 30, 30);
        m.correction = correction(1, false, 450.0, 30);
        assertTrue(SwimBests.of(m).isEmpty());
    }

    @Test
    void skipsTheLengthsOfARecountedLap() {
        List<FitMessage> m = new ArrayList<>();
        m.add(Fits.poolSession(25));
        for (int i = 0; i < 8; i++) m.add(Fits.length(true, i < 4 ? 30 : 25, 15));
        m.add(Fits.lap(0, 4));
        m.add(Fits.lap(4, 4));
        Activity a = Fits.activity("lap_swimming", Fits.file(m), null);
        assertEquals(50.0, SwimBests.of(a).get(50), "the quick lengths of lap 2");

        a.correction = correction(2, true, null, 30);
        Map<Integer, Double> b = SwimBests.of(a);
        assertEquals(60.0, b.get(50), "lap 2 was recounted: its lengths are not one pool length each");
        assertFalse(b.containsKey(200));
    }

    @Test
    void usesTheCorrectionsLengthTimeAsTheUsualOne() {
        // The swim's own median is 20 s, but the correction knows a real length takes 30 s: 20 s lengths are phantoms.
        Activity a = swim(25, 20, 20, 20, 20, 20, 30, 30);
        a.correction = correction(1, false, null, 30);
        Map<Integer, Double> b = SwimBests.of(a);
        assertEquals(60.0, b.get(50));
    }

    private static SwimCorrection.Result correction(int lap, boolean recounted, Double manual, double secondsPerLength) {
        var self = new SwimCorrection.Self(java.time.LocalDate.of(2026, 1, 1), 15, secondsPerLength, 0.1, 20);
        return new SwimCorrection.Result(Path.of("x.json"), 25, 15, secondsPerLength, "this swim", List.of(), self, false, manual,
                List.of(new SwimCorrection.Lap(lap, 4, 60, 4, recounted, 100)), new double[0]);
    }
}
