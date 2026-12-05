package net.lckx.garmin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static net.lckx.garmin.Util.*;

/**
 * The same outing recorded twice, e.g. on the watch and on the bike computer: two activities of the same sport group
 * that overlap for at least half of the shorter one, or two of different sports that overlap for {@value #CROSS_OVERLAP}
 * of it and cover about the same distance (within {@value #CROSS_DISTANCE}): the bike computer left on "ride" during a
 * hike or a kayak trip. Only one counts, on every page: the longer one, else the faster one (see {@link #better}). The
 * other stays in its day report with a note.
 *
 * <p>Other activities of different sports that overlap (a walk during a ride, the parts of a triathlon) both count. The
 * downloaded and imported files (Garmin and Strava folders) are only read; a cache keeps what is needed from them.
 */
final class Duplicates {
    private static final String CACHE_FILE = "duplicates-cache.tsv";
    private static final String CACHE_VERSION = "d2";
    static final double CROSS_OVERLAP = .8, CROSS_DISTANCE = .15;
    /** A "ride" slower than this (km/h) is a walk, a hike or a paddle with the bike computer on. */
    private static final double WALKING_RIDE_KMH = 8;
    private static final Pattern JSON = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})_(\\d+)_.*\\.(json|tcx)");

    private Duplicates() {}

    /** What the rule needs from one activity file. */
    private record Rec(long mtime, long id, long start, double secs, String type, double metres, boolean hr, boolean gps,
                       boolean strava) {
        long end() {
            return start + Math.round(secs);
        }
    }

    private static String forDir;
    /** Per activity id the file name (without extension) of its newest download: a renamed activity is downloaded again. */
    private static Map<Long, String> newest = Map.of();
    /** Duplicate id → the id of the recording that counts. */
    private static Map<Long, Long> dropped = Map.of();
    /** Multisport activity id → [the sport of its longest part (by time), that part's km, the whole's km]. */
    private static Map<Long, String[]> multi = Map.of();
    private static boolean working;

    /**
     * A multisport activity (e.g. a short run, then the bike commute) as Garmin has it when its parts were not
     * downloaded separately: [the sport of its longest part, from the FIT sessions; that part's km; the whole's km],
     * or null. {@link SportCorrection} counts it as that sport.
     */
    static String[] multiSport(long id) {
        if (!working) dropped();
        return multi.get(id);
    }

    /** The recording that counts instead of this one, or null when this one counts. */
    static Long keptFor(long id) {
        return dropped().get(id);
    }

    static boolean isDuplicate(long id) {
        return dropped().containsKey(id);
    }

    static boolean isDuplicate(String id) {
        return isDuplicate(SportCorrection.id(id));
    }

    /**
     * True for an older download of an activity that has a newer one under another name (it was renamed in Garmin
     * Connect, e.g. "Zwemmen…" and later "Koksijde Zwemmen…"). Those files are left alone, but nothing counts them.
     */
    static boolean isOldCopy(String fileName) {
        Matcher m = ANY.matcher(fileName);
        if (!m.matches()) return false;
        dropped();
        String keep = newest.get(Long.parseLong(m.group(2)));
        return keep != null && !keep.equals(m.group(1) + "_" + m.group(2) + "_" + m.group(3));
    }

    private static final Pattern ANY = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})_(\\d+)_(.*)\\.(json|gpx|fit|tcx)");

    /** For the current account; worked out once per run. */
    static synchronized Map<Long, Long> dropped() {
        Path dir = DescribeGarminFile.dataDir(DescribeGarminFile.account());
        if (dir.toString().equals(forDir) || working) return dropped;
        working = true;
        try {
            List<Rec> recs = read(dir);
            multi = multiSports(dir);
            // One record per activity id: its newest download (by the JSON's time; ties by name).
            Map<Long, Rec> byId = new HashMap<>();
            Map<Long, String> names = new HashMap<>();
            for (var e : lastRead.entrySet()) {
                Rec r = e.getValue(), o = byId.get(r.id);
                String base = e.getKey().substring(e.getKey().lastIndexOf('/') + 1).replaceFirst("\\.(json|tcx)$", "");
                if (o == null || r.mtime > o.mtime || (r.mtime == o.mtime && base.compareTo(names.get(r.id)) > 0)) {
                    byId.put(r.id, r);
                    names.put(r.id, base);
                }
            }
            newest = names;
            dropped = find(new ArrayList<>(byId.values()));
        } catch (IOException e) {
            System.err.println("Duplicates: could not read " + dir + ": " + e.getMessage());
            dropped = Map.of();
        } finally {
            working = false;
        }
        forDir = dir.toString();
        return dropped;
    }

    /** FIT sport (and sub sport) → Garmin's type. */
    private static String fitSport(Double sport, Double sub) {
        if (sport == null) return null;
        return switch (sport.intValue()) {
            case 1 -> "running";
            case 2 -> "cycling";
            case 5 -> sub != null && sub.intValue() == 18 ? "open_water_swimming" : "lap_swimming";
            case 11 -> "walking";
            default -> null;
        };
    }

    private static Map<Long, String[]> multiSports(Path dir) {
        Map<Long, String[]> out = new HashMap<>();
        for (var e : lastRead.entrySet()) {
            Rec r = e.getValue();
            if (!r.type.equals("multi_sport") || out.containsKey(r.id)) continue;
            Path fit = dir.resolve(e.getKey().replaceFirst("\\.json$", ".fit"));
            if (!Files.isRegularFile(fit)) continue;
            try {
                var f = DescribeGarminFile.FitFile.parse(Files.readAllBytes(fit));
                String best = null;
                double bestT = -1, bestM = 0;
                for (var m : f.messages(18)) {
                    Double t = m.scaled(7), d = m.scaled(9);
                    String sp = fitSport(m.num(5), m.num(6));
                    if (sp != null && t != null && t > bestT) {
                        best = sp;
                        bestT = t;
                        bestM = d == null ? 0 : d;
                    }
                }
                if (best != null) out.put(r.id, new String[]{best, String.format(java.util.Locale.ROOT, "%.1f", bestM / 1000),
                        String.format(java.util.Locale.ROOT, "%.1f", r.metres / 1000)});
            } catch (Exception ex) {
                // not readable: it stays a multisport activity
            }
        }
        return out;
    }

    private static Map<Long, Long> find(List<Rec> recs) {
        List<Rec> acts = new ArrayList<>();
        Map<Rec, String> group = new HashMap<>();
        for (Rec r : recs) {
            if (r.secs <= 0 || r.start <= 0) continue;
            String sport = SportCorrection.sport(r.id, r.type, r.metres, r.secs);
            if (DescribeGarminFile.Overview.HIDDEN_SPORTS.contains(sport)) continue;
            group.put(r, DescribeGarminFile.Overview.sportGroup(sport));
            acts.add(r);
        }
        acts.sort(Comparator.comparingLong(Rec::start).thenComparingLong(Rec::id));
        Map<Long, Long> out = new HashMap<>();
        List<Rec> open = new ArrayList<>(); // the counted activities still running at this start
        for (Rec r : acts) {
            open.removeIf(o -> o.end() <= r.start);
            Rec twin = null;
            for (Rec o : open) {
                long overlap = Math.min(o.end(), r.end()) - Math.max(o.start, r.start);
                if (group.get(o).equals(group.get(r)) ? overlap >= .5 * Math.min(o.secs, r.secs) : sameOuting(o, r, overlap)) {
                    twin = o;
                    break;
                }
            }
            if (twin != null && twin.id == r.id) continue; // the same activity, not a second recording
            if (twin == null) {
                open.add(r);
            } else if (better(r, twin)) {
                long was = twin.id;
                out.replaceAll((k, v) -> v == was ? r.id : v);
                out.put(was, r.id);
                open.remove(twin);
                open.add(r);
            } else {
                out.put(r.id, twin.id);
            }
        }
        return out;
    }

    /** Two recordings of different sports of one outing: nearly all the time together, and about as far. */
    private static boolean sameOuting(Rec a, Rec b, long overlap) {
        if (overlap < CROSS_OVERLAP * Math.min(a.secs, b.secs) || a.metres <= 0 || b.metres <= 0) return false;
        return Math.abs(a.metres - b.metres) <= CROSS_DISTANCE * Math.max(a.metres, b.metres);
    }

    private static boolean walkingRide(Rec r) {
        String s = SportCorrection.sport(r.id, r.type, r.metres, r.secs);
        return "cycling".equals(DescribeGarminFile.Overview.sportGroup(s)) && r.metres / 1000 / (r.secs / 3600) < WALKING_RIDE_KMH;
    }

    /**
     * Which recording counts: never a "ride" at walking speed against another sport; then the longer one (over 5%
     * further), then the faster one (over a minute quicker); then heart rate, GPS, Garmin before a Strava import.
     */
    private static boolean better(Rec a, Rec b) {
        boolean wa = walkingRide(a), wb = walkingRide(b);
        if (wa != wb) return wb;
        if (Math.abs(a.metres - b.metres) > .05 * Math.max(a.metres, b.metres)) return a.metres > b.metres;
        if (Math.abs(a.secs - b.secs) > 60) return a.secs < b.secs;
        if (a.hr != b.hr) return a.hr;
        if (a.gps != b.gps) return a.gps;
        if (a.strava != b.strava) return !a.strava;
        return a.id < b.id;
    }

    // ---- reading, with a cache of what the rule needs from each file

    private static Map<String, Rec> lastRead = Map.of();

    private static List<Rec> read(Path dir) throws IOException {
        Path cacheFile = dir.resolve(CACHE_FILE);
        Map<String, Rec> cache = readCache(cacheFile);
        TreeMap<String, Rec> now = new TreeMap<>();
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.walk(dir, 4)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                Matcher m = JSON.matcher(p.getFileName().toString());
                if (!m.matches()) continue;
                String key = dir.relativize(p).toString().replace('\\', '/');
                if (key.contains("/" + SwimCorrection.DIR + "/")) continue; // derived files, not activities
                // A TCX file only stands for an activity downloaded without its JSON summary (see DescribeGarminFile.tcxAsJson).
                boolean tcx = m.group(3).equals("tcx");
                if (tcx && Files.exists(p.resolveSibling(p.getFileName().toString().replaceFirst("\\.tcx$", ".json")))) continue;
                long mtime = Files.getLastModifiedTime(p).toMillis();
                Rec r = cache.get(key);
                if (r == null || r.mtime != mtime) r = tcx ? loadTcx(p, Long.parseLong(m.group(2)), mtime, key.startsWith(StravaImport.FOLDER + "/"))
                        : load(p, Long.parseLong(m.group(2)), mtime, key.startsWith(StravaImport.FOLDER + "/"));
                if (r != null) now.put(key, r);
            }
        }
        if (!now.equals(cache)) writeCache(cacheFile, now);
        lastRead = now;
        return new ArrayList<>(now.values());
    }

    private static Rec load(Path json, long id, long mtime, boolean strava) {
        try {
            Object j = DescribeGarminFile.Json.parse(Files.readString(json, StandardCharsets.UTF_8));
            String gmt = str(at(j, "summaryDTO", "startTimeGMT"));
            long start = gmt.length() >= 19 ? LocalDateTime.parse(gmt.substring(0, 19)).toEpochSecond(ZoneOffset.UTC) : 0;
            boolean gps = Files.exists(json.resolveSibling(json.getFileName().toString().replaceFirst("\\.json$", ".gpx")));
            return new Rec(mtime, id, start, numOr(at(j, "summaryDTO", "duration"), 0), str(at(j, "activityTypeDTO", "typeKey")),
                    numOr(at(j, "summaryDTO", "distance"), 0), num(at(j, "summaryDTO", "averageHR")) != null, gps, strava);
        } catch (Exception e) {
            return null;
        }
    }

    private static Rec loadTcx(Path tcx, long id, long mtime, boolean strava) {
        try {
            var j = DescribeGarminFile.tcxAsJson(DescribeGarminFile.Xml.load(tcx));
            if (j == null) return null;
            String gmt = str(at(j, "summaryDTO", "startTimeGMT"));
            long start = gmt.length() >= 19 ? LocalDateTime.parse(gmt.substring(0, 19)).toEpochSecond(ZoneOffset.UTC) : 0;
            boolean gps = Files.exists(tcx.resolveSibling(tcx.getFileName().toString().replaceFirst("\\.tcx$", ".gpx")));
            return new Rec(mtime, id, start, numOr(at(j, "summaryDTO", "duration"), 0), str(at(j, "activityTypeDTO", "typeKey")),
                    numOr(at(j, "summaryDTO", "distance"), 0), num(at(j, "summaryDTO", "averageHR")) != null, gps, strava);
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<String, Rec> readCache(Path f) {
        Map<String, Rec> m = new HashMap<>();
        try {
            if (!Files.exists(f)) return m;
            List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
            if (lines.isEmpty() || !lines.getFirst().equals(CACHE_VERSION)) return m;
            for (String l : lines.subList(1, lines.size())) {
                String[] p = l.split("\t", -1);
                if (p.length != 10) continue;
                m.put(p[0], new Rec(Long.parseLong(p[1]), Long.parseLong(p[2]), Long.parseLong(p[3]), Double.parseDouble(p[4]), p[5],
                        Double.parseDouble(p[6]), p[7].equals("1"), p[8].equals("1"), p[9].equals("1")));
            }
        } catch (Exception e) {
            m.clear(); // read everything again
        }
        return m;
    }

    private static void writeCache(Path f, Map<String, Rec> recs) {
        StringBuilder b = new StringBuilder(CACHE_VERSION).append('\n');
        recs.forEach((k, r) -> b.append(k).append('\t').append(r.mtime).append('\t').append(r.id).append('\t').append(r.start)
                .append('\t').append(r.secs).append('\t').append(r.type).append('\t').append(r.metres).append('\t')
                .append(r.hr ? 1 : 0).append('\t').append(r.gps ? 1 : 0).append('\t').append(r.strava ? 1 : 0).append('\n'));
        try {
            replace(f, b.toString());
        } catch (IOException e) {
            System.err.println("Duplicates: could not write " + f + ": " + e.getMessage());
        }
    }
}
