package net.lckx.garmin;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.lckx.garmin.DescribeGarminFile.Activity;
import net.lckx.garmin.DescribeGarminFile.FitMessage;

class SwimCorrectionTest {
    @TempDir
    Path root;

    /** The reference swims are read once per run; each test starts with its own account folder. */
    @BeforeEach
    void forgetReferences() throws Exception {
        Field f = SwimCorrection.class.getDeclaredField("known");
        f.setAccessible(true);
        f.set(null, null);
    }

    /** One lap of lengths: [seconds, strokes] each. */
    private static List<double[]> lengths(int n, double seconds, double strokes) {
        List<double[]> l = new ArrayList<>();
        for (int i = 0; i < n; i++) l.add(new double[]{seconds, strokes});
        return l;
    }

    @SafeVarargs
    private Activity swim(String date, List<double[]>... laps) throws Exception {
        List<FitMessage> m = new ArrayList<>();
        m.add(Fits.poolSession(25));
        int first = 0;
        for (List<double[]> lap : laps) {
            for (double[] len : lap) m.add(Fits.length(true, len[0], len[1]));
            m.add(Fits.lap(first, lap.size()));
            first += lap.size();
        }
        Path month = Files.createDirectories(root.resolve(date.substring(0, 4)).resolve(date.substring(5, 7)));
        return Fits.activity("lap_swimming", Fits.file(m), month.resolve(date + "_42_Zwemmen.fit"));
    }

    @Test
    void aConsistentSwimStandsAsRecorded() throws Exception {
        SwimCorrection.Result r = SwimCorrection.update(swim("2026-11-05", lengths(10, 30, 15), lengths(10, 31, 16))).orElseThrow();
        assertEquals(20, r.lengths());
        assertEquals(500, r.distance());
        assertFalse(r.differs());
        assertTrue(r.self().trusted());
        assertEquals("this swim", r.referenceSource());
        assertTrue(r.laps().stream().noneMatch(SwimCorrection.Lap::recounted));
        assertEquals(500, r.cumulative()[19], 1e-9);
    }

    @Test
    void phantomTurnsAreRecountedFromTheStrokes() throws Exception {
        // Four real lengths recorded as eight halves: half the time and half the strokes each.
        SwimCorrection.Result r = SwimCorrection.update(swim("2026-11-06", lengths(16, 30, 15), lengths(8, 15, 7.5))).orElseThrow();
        assertEquals(24, r.garminLengths());
        assertEquals(20, r.lengths());
        assertEquals(500, r.distance());
        assertEquals(600, r.garminDistance());
        assertTrue(r.differs());
        assertFalse(r.laps().get(0).recounted());
        assertTrue(r.laps().get(1).recounted());
        assertEquals(4, r.laps().get(1).lengths());
        // The corrected distance grows length by length and ends at the corrected total.
        double[] c = r.cumulative();
        assertEquals(24, c.length);
        assertEquals(400, c[15], 1e-9);
        assertEquals(500, c[23], 1e-9);
        for (int i = 1; i < c.length; i++) assertTrue(c[i] >= c[i - 1]);
    }

    @Test
    void moreStrokesAtANormalPaceIsNoError() throws Exception {
        // A tired lap: 20 strokes per length instead of 15, but every length takes a normal time.
        SwimCorrection.Result r = SwimCorrection.update(swim("2026-11-07", lengths(16, 30, 15), lengths(8, 32, 20))).orElseThrow();
        assertFalse(r.laps().get(1).recounted());
        assertEquals(24, r.lengths());
    }

    @Test
    void restsAndKickingLengthsKeepTheirCount() throws Exception {
        List<FitMessage> m = new ArrayList<>();
        m.add(Fits.poolSession(25));
        for (int i = 0; i < 20; i++) m.add(Fits.length(true, 30, 15));
        m.add(Fits.length(false, 60, 0));           // a rest: no distance
        m.add(Fits.length(true, 40, 0));            // kicking: no strokes, cannot be checked
        m.add(Fits.lap(0, 22));
        Path month = Files.createDirectories(root.resolve("2026/11"));
        Activity a = Fits.activity("lap_swimming", Fits.file(m), month.resolve("2026-11-08_42_Zwemmen.fit"));
        SwimCorrection.Result r = SwimCorrection.update(a).orElseThrow();
        assertEquals(21, r.lengths());
        assertEquals(525, r.distance());
    }

    @Test
    void aMessySwimTakesTheLengthTimeOfNearbyConsistentSwims() throws Exception {
        writeSelf("2026-10-01", 15, 30, 0.1, 40);
        SwimCorrection.Result r = SwimCorrection.update(swim("2026-11-06", lengths(16, 30, 15), lengths(8, 15, 7.5))).orElseThrow();
        assertFalse(r.self().trusted(), "half the length times are split: too much spread");
        assertTrue(r.referenceSource().contains("nearby"), r.referenceSource());
        assertEquals(List.of(LocalDate.of(2026, 10, 1)), r.referenceSwims());
        assertEquals(500, r.distance());
    }

    @Test
    void nothingIsRecountedWhenTooFewLengthsLookReal() throws Exception {
        // The nearby swims say a length takes 30 s, but only 4 of this swim's lengths do.
        writeSelf("2026-10-01", 15, 30, 0.1, 40);
        SwimCorrection.Result r = SwimCorrection.update(swim("2026-11-06", lengths(4, 30, 15), lengths(12, 15, 7.5))).orElseThrow();
        assertTrue(r.referenceSource().startsWith("none"), r.referenceSource());
        assertEquals(16, r.lengths());
        assertFalse(r.differs());
    }

    @Test
    void referencesOverAYearAwayAreNotUsed() throws Exception {
        writeSelf("2025-01-01", 15, 30, 0.1, 40);
        SwimCorrection.Result r = SwimCorrection.update(swim("2026-11-06", lengths(16, 30, 15), lengths(8, 15, 7.5))).orElseThrow();
        assertEquals("this swim", r.referenceSource());
        assertTrue(r.referenceSwims().isEmpty());
    }

    @Test
    void writesItsFileAndKeepsTheOverrides() throws Exception {
        Activity a = swim("2026-11-06", lengths(16, 30, 15), lengths(8, 15, 7.5));
        Path file = SwimCorrection.pathFor(a);
        assertEquals(root.resolve("2026/11/corrected/2026-11-06_42_Zwemmen.json"), file);

        SwimCorrection.update(a).orElseThrow();
        Map<?, ?> j = (Map<?, ?>) DescribeGarminFile.Json.parse(Files.readString(file));
        assertEquals("strokes-per-length", j.get("method"));
        assertEquals(500.0, ((Number) ((Map<?, ?>) j.get("corrected")).get("distance")).doubleValue());
        assertEquals(600.0, ((Number) ((Map<?, ?>) j.get("garmin")).get("distance")).doubleValue());

        // The user knows it was 550 m: that wins, and survives the file being written again.
        Files.writeString(file, Files.readString(file).replace("\"distance\": null", "\"distance\": 550"));
        SwimCorrection.Result r = SwimCorrection.update(a).orElseThrow();
        assertEquals(550, r.distance());
        assertEquals("manual", r.method());
        assertTrue(Files.readString(file).contains("\"distance\": 550}"));
    }

    @Test
    void aStrokesPerLengthOverrideIsTheReference() throws Exception {
        Activity a = swim("2026-11-06", lengths(16, 30, 15), lengths(8, 15, 7.5));
        Path file = SwimCorrection.pathFor(a);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{\"overrides\": {\"strokesPerLength\": 12, \"distance\": null}}");
        SwimCorrection.Result r = SwimCorrection.update(a).orElseThrow();
        assertTrue(r.customReference());
        assertEquals("override", r.referenceSource());
        assertEquals(12, r.strokesPerLength());
        // 60 strokes at 12 a length: 5 lengths in lap 2. Lap 1 (15 a length, 25% off) has normal times and stands.
        assertEquals(5, r.laps().get(1).lengths());
        assertFalse(r.laps().get(0).recounted());
    }

    @Test
    void noCorrectionWithoutLengths() throws Exception {
        Path month = Files.createDirectories(root.resolve("2026/11"));
        Activity a = Fits.activity("lap_swimming", Fits.file(List.of(Fits.poolSession(25))), month.resolve("2026-11-09_42_Zwemmen.fit"));
        assertEquals(Optional.empty(), SwimCorrection.update(a));
        a.fit = null;
        assertEquals(Optional.empty(), SwimCorrection.update(a));
    }

    @Test
    void cumulativeOfAnUncorrectedSwimIsOnePoolLengthPerActiveLength() throws Exception {
        SwimCorrection.Result r = SwimCorrection.update(swim("2026-11-05", lengths(4, 30, 15))).orElseThrow();
        assertArrayEquals(new double[]{25, 50, 75, 100}, r.cumulative(), 1e-9);
    }

    private void writeSelf(String date, double spl, double secs, double spread, int lengths) throws Exception {
        Path dir = Files.createDirectories(root.resolve(date.substring(0, 4)).resolve(date.substring(5, 7)).resolve(SwimCorrection.DIR));
        Files.writeString(dir.resolve(date + "_7_Zwemmen.json"), """
                {"poolLength": 25, "self": {"strokesPerLength": %s, "secondsPerLength": %s, "spread": %s, "lengths": %d, "consistent": true}}
                """.formatted(spl, secs, spread, lengths));
    }
}
