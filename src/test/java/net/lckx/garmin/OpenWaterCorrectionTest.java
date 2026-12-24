package net.lckx.garmin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.lckx.garmin.DescribeGarminFile.Activity;
import net.lckx.garmin.DescribeGarminFile.FitFile;
import net.lckx.garmin.DescribeGarminFile.FitMessage;

class OpenWaterCorrectionTest {
    @TempDir
    Path root;

    private static final LocalDate TRIATHLON = LocalDate.of(2026, 8, 30);

    /** An open-water session as the watch writes it: GPS metres, stroke cycles, timer seconds. */
    private static FitFile openWater(double watchMetres, double strokes, double seconds) {
        return Fits.file(List.of(Fits.msg(18, 5, 5, 6, 18, 9, watchMetres * 100, 10, strokes, 8, seconds * 1000)));
    }

    private static Map<String, Object> json(Double distance, Double duration) {
        Map<String, Object> s = new java.util.HashMap<>();
        if (distance != null) s.put("distance", distance);
        if (duration != null) s.put("duration", duration);
        return Map.of("activityTypeDTO", Map.of("typeKey", "open_water_swimming"), "summaryDTO", s);
    }

    /** A pool swim's correction file, as SwimCorrection writes it. */
    private void pool(String date, double poolLength, double secondsPerLength, boolean consistent) throws Exception {
        Path dir = Files.createDirectories(root.resolve(date.substring(0, 4)).resolve(date.substring(5, 7)).resolve(SwimCorrection.DIR));
        Files.writeString(dir.resolve(date + "_9_Zwemmen.json"), """
                {"poolLength": %s, "self": {"strokesPerLength": 20, "secondsPerLength": %s, "spread": 0.1, "lengths": 40, "consistent": %s}}
                """.formatted(poolLength, secondsPerLength, consistent));
    }

    @Test
    void estimatesTheDistanceFromTimeAndPoolPace() throws Exception {
        pool("2026-08-01", 25, 30, true);     // 2:00 per 100 m
        pool("2026-08-20", 25, 30, true);
        OpenWaterCorrection.Result r = OpenWaterCorrection.correct(openWater(427, 800, 1500), json(427.0, 1533.0), TRIATHLON, root);
        assertNotNull(r);
        // 1 533 s (Garmin Connect's duration wins over the FIT timer) at 120 s per 100 m: 1 277.5 m, to the 10 m.
        assertEquals(1280, r.distance());
        assertEquals(427, r.watch(), 1e-9);
        assertEquals(1533, r.seconds());
        assertEquals(120, r.secondsPer100(), 1e-9);
        assertTrue(r.differs());
        assertEquals(List.of(LocalDate.of(2026, 8, 1), LocalDate.of(2026, 8, 20)), r.references());
        assertTrue(r.explanation().contains("2026-08-01 to 2026-08-20"), r.explanation());
    }

    @Test
    void reproducesTheKnownSwimsAtTheirPace() throws Exception {
        // The triathlon: 1 km in 25:33, the watch's GPS said 427 m. At the same pace in the pool the estimate is right.
        pool("2026-08-15", 25, 1533 / 40.0, true);
        OpenWaterCorrection.Result r = OpenWaterCorrection.correct(openWater(427, 800, 1533), json(427.0, 1533.0), TRIATHLON, root);
        assertEquals(OpenWaterCorrection.TRUTH.get(TRIATHLON.toString()), r.distance());
    }

    @Test
    void theNearestFivePoolSwimsWithinAYearGiveThePace() throws Exception {
        for (int d = 1; d <= 7; d++) pool("2026-08-0" + d, 25, 30, true);
        pool("2025-06-01", 25, 10, true);             // over a year before: not used
        pool("2026-08-10", 20, 10, true);             // a short pool: push-offs make it look fast
        pool("2026-08-11", 25, 10, false);            // not a consistent swim
        List<OpenWaterCorrection.PoolSwim> near = OpenWaterCorrection.nearby(root, TRIATHLON);
        assertEquals(5, near.size());
        assertTrue(near.stream().allMatch(p -> p.secondsPerLength() == 30));
        assertEquals(LocalDate.of(2026, 8, 7), near.getFirst().date());
    }

    @Test
    void aDistanceSetInGarminConnectStands() {
        OpenWaterCorrection.Result r = OpenWaterCorrection.correct(openWater(427, 800, 1533), json(1000.0, 1533.0), TRIATHLON, root);
        assertNotNull(r);
        assertTrue(r.edited());
        assertEquals(1000, r.distance());
        assertFalse(r.differs(), "the user's own edit is already Garmin's distance");
    }

    @Test
    void noCorrectionWhenTheGpsKeptUpOrNothingWasSwum() throws Exception {
        pool("2026-08-01", 25, 30, true);
        // 1 280 m estimated against 1 200 m measured: under 15% more, the GPS did well enough.
        assertNull(OpenWaterCorrection.correct(openWater(1200, 800, 1533), json(1200.0, 1533.0), TRIATHLON, root));
        // No strokes, or under two minutes: a GPS test on the shore.
        assertNull(OpenWaterCorrection.correct(openWater(50, 0, 1533), json(50.0, 1533.0), TRIATHLON, root));
        assertNull(OpenWaterCorrection.correct(openWater(50, 30, 100), json(50.0, 100.0), TRIATHLON, root));
    }

    @Test
    void noCorrectionWithoutPoolSwims() {
        assertNull(OpenWaterCorrection.correct(openWater(427, 800, 1533), json(427.0, 1533.0), TRIATHLON, root));
    }

    @Test
    void onlyForOpenWater() throws Exception {
        FitFile fit = openWater(427, 800, 1533);
        assertTrue(OpenWaterCorrection.isOpenWater(fit, json(427.0, null)));
        assertTrue(OpenWaterCorrection.isOpenWater(fit, null), "the FIT session says swimming / open water");
        assertFalse(OpenWaterCorrection.isOpenWater(fit, Map.of("activityTypeDTO", Map.of("typeKey", "lap_swimming"))));
        FitFile pool = Fits.file(List.of(Fits.msg(18, 5, 5, 6, 17)));
        assertFalse(OpenWaterCorrection.isOpenWater(pool, null));
        assertFalse(OpenWaterCorrection.isOpenWater(Fits.file(List.of()), null));

        // An activity counted as another sport (sport-overrides.tsv) is not corrected.
        pool("2026-08-01", 25, 30, true);
        Path month = Files.createDirectories(root.resolve("2026/08"));
        Activity a = Fits.activity("lap_swimming", fit, month.resolve("2026-08-30_5_Triatlon.fit"));
        a.json = json(427.0, 1533.0);
        assertNull(OpenWaterCorrection.correct(a));
        a.sport = "open_water_swimming";
        assertEquals(1280, OpenWaterCorrection.correct(a).distance());
    }

    @Test
    void swimTimeIsConnectsDurationElseTheTimer() {
        FitFile fit = openWater(427, 800, 1500);
        assertEquals(1533, OpenWaterCorrection.swimSeconds(fit, json(null, 1533.0)));
        assertEquals(1500, OpenWaterCorrection.swimSeconds(fit, json(null, null)), 1e-9);
    }

    @Test
    void strokeEstimateUsesMetresPerStroke() {
        var refs = List.of(new OpenWaterCorrection.PoolSwim(TRIATHLON, 25, 20, 30), new OpenWaterCorrection.PoolSwim(TRIATHLON, 25, 25, 30),
                new OpenWaterCorrection.PoolSwim(TRIATHLON, 50, 40, 60));
        // 1.25, 1.0 and 1.25 m per stroke: median 1.25.
        assertEquals(1000, OpenWaterCorrection.strokeEstimate(800, refs), 1e-9);
        assertTrue(Double.isNaN(OpenWaterCorrection.strokeEstimate(800, List.of())));
        assertEquals(120, refs.getFirst().secondsPer100(), 1e-9);
    }

    /** A record with a GPS fix: seconds since the start, metres north of 51° N, 2.75° E. */
    private static FitMessage fix(double t, double north) {
        double lat = 51 + north / 110540, semi = 2147483648.0 / 180;
        return Fits.msg(20, 253, 1_000_000_000 + t, 0, lat * semi, 1, 2.75 * semi);
    }

    @Test
    void gpsRepairBridgesGapsAndDropsJumps() {
        List<FitMessage> m = new ArrayList<>();
        for (int t = 0; t <= 100; t++) m.add(fix(t, t));                 // 1 m/s north for 100 s
        double[] r = OpenWaterCorrection.gpsRepair(Fits.file(m), 100);
        assertEquals(100, r[0], 3.5);   // smoothing pulls the two ends in a little
        assertEquals(1, r[2], 1e-9);

        // Under water from 40 s to 80 s: the gap is bridged with a straight line.
        m.removeIf(x -> x.num(253) > 1_000_000_040 && x.num(253) < 1_000_000_080);
        r = OpenWaterCorrection.gpsRepair(Fits.file(m), 100);
        assertEquals(100, r[0], 5);
        assertEquals(0.6, r[2], 1e-9);  // a fix for 40 + 20 of the 100 s

        // A fix 500 m off (2.5 m/s is beyond any swimmer) is dropped.
        m.add(41, fix(41, 500));
        double[] withJump = OpenWaterCorrection.gpsRepair(Fits.file(m), 100);
        assertEquals(r[0], withJump[0], 1e-6);

        assertNull(OpenWaterCorrection.gpsRepair(Fits.file(List.of(fix(0, 0))), 100));
    }
}
