package net.lckx.garmin;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class BestEffortsTest {

    /** Points every 10 s; the metres covered in each step. */
    private static double[][] track(double... steps) {
        double[] t = new double[steps.length + 1], c = new double[steps.length + 1];
        for (int i = 0; i < steps.length; i++) {
            t[i + 1] = t[i] + 10;
            c[i + 1] = c[i] + steps[i];
        }
        return new double[][]{t, c};
    }

    @Test
    void fastestWindow_findsTheQuickestStretchAndWhereItStarts() {
        // 30 m per 10 s, then 50 m per 10 s for 100 m, then 30 m per 10 s again.
        double[][] tr = track(30, 30, 30, 50, 50, 30, 30, 30);
        double[] best = BestEfforts.fastestWindow(tr[0], tr[1], 100, 0.1);
        assertNotNull(best);
        assertEquals(20, best[0], 1e-9);     // 100 m in 20 s
        assertEquals(90, best[1], 1e-9);     // starting 90 m in
    }

    @Test
    void fastestWindow_interpolatesTheStartBetweenPoints() {
        // Even 10 m/s: any 25 m takes 2.5 s, also when it starts between two points.
        double[][] tr = track(100, 100, 100);
        double[] best = BestEfforts.fastestWindow(tr[0], tr[1], 250, 0.05);
        assertNotNull(best);
        assertEquals(25, best[0], 1e-9);
    }

    @Test
    void fastestWindow_nullWhenTheActivityIsShorterThanTheDistance() {
        double[][] tr = track(30, 30);
        assertNull(BestEfforts.fastestWindow(tr[0], tr[1], 100, 0.1));
        assertNull(BestEfforts.fastestWindow(new double[]{0}, new double[]{0}, 1, 0.1));
    }

    @Test
    void fastestWindow_skipsWindowsQuickerThanAllowed() {
        // A 100 m GPS jump in 10 s (10 m/s) is skipped at a limit of 0.2 s/m; the honest 100 m in 40 s is kept.
        double[][] tr = track(25, 25, 25, 25, 100, 25, 25, 25, 25);
        double[] best = BestEfforts.fastestWindow(tr[0], tr[1], 100, 0.2);
        assertNotNull(best);
        assertTrue(best[0] >= 20, "no window under the limit: " + best[0]);
    }

    @Test
    void fastestWindow_rejectFasterDropsTheWholeDistance() {
        // A walk with a jogged 100 m (20 s, under 6:00/km = 0.36 s/m × 100 m = 36 s) has no walking best at all.
        double[][] tr = track(14, 14, 14, 50, 50, 14, 14, 14, 14, 14, 14, 14);
        assertNotNull(BestEfforts.fastestWindow(tr[0], tr[1], 100, 0.36, false));
        assertNull(BestEfforts.fastestWindow(tr[0], tr[1], 100, 0.36, true));
    }

    @Test
    void fastestWindow_nullWhenSlowerThanSixTimesTheLimit() {
        // 100 m in 100 s with a limit of 0.1 s/m: 10 times the limit, a watch left running.
        double[][] tr = track(10, 10, 10, 10, 10, 10, 10, 10, 10, 10, 10);
        assertNull(BestEfforts.fastestWindow(tr[0], tr[1], 100, 0.1));
    }

    @Test
    void hasBest_keepsAWalkWithOnlyItsLongerDistances() {
        assertTrue(BestEfforts.hasBest(new double[]{Double.NaN, 2400, Double.NaN, Double.NaN}));
        assertTrue(!BestEfforts.hasBest(new double[]{Double.NaN, Double.NaN}));
        assertTrue(!BestEfforts.hasBest(new double[0]));
    }

    @Test
    void cumulative_ignoresBackwardStepsAndJumps() {
        double[] t = {0, 1, 2, 3, 4};
        double[] d = {0, 3, 2, 102, 105};      // back 1 m, then 100 m in 1 s
        double[] c = BestEfforts.cumulative(t, d, null, 12, 1000);
        assertArrayEquals(new double[]{0, 3, 3, 3, 6}, c, 1e-9);
    }

    @Test
    void cumulative_dropsASustainedTooFastStretchAndItsSurroundings() {
        // 3 m/s on foot, 60 s at 15 m/s (in a car), then on foot again: the car part adds nothing.
        int n = 301;
        double[] t = new double[n], d = new double[n];
        for (int i = 1; i < n; i++) {
            t[i] = i;
            d[i] = d[i - 1] + (i > 120 && i <= 180 ? 15 : 3);
        }
        double[] c = BestEfforts.cumulative(t, d, null, 30, 7);
        double total = c[n - 1];
        assertTrue(total < 300 * 3, "car stretch must not count: " + total);
        assertTrue(total > 100 * 3, "the walking either side still counts: " + total);
    }

    @Test
    void cumulative_keepsAnOrdinaryRun() {
        double[] t = new double[100], d = new double[100];
        for (int i = 1; i < 100; i++) {
            t[i] = i;
            d[i] = i * 3.5;
        }
        double[] cad = new double[100];
        java.util.Arrays.fill(cad, 85);       // 170 steps per minute, about 1.2 m a step
        assertEquals(99 * 3.5, BestEfforts.cumulative(t, d, cad, 12, 7)[99], 1e-9);
    }

    @Test
    void isoSeconds_parsesFractionsAndRejectsGarbage() {
        byte[] a = "2016-05-10T17:03:10.000Z".getBytes(StandardCharsets.US_ASCII);
        byte[] b = "2016-05-10T17:03:12.500Z".getBytes(StandardCharsets.US_ASCII);
        assertEquals(2.5, BestEfforts.isoSeconds(b, 0) - BestEfforts.isoSeconds(a, 0), 1e-9);
        byte[] midnight = "2016-05-11T00:00:00Z".getBytes(StandardCharsets.US_ASCII);
        byte[] before = "2016-05-10T23:59:59Z".getBytes(StandardCharsets.US_ASCII);
        assertEquals(1, BestEfforts.isoSeconds(midnight, 0) - BestEfforts.isoSeconds(before, 0), 1e-9);
        assertTrue(Double.isNaN(BestEfforts.isoSeconds("2016-05-10 17:03".getBytes(StandardCharsets.US_ASCII), 0)));
        assertTrue(Double.isNaN(BestEfforts.isoSeconds("2016-xx-10T17:03:10Z".getBytes(StandardCharsets.US_ASCII), 0)));
    }

    @Test
    void tcx_readsTimeDistanceAndCadence() {
        String xml = """
                <Trackpoint><Time>2020-01-01T10:00:00Z</Time><DistanceMeters>0</DistanceMeters>
                  <Extensions><RunCadence>80</RunCadence></Extensions></Trackpoint>
                <Trackpoint><Time>2020-01-01T10:00:05Z</Time></Trackpoint>
                <Trackpoint><Time>2020-01-01T10:00:10Z</Time><DistanceMeters>31.5</DistanceMeters></Trackpoint>
                """;
        double[][] r = BestEfforts.tcx(xml.getBytes(StandardCharsets.US_ASCII));
        assertNotNull(r);
        assertArrayEquals(new double[]{0, 10}, r[0], 1e-9);
        assertArrayEquals(new double[]{0, 31.5}, r[1], 1e-9);
        assertEquals(80, r[2][0], 1e-9);
        assertTrue(Double.isNaN(r[2][1]));
    }

    @Test
    void gpx_measuresPointToPoint() {
        // 0.001° of latitude is about 111 m.
        String xml = """
                <trkpt lat="50.000" lon="4.0"><time>2020-01-01T10:00:00Z</time></trkpt>
                <trkpt lat="50.001" lon="4.0"><ele>10</ele><time>2020-01-01T10:00:30Z</time></trkpt>
                <trkpt lat="50.002" lon="4.0"></trkpt>
                """;
        double[][] r = BestEfforts.gpx(xml);
        assertNotNull(r);
        assertArrayEquals(new double[]{0, 30}, r[0], 1e-9);
        assertEquals(111.2, r[1][1], 0.2);
    }
}
