package net.lckx.garmin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static net.lckx.garmin.Util.at;
import static net.lckx.garmin.Util.num;
import static net.lckx.garmin.Util.numOr;

/**
 * Recordings the watch kept making after the activity ended: it lay still (at home, in the car park) for hours while
 * the timer ran, and GPS drift added kilometres. When the last {@value #MIN_TAIL_MIN} minutes or more of a long
 * activity are still, the activity is counted up to the moment the watch stopped moving; the downloaded files keep
 * Garmin's numbers.
 *
 * <p>"Still" means: from some point on, the track stays within {@value #STILL_RADIUS} m of where the watch lay at the
 * end (GPS drift may wander further for less than {@value #EXCURSION_MIN} minutes); without GPS, the distance grows by
 * less than 100 m; and that end averages at most {@value #MAX_TAIL_KMH} km/h along the track. Only activities of
 * {@value #MIN_HOURS} hours or more (start to stop) are looked at. The track comes from the GPX file, or the TCX distance
 * when there is no GPS.
 *
 * <p>{@link #read} applies it: the summary's distance, duration, elapsed and moving time and average speeds become the
 * part before the cut, and a {@code "stillTail"} entry keeps Garmin's numbers and the time of the cut.
 */
final class StillTail {
    static final double MIN_HOURS = 3;
    static final int MIN_TAIL_MIN = 30;
    /** How far from where the watch lay at the end it may drift, and for how long it may be further. */
    static final double STILL_RADIUS = 250;
    /** The still end's average speed along the track, at most. */
    static final double MAX_TAIL_KMH = 1.4;
    static final int EXCURSION_MIN = 5;
    private static final double NO_GPS_METRES = 100;
    private static final double MIN_TRACK_METRES = 500;
    private static final String CACHE_FILE = "still-tail-cache.tsv", CACHE_VERSION = "t4";

    private StillTail() {}

    /** Where to cut: seconds after the first track point, its time, and the share of the track's distance kept. */
    record Cut(Instant at, double keptSeconds, double keptShare, double keptMetres) {}

    /** The parsed activity JSON, with a still tail cut off when it has one. */
    static Map<String, Object> read(Path json) throws IOException {
        Object o = DescribeGarminFile.Json.parse(Files.readString(json, StandardCharsets.UTF_8));
        @SuppressWarnings("unchecked") Map<String, Object> j = o instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        if (j != null) apply(json, j);
        return j;
    }

    @SuppressWarnings("unchecked")
    static void apply(Path json, Map<String, Object> j) {
        if (!(at(j, "summaryDTO") instanceof Map<?, ?> sm) || j.containsKey("stillTail")) return;
        Map<String, Object> s = (Map<String, Object>) sm;
        double elapsed = numOr(s.get("elapsedDuration"), numOr(s.get("duration"), 0));
        if (elapsed < MIN_HOURS * 3600) return;
        Cut c = cut(json);
        if (c == null) return;
        double dist = numOr(s.get("distance"), 0), dur = numOr(s.get("duration"), elapsed), moving = numOr(s.get("movingDuration"), dur);
        double keptDist = c.keptMetres >= 0 ? Math.min(dist > 0 ? dist : c.keptMetres, c.keptMetres) : dist * c.keptShare;
        double keptDur = Math.min(dur, c.keptSeconds), keptMoving = Math.min(moving, keptDur);
        Map<String, Object> was = new LinkedHashMap<>();
        was.put("distance", dist);
        was.put("duration", dur);
        was.put("elapsedDuration", elapsed);
        was.put("movingDuration", moving);
        was.put("cutGMT", c.at.toString());
        j.put("stillTail", was);
        s.put("distance", keptDist);
        s.put("duration", keptDur);
        s.put("elapsedDuration", Math.min(elapsed, c.keptSeconds));
        s.put("movingDuration", keptMoving);
        s.put("averageSpeed", keptDur > 0 ? keptDist / keptDur : 0.0);
        if (s.containsKey("averageMovingSpeed")) s.put("averageMovingSpeed", keptMoving > 0 ? keptDist / keptMoving : 0.0);
    }

    /** The cut for this activity, from the cache or worked out from its track; null when it does not end still. */
    static Cut cut(Path json) {
        String key = json.getFileName().toString();
        long mtime;
        try {
            mtime = Files.getLastModifiedTime(json).toMillis();
        } catch (IOException e) {
            return null;
        }
        Path dir = accountDir(json);
        Map<String, String> cache = cache(dir);
        String hit;
        synchronized (CACHES) {
            hit = cache.get(key + "\t" + mtime);
        }
        if (hit != null) return decode(hit);
        Cut c = null;
        try {
            c = compute(json);
        } catch (Exception e) {
            System.err.println("StillTail: could not read the track of " + key + ": " + e.getMessage());
        }
        String v = encode(c);
        synchronized (CACHES) {
            cache.put(key + "\t" + mtime, v);
            try {
                Path f = dir.resolve(CACHE_FILE);
                if (!Files.exists(f)) Files.writeString(f, CACHE_VERSION + "\n");
                Files.writeString(f, key + "\t" + mtime + "\t" + v + "\n", StandardOpenOption.APPEND);
            } catch (IOException ignored) {
                // only an optimisation
            }
        }
        return c;
    }

    private static final Map<Path, Map<String, String>> CACHES = new HashMap<>();

    private static Map<String, String> cache(Path dir) {
        synchronized (CACHES) {
            return CACHES.computeIfAbsent(dir, d -> {
                Map<String, String> m = new HashMap<>();
                Path f = d.resolve(CACHE_FILE);
                try {
                    if (Files.exists(f)) {
                        List<String> rows = Files.readAllLines(f, StandardCharsets.UTF_8);
                        if (!rows.isEmpty() && rows.getFirst().equals(CACHE_VERSION)) {
                            for (String r : rows.subList(1, rows.size())) {
                                String[] p = r.split("\t");
                                if (p.length == 3) m.put(p[0] + "\t" + p[1], p[2]);
                            }
                        } else {
                            Files.delete(f);
                        }
                    }
                } catch (IOException ignored) {
                    // start over
                }
                return m;
            });
        }
    }

    /** The account folder (garmin, garmin-NAME) of a file in YEAR/MONTH. */
    private static Path accountDir(Path json) {
        Path p = json.toAbsolutePath().getParent();
        return p.getParent() != null && p.getParent().getParent() != null ? p.getParent().getParent() : p;
    }

    private static String encode(Cut c) {
        return c == null ? "-" : c.at.toEpochMilli() + "," + c.keptSeconds + "," + c.keptShare + "," + c.keptMetres;
    }

    private static Cut decode(String v) {
        if (v.equals("-")) return null;
        String[] p = v.split(",");
        return new Cut(Instant.ofEpochMilli(Long.parseLong(p[0])), Double.parseDouble(p[1]), Double.parseDouble(p[2]), Double.parseDouble(p[3]));
    }

    private static final Pattern TRKPT = Pattern.compile("<trkpt\\s+lat=\"([-0-9.eE]+)\"\\s+lon=\"([-0-9.eE]+)\"[^>]*>(.*?)</trkpt>", Pattern.DOTALL);
    private static final Pattern TIME = Pattern.compile("<time>([^<]+)</time>");
    private static final Pattern TCX_PT = Pattern.compile("<Trackpoint>(.*?)</Trackpoint>", Pattern.DOTALL);
    private static final Pattern TCX_TIME = Pattern.compile("<Time>([^<]+)</Time>"), TCX_DIST = Pattern.compile("<DistanceMeters>([^<]+)</DistanceMeters>");

    /** Times (epoch seconds) and the distance covered up to each point (metres). */
    private record Track(double[] t, double[] c, double[] x, double[] y, boolean gps) {}

    static Cut compute(Path json) throws IOException {
        String base = json.getFileName().toString().replaceFirst("\\.json$", "");
        Track tr = gpx(json.resolveSibling(base + ".gpx"));
        if (tr == null) tr = tcx(json.resolveSibling(base + ".tcx"));
        return tr == null ? null : cut(tr);
    }

    static Cut cut(Track tr) {
        double[] t = tr.t, c = tr.c;
        int n = t.length;
        double end = t[n - 1];
        // Without a distance there is no telling lying still from moving.
        if (c[n - 1] < MIN_TRACK_METRES) return null;
        int first = tr.gps ? stillSinceGps(tr) : stillSinceDistance(tr);
        // A track that is still from its very first point (a day in one spot) has nothing to keep: leave it whole.
        if (first <= 0 || end - t[first] < MIN_TAIL_MIN * 60) return null;
        // Drift adds up to about 1.3 km/h; slow walking about in a small area (a park, a museum) goes faster.
        if ((c[n - 1] - c[first]) / (end - t[first]) * 3.6 > MAX_TAIL_KMH) return null;
        double cutT = t[first], total = c[n - 1], kept = c[first];
        return new Cut(Instant.ofEpochMilli((long) (cutT * 1000)), cutT - t[0], total > 0 ? kept / total : 1, tr.gps ? -1 : kept);
    }

    /**
     * The first point of the still end: from there on the track stays within {@value #STILL_RADIUS} m of where the
     * watch lay at the end; GPS drift may wander further for less than {@value #EXCURSION_MIN} minutes at a time.
     */
    private static int stillSinceGps(Track tr) {
        double[] t = tr.t, x = tr.x, y = tr.y;
        int n = t.length;
        // Where it lay: the median of the last points.
        int k = Math.min(n, 30);
        double[] xs = new double[k], ys = new double[k];
        for (int i = 0; i < k; i++) {
            xs[i] = x[n - 1 - i];
            ys[i] = y[n - 1 - i];
        }
        java.util.Arrays.sort(xs);
        java.util.Arrays.sort(ys);
        double ax = xs[k / 2], ay = ys[k / 2];
        int firstInside = n - 1;
        double outSince = -1;
        for (int i = n - 1; i >= 0; i--) {
            boolean inside = Math.hypot(x[i] - ax, y[i] - ay) <= STILL_RADIUS;
            if (inside) {
                firstInside = i;
                outSince = -1;
            } else {
                if (outSince < 0) outSince = t[i];
                if (outSince - t[i] >= EXCURSION_MIN * 60) break;
            }
        }
        return firstInside;
    }

    /** Without GPS: the first point after which the distance hardly grows any more (a sensor does not drift). */
    private static int stillSinceDistance(Track tr) {
        double[] t = tr.t, c = tr.c;
        int n = t.length, first = n - 1;
        for (int i = n - 2; i >= 0; i--) {
            if (c[n - 1] - c[i] > NO_GPS_METRES) break;
            first = i;
        }
        return first;
    }

    /** The covered distance at a time, between the points around it. */
    private static double cAt(double[] t, double[] c, double time) {
        int lo = 0, hi = t.length - 1;
        if (time <= t[0]) return c[0];
        if (time >= t[hi]) return c[hi];
        while (hi - lo > 1) {
            int m = (lo + hi) >>> 1;
            if (t[m] <= time) lo = m;
            else hi = m;
        }
        double f = (time - t[lo]) / Math.max(1e-9, t[hi] - t[lo]);
        return c[lo] + (c[hi] - c[lo]) * f;
    }

    private static Track gpx(Path p) throws IOException {
        if (!Files.exists(p)) return null;
        String xml = Files.readString(p, StandardCharsets.UTF_8);
        List<double[]> pts = new ArrayList<>();
        Matcher m = TRKPT.matcher(xml);
        while (m.find()) {
            double lat = Double.parseDouble(m.group(1)), lon = Double.parseDouble(m.group(2));
            if (Math.abs(lat) < 1e-6 && Math.abs(lon) < 1e-6) continue;
            Matcher tm = TIME.matcher(m.group(3));
            if (!tm.find()) continue;
            pts.add(new double[]{Instant.parse(tm.group(1).trim()).toEpochMilli() / 1000.0, lat, lon});
        }
        if (pts.size() < 10) return null;
        double[] t = new double[pts.size()], c = new double[pts.size()], x = new double[t.length], y = new double[t.length];
        double lat0 = Math.toRadians(pts.getFirst()[1]);
        for (int i = 0; i < t.length; i++) {
            double[] q = pts.get(i);
            t[i] = q[0];
            c[i] = i == 0 ? 0 : c[i - 1] + metres(pts.get(i - 1), q);
            x[i] = q[2] * 111_320 * Math.cos(lat0);
            y[i] = q[1] * 110_540;
        }
        return new Track(t, c, x, y, true);
    }

    private static Track tcx(Path p) throws IOException {
        if (!Files.exists(p)) return null;
        String xml = Files.readString(p, StandardCharsets.UTF_8);
        List<double[]> pts = new ArrayList<>();
        Matcher m = TCX_PT.matcher(xml);
        while (m.find()) {
            Matcher tm = TCX_TIME.matcher(m.group(1)), dm = TCX_DIST.matcher(m.group(1));
            if (!tm.find() || !dm.find()) continue;
            pts.add(new double[]{Instant.parse(tm.group(1).trim()).toEpochMilli() / 1000.0, Double.parseDouble(dm.group(1))});
        }
        if (pts.size() < 10) return null;
        double[] t = new double[pts.size()], c = new double[pts.size()];
        for (int i = 0; i < t.length; i++) {
            t[i] = pts.get(i)[0];
            c[i] = Math.max(i == 0 ? 0 : c[i - 1], pts.get(i)[1]);
        }
        return new Track(t, c, null, null, false);
    }

    private static double metres(double[] a, double[] b) {
        double la1 = Math.toRadians(a[1]), la2 = Math.toRadians(b[1]), dla = la2 - la1, dlo = Math.toRadians(b[2] - a[2]);
        double h = Math.sin(dla / 2) * Math.sin(dla / 2) + Math.cos(la1) * Math.cos(la2) * Math.sin(dlo / 2) * Math.sin(dlo / 2);
        return 2 * 6_371_000 * Math.asin(Math.min(1, Math.sqrt(h)));
    }

    /** For the day report: "the watch kept recording 41 h 12 min after 17:05 while lying still". */
    static String describe(Map<?, ?> j, java.time.ZoneId zone) {
        if (!(j.get("stillTail") instanceof Map<?, ?> was)) return null;
        Double cutDist = num(at(j, "summaryDTO", "distance"));
        String cutAt = String.valueOf(was.get("cutGMT"));
        Instant i = Instant.parse(cutAt);
        Double el = num(was.get("elapsedDuration")), kept = num(at(j, "summaryDTO", "elapsedDuration"));
        String hm = java.time.format.DateTimeFormatter.ofPattern("HH:mm").format(i.atZone(zone));
        return String.format(Locale.ROOT, "%s|%s|%s|%s", hm, DescribeGarminFile.fmtDur(Math.max(0, numOr(el, 0) - numOr(kept, 0))),
                DescribeGarminFile.fmtDist(numOr(was.get("distance"), 0)), DescribeGarminFile.fmtDist(numOr(cutDist, 0)));
    }
}
