package net.lckx.garmin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Activities that Garmin has as a run but that were clearly rides: the watch was left on "running" on the bike.
 * The reports, overview and heatmap count them as cycling; the downloaded files keep Garmin's type, and the day
 * report says what Garmin recorded and why it was changed.
 *
 * <p>Only runs of 5 km or more are looked at (short fast bits are GPS glitches, not rides). A run is a ride when
 * it is faster than {@value #RIDE_KMH} km/h on average, longer than {@value #LONG_KM} km and faster than
 * {@value #LONG_KMH} km/h, or longer than {@value #ULTRA_KM} km (beyond a marathon) and faster than
 * {@value #ULTRA_KMH} km/h. Marathons at 15–16 km/h stay runs.
 */
final class SportCorrection {
    static final String RIDE = "cycling";
    /** Override sport for an activity that must not count at all; the day report still shows it. */
    static final String EXCLUDED = "excluded";
    /** Keeps the sport (Garmin's, or the rules'), but the activity sets no record, best effort or segment time. */
    static final String NO_RECORD = "norecord";
    private static final double MIN_KM = 5, MAX_KMH = 80;
    private static final double RIDE_KMH = 18;
    private static final double LONG_KM = 30, LONG_KMH = 16;
    private static final double ULTRA_KM = 45, ULTRA_KMH = 9;

    /**
     * Per account folder: "garmin id TAB sport TAB note" lines for activities the rules cannot recognise; the sport
     * {@value #EXCLUDED} leaves the activity out of every count, {@value #NO_RECORD} only out of the records.
     */
    static final String OVERRIDES_FILE = "sport-overrides.tsv";

    private SportCorrection() {}

    private static Map<Long, String[]> overrides;
    private static long overridesStamp;

    /** Every account's hand-made list, read once: garmin ids are unique across accounts. */
    private static synchronized Map<Long, String[]> overrides() {
        if (overrides != null) return overrides;
        overrides = new HashMap<>();
        Path root = DescribeGarminFile.dataDir(DescribeGarminFile.MAIN_ACCOUNT).getParent();
        try (Stream<Path> dirs = Files.isDirectory(root) ? Files.list(root) : Stream.empty()) {
            for (Path d : (Iterable<Path>) dirs::iterator) {
                Path f = d.resolve(OVERRIDES_FILE);
                if (!Files.isRegularFile(f)) continue;
                overridesStamp = Math.max(overridesStamp, Files.getLastModifiedTime(f).toMillis());
                for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    String l = line.strip();
                    if (l.isEmpty() || l.startsWith("#")) continue;
                    String[] p = l.split("\t", 3);
                    try {
                        if (p.length >= 2) overrides.put(Long.parseLong(p[0].trim()), new String[]{p[1].trim(), p.length > 2 ? p[2].trim() : ""});
                    } catch (NumberFormatException e) {
                        System.err.println(f + ": not a garmin id: " + l);
                    }
                }
            }
        } catch (IOException e) {
            System.err.println("Could not read " + OVERRIDES_FILE + ": " + e.getMessage());
        }
        return overrides;
    }

    /**
     * Deletes a cache that stores corrected sports when a hand-made list changed after it was written, so the next
     * run reads everything again with the new sports.
     */
    static void dropIfStale(Path cacheFile) {
        overrides();
        try {
            if (Files.exists(cacheFile) && Files.getLastModifiedTime(cacheFile).toMillis() < overridesStamp) Files.delete(cacheFile);
        } catch (IOException ignored) {
            // the cache is only an optimisation
        }
    }

    /**
     * Days in this account folder with an activity in a hand-made list, whose day report is older than the lists (so it
     * still shows the old sport).
     */
    static java.util.SortedSet<java.time.LocalDate> staleDays(Path dir) {
        var out = new java.util.TreeSet<java.time.LocalDate>();
        java.util.regex.Pattern file = java.util.regex.Pattern.compile("(\\d{4})-(\\d{2})-(\\d{2})_(\\d+)_.*\\.json");
        Map<Long, String[]> o = overrides();
        if (o.isEmpty() || !Files.isDirectory(dir)) return out;
        try (Stream<Path> s = Files.walk(dir, 4)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                var m = file.matcher(p.getFileName().toString());
                if (!m.matches() || !o.containsKey(id(m.group(4)))) continue;
                var day = java.time.LocalDate.parse(m.group(1) + "-" + m.group(2) + "-" + m.group(3));
                Path report = DescribeGarminFile.reportPath(day);
                if (!Files.exists(report) || Files.getLastModifiedTime(report).toMillis() < overridesStamp) out.add(day);
            }
        } catch (IOException e) {
            System.err.println("Could not look for reports to update: " + e.getMessage());
        }
        return out;
    }

    /**
     * The sport to count the activity as, with the hand-made list first; a multisport activity counts as its longest
     * part (see {@link Duplicates#multiSport}).
     */
    static String sport(long id, String garminSport, double metres, double seconds) {
        String[] o = overrides().get(id);
        if (o != null && !o[0].equals(NO_RECORD)) return o[0];
        if (MULTI.equals(garminSport)) {
            String[] m = Duplicates.multiSport(id);
            if (m != null) return m[0];
        }
        return sport(garminSport, metres, seconds);
    }

    static final String MULTI = "multi_sport";

    /**
     * True when the hand-made list keeps this activity out of the records, best efforts and segment times; also a
     * multisport activity counted as one sport, whose distance and times include the other parts.
     */
    static boolean noRecord(long id) {
        String[] o = overrides().get(id);
        if (o != null && !o[0].equals(NO_RECORD)) return false;
        return o != null || Duplicates.multiSport(id) != null;
    }

    /** Why it sets no record, for its day report; null when it may. */
    static String noRecordReason(long id) {
        String[] o = overrides().get(id);
        if (o != null && o[0].equals(NO_RECORD)) return "marked by hand in " + OVERRIDES_FILE + (o[1].isEmpty() ? "" : " (" + o[1] + ")");
        if (o == null && Duplicates.multiSport(id) != null) return "a multisport activity: its distance and time include the other parts";
        return null;
    }

    /** Why the sport differs from Garmin's (hand-made list or rules), or null when Garmin's sport stays. */
    static String reason(long id, String garminSport, double metres, double seconds) {
        String[] o = overrides().get(id);
        if (o != null && !o[0].equals(NO_RECORD)) return o[0].equals(garminSport) ? null
                : o[0].equals(EXCLUDED) ? "left out by hand in " + OVERRIDES_FILE + (o[1].isEmpty() ? "" : " (" + o[1] + ")")
                : "marked as " + o[0].replace('_', ' ') + " by hand in " + OVERRIDES_FILE + (o[1].isEmpty() ? "" : " (" + o[1] + ")");
        if (MULTI.equals(garminSport)) {
            String[] m = Duplicates.multiSport(id);
            if (m != null) return "a multisport activity counted as its longest part, " + m[0].replace('_', ' ') + " (" + m[1] + " of " + m[2] + " km)";
        }
        return reason(garminSport, metres, seconds);
    }

    static long id(String s) {
        try {
            return Long.parseLong(s);
        } catch (Exception e) {
            return 0;
        }
    }

    /** The sport to count the activity as: Garmin's, or {@link #RIDE} for a run that was a ride. */
    static String sport(String garminSport, double metres, double seconds) {
        return reason(garminSport, metres, seconds) == null ? garminSport : RIDE;
    }

    /** Why the activity counts as a ride, or null when Garmin's sport stays. */
    static String reason(String garminSport, double metres, double seconds) {
        if (garminSport == null || !garminSport.contains("run") || seconds <= 0) return null;
        double km = metres / 1000, kmh = km / (seconds / 3600);
        // Under 5 km is a GPS glitch rather than a ride; over 80 km/h is a typing error in a manual entry.
        if (km < MIN_KM || kmh > MAX_KMH) return null;
        String speed = String.format(Locale.ROOT, "%.1f km in %s at %.1f km/h", km, DescribeGarminFile.fmtDur(seconds), kmh);
        if (kmh > RIDE_KMH) return speed + ", faster than anyone runs (over " + (int) RIDE_KMH + " km/h)";
        if (km > ULTRA_KM && kmh > ULTRA_KMH) return speed + ": longer than " + (int) ULTRA_KM + " km at over " + (int) ULTRA_KMH + " km/h";
        if (km > LONG_KM && kmh > LONG_KMH) return speed + ": longer than " + (int) LONG_KM + " km at over " + (int) LONG_KMH + " km/h";
        return null;
    }
}
