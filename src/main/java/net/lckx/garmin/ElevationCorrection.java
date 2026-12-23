package net.lckx.garmin;

import static net.lckx.garmin.Util.at;
import static net.lckx.garmin.Util.num;
import static net.lckx.garmin.Util.str;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Metres climbed where Garmin's number cannot be right, estimated at report time so the Garmin data is never changed.
 * <p>
 * Two sources of nonsense:
 * <ul>
 *   <li>watches without a barometer ({@link #GPS_ALTITUDE_DEVICES}) take the altitude from GPS, and on some runs the noise
 *       adds up to more than 100 m per km in the Hallerbos (2012: 2 724 m for 22 km), where the same watch usually
 *       records the same 10 m per km as the newer ones;</li>
 *   <li>obstacle races: water, mud and crawling upset the barometer (2 045 m in 1.9 km at Geraardsbergen).</li>
 * </ul>
 * Such an activity is replaced by its distance times what is usually climbed per km: at the same place (a word of
 * its name, such as "hallerbos" or "leeuwerik", shared by at least {@link #MIN_REFERENCE} trusted activities of the
 * same sport group) or else in that sport group. Everything else keeps Garmin's number: mountain hikes and Alpine
 * rides with 40 to 60 m per km are real.
 */
final class ElevationCorrection {
    /** Garmin device types that measure altitude by GPS only (the Forerunner of 2011–2014). */
    static final Set<Integer> GPS_ALTITUDE_DEVICES = Set.of(5376);
    /** Metres per km above which a GPS-altitude recording, an obstacle race or anything at all is not believed. */
    static final double MAX_GPS = 25, MAX_OBSTACLE = 30, MAX_ANY = 250;
    static final int MIN_REFERENCE = 5;
    /** Words of activity names that say nothing about the place. */
    private static final Set<String> NOT_A_PLACE = Set.of("hardlopen", "running", "wandelen", "walking", "fietsen", "cycling",
            "hiken", "hiking", "trail", "workout", "peter", "pieters", "wegwielrennen", "mountainbiken", "zwemmen", "basis",
            "herstel", "drempel", "tempo", "sprint", "training", "ochtend", "avond", "middag");

    private ElevationCorrection() {}

    /** The overview entries the references were built from: the collection and a stamp of the entries in it. */
    private static Object seen;
    private static long seenStamp;
    private static Map<String, Double> byGroup = Map.of(), byPlace = Map.of();

    /** Garmin's metres climbed, or the estimate where Garmin's cannot be right. */
    static double gainOf(Object activity) {
        Double up = num(at(activity, "elevationGain"));
        if (up == null) return 0;
        return suspect(activity) ? estimate(activity) : up;
    }

    /**
     * Metres really climbed, for totals and records: {@link #gainOf}, but nothing for swims and for indoor or virtual
     * activities (a Zwift or Tacx climb of the Galibier is not climbing).
     */
    static double climbed(Object activity) {
        return indoor(str(at(activity, "sport"))) ? 0 : gainOf(activity);
    }

    /** Sports whose metres climbed are not real: swims, indoor, treadmill and virtual activities. */
    static boolean indoor(String sport) {
        return sport.contains("indoor") || sport.contains("virtual") || sport.contains("treadmill")
                || DescribeGarminFile.Overview.sportGroup(sport).equals("swimming");
    }

    /** Whether Garmin's number was replaced by an estimate. */
    static boolean corrected(Object activity) {
        return suspect(activity);
    }

    static boolean suspect(Object activity) {
        Double up = num(at(activity, "elevationGain")), d = DescribeGarminFile.Overview.distanceOf(activity);
        if (up == null || up <= 0 || d == null || d < 500) return false;
        double perKm = up / d * 1000;
        if (perKm > MAX_ANY) return true;
        Double device = num(at(activity, "device"));
        if (device != null && GPS_ALTITUDE_DEVICES.contains(device.intValue()) && perKm > MAX_GPS) return true;
        return str(at(activity, "sport")).equals("obstacle_run") && perKm > MAX_OBSTACLE;
    }

    private static double estimate(Object activity) {
        references();
        String group = DescribeGarminFile.Overview.sportGroup(str(at(activity, "sport")));
        Double perKm = null;
        for (String w : words(str(at(activity, "name")))) {
            Double p = byPlace.get(group + " " + w);
            if (p != null) { perKm = p; break; }
        }
        if (perKm == null) perKm = byGroup.getOrDefault(group, 8.0);
        return Math.round(DescribeGarminFile.Overview.distanceOf(activity) / 1000 * perKm);
    }

    /** The place words of a name, the best-known place first. */
    private static List<String> words(String name) {
        List<String> w = rawWords(name);
        // The word with the most trusted activities first, so estimate() takes it.
        w.sort((a, b) -> Integer.compare(COUNTS.getOrDefault(b, 0), COUNTS.getOrDefault(a, 0)));
        return w;
    }

    private static Map<String, Integer> COUNTS = new HashMap<>();

    /** Medians of metres per km over trusted activities of 3 km or more, per sport group and per group and place word. */
    private static void references() {
        Collection<DescribeGarminFile.Overview.Entry> entries;
        try {
            entries = DescribeGarminFile.Overview.entries();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        // The collection stays the same object when the overview updates a day, so compare the entries too
        // (an updated day is a new Entry). Only suspect activities get here, so this is cheap enough.
        long stamp = entries.size();
        for (var e : entries) stamp = stamp * 31 + System.identityHashCode(e);
        if (entries == seen && stamp == seenStamp) return;
        Map<String, List<Double>> g = new HashMap<>(), p = new HashMap<>();
        for (var e : entries)
            for (Object o : DescribeGarminFile.Overview.shown(e.summary())) {
                Double up = num(at(o, "elevationGain")), d = DescribeGarminFile.Overview.distanceOf(o);
                if (up == null || up <= 0 || d == null || d < 3000 || suspect(o)) continue;
                String group = DescribeGarminFile.Overview.sportGroup(str(at(o, "sport")));
                double perKm = up / d * 1000;
                g.computeIfAbsent(group, k -> new ArrayList<>()).add(perKm);
                for (String w : new TreeSet<>(rawWords(str(at(o, "name"))))) p.computeIfAbsent(group + " " + w, k -> new ArrayList<>()).add(perKm);
            }
        Map<String, Double> bg = new HashMap<>(), bp = new HashMap<>();
        Map<String, Integer> counts = new HashMap<>();
        g.forEach((k, v) -> { if (v.size() >= MIN_REFERENCE) bg.put(k, median(v)); });
        p.forEach((k, v) -> {
            if (v.size() < MIN_REFERENCE) return;
            bp.put(k, median(v));
            String w = k.substring(k.indexOf(' ') + 1);
            counts.merge(w, v.size(), Math::max);
        });
        byGroup = bg;
        byPlace = bp;
        COUNTS = counts;
        seen = entries;
        seenStamp = stamp;
    }

    private static List<String> rawWords(String name) {
        List<String> w = new ArrayList<>();
        for (String s : name.toLowerCase(Locale.ROOT).split("[^\\p{L}]+"))
            if (s.length() >= 5 && !NOT_A_PLACE.contains(s)) w.add(s);
        return w;
    }

    private static double median(List<Double> v) {
        List<Double> s = new ArrayList<>(v);
        Collections.sort(s);
        int n = s.size();
        return n % 2 == 1 ? s.get(n / 2) : (s.get(n / 2 - 1) + s.get(n / 2)) / 2;
    }
}
