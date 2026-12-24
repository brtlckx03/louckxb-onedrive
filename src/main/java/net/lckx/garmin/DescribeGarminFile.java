package net.lckx.garmin;

import static net.lckx.garmin.Util.*;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.Console;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Scanner;

import static net.lckx.util.JsonHelpers.jsonEscape;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Builds a readable HTML report of everything known about one day from the files written by
 * {@link DownloadGarminFiles}: every activity (.fit, .tcx, .gpx, .json) plus the daily wellness
 * snapshot. Each section says which file the data came from.
 *
 * <p>Usage: {@code DescribeGarminFile [FROM [UNTIL]] [--since D] [--until D] [--out report.html] [--open]}.
 * Without dates it asks for a from/until date, defaulting to the latest day that has an activity. Every day in
 * the range that has files gets a report next to its data in {@code src/main/resources/garmin/<yyyy>/<mm>/<date>-report.html};
 * the overview {@code src/main/resources/garmin/index.html} is rebuilt once at the end.
 *
 * User: louckxb, Date: 06/10/2026.
 */
public class DescribeGarminFile {

    /**
     * The Garmin account whose data is in {@code src/main/resources/garmin}; any other account gets its own folder next to
     * it ({@code garmin-<name>}), with its own reports and overview. Chosen with {@code --account <name>}.
     */
    static final String MAIN_ACCOUNT = "bart";
    private static final Path RESOURCES = Path.of("src/main/resources");
    private static String account = MAIN_ACCOUNT;
    private static Path DATA_DIR = dataDir(MAIN_ACCOUNT);

    static Path dataDir(String name) {
        return RESOURCES.resolve(name.equals(MAIN_ACCOUNT) ? "garmin" : "garmin-" + name);
    }

    /** Switches every path (reports, overview, corrections) to another account's folder. */
    static void useAccount(String name) {
        name = name.toLowerCase(Locale.ROOT);
        if (!name.matches("[a-z0-9_-]+")) throw new IllegalArgumentException("Account name may only use a-z, 0-9, - and _: " + name);
        account = name;
        DATA_DIR = dataDir(name);
    }

    static String account() {
        return account;
    }

    /** "Bart", "Peter": for page titles. */
    static String accountLabelOf(String name) {
        return accountLabel(name);
    }

    private static String accountLabel(String name) {
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    /** localStorage key for the overview filter, per account (both overviews are served from the same origin). */
    private static String filterKey() {
        return "garmin-overview-filter" + (account.equals(MAIN_ACCOUNT) ? "" : "-" + account);
    }
    private static final String OVERVIEW_FILE = "index.html";
    private static final String SUMMARY_START = "<script type=\"application/json\" id=\"garmin-summary\">";
    private static final Pattern ACTIVITY_FILE =
            Pattern.compile("(\\d{4}-\\d{2}-\\d{2})_(\\d+)_(.*)\\.(fit|tcx|gpx|json)");
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public static void main(String[] args) throws Exception {
        LocalDate since = null, until = null;
        Path out = null;
        boolean open = false, all = false, pages = false;
        List<LocalDate> positional = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--since", "--from" -> since = LocalDate.parse(args[++i]);
                case "--until", "--to" -> until = LocalDate.parse(args[++i]);
                case "--out" -> out = Path.of(args[++i]);
                case "--open" -> open = true;
                case "--all" -> all = true;
                case "--pages" -> pages = true;
                case "--account" -> useAccount(args[++i]);
                case "-h", "--help" -> {
                    printUsage();
                    return;
                }
                default -> positional.add(LocalDate.parse(args[i]));
            }
        }
        if (positional.size() > 2) {
            printUsage();
            System.exit(1);
        }
        if (pages) {
            // Only the overview and the other pages, from the reports already on disk (e.g. after another account's download).
            // Day reports with an activity in sport-overrides.tsv that changed after them are written again first, so
            // the pages that read the reports' summaries (years in motion, year in review, records) get the new sport.
            for (LocalDate d : SportCorrection.staleDays(DATA_DIR)) writeReport(d, null);
            Overview.write();
            writePages();
            return;
        }
        if (since == null && !positional.isEmpty()) since = positional.getFirst();
        if (until == null && positional.size() == 2) until = positional.get(1);

        Optional<LocalDate> latestData = latestDate();
        if (latestData.isEmpty()) {
            System.err.println("No Garmin files found in " + DATA_DIR.toAbsolutePath()
                    + "\nRun DownloadGarminFiles first; it writes the day reports and the overview when it finishes.");
            System.exit(1);
        }
        LocalDate latest = latestData.get();
        if (all) {
            // Every day with data, e.g. after a change to how reports look.
            since = earliestDate().orElse(latest);
            until = latest;
        }
        if (since == null) {
            since = promptForDate("From date (YYYY-MM-DD)", latest);
            until = promptForDate("Until date (YYYY-MM-DD)", since);
        } else if (until == null) {
            // One date on the command line means one day; --since alone runs up to the latest data.
            until = positional.isEmpty() ? latest : since;
        }
        if (until.isBefore(since)) {
            LocalDate t = since;
            since = until;
            until = t;
        }
        boolean single = since.equals(until);
        if (out != null && !single) {
            System.err.println("--out can only be used for a single day.");
            System.exit(1);
        }

        Path lastReport = null;
        if (single) {
            lastReport = writeReport(since, out);
            if (lastReport == null) {
                System.err.println("No Garmin files found for " + since);
                System.exit(1);
            }
        } else if (writeReports(since, until) == 0) {
            System.exit(1);
        }
        Path overview = Overview.write();
        System.out.println("Overview updated: " + overview.toAbsolutePath());
        writePages();
        if (open) {
            Path target = single ? lastReport : overview;
            new ProcessBuilder("open", target.toString()).inheritIO().start().waitFor();
        }
    }

    /**
     * Rebuilds every page built on top of the reports (heatmap first: Years in motion, Explorer and Year in review read
     * its data). One page failing does not stop the others. Only changed files are read, so this is quick after the first run.
     */
    static void writePages() {
        List<java.util.concurrent.Callable<?>> pages = List.of(Heatmap::write, YearsInMotion::write, () -> {
            Together.write();
            return null;
        }, Explorer::write, Segments::write, BestEfforts::write, Records::write, Fitness::write, YearReview::write);
        for (var page : pages) {
            try {
                page.call();
            } catch (Exception e) {
                System.err.println("Page not updated: " + e);
            }
        }
    }

    /** The sport tiles show only the totals; one link folds the kinds of each sport (e.g. 3167 hardlopen, 6 hindernisloop) open. */
    private static final String SUBS_JS = """
            (function(){var t=document.querySelector('.tiles.sports');if(!t||!t.querySelector('small.subs'))return;
              var b=document.createElement('a');b.href='#';b.className='subtoggle';var open=false;
              try{open=localStorage.getItem('garmin-overview-subs')==='1';}catch(e){}
              function set(){t.classList.toggle('open',open);b.textContent=open?L('Hide the kinds ▴','Verberg de soorten ▴'):L('Show the kinds ▾','Toon de soorten ▾');}
              b.onclick=function(){open=!open;try{localStorage.setItem('garmin-overview-subs',open?'1':'0');}catch(e){}set();return false;};
              t.parentNode.insertBefore(b,t.nextSibling);set();})();
            """;

    private static void printUsage() {
        System.err.println("""
                Usage: DescribeGarminFile                              ask for a from/until date (default: latest day)
                       DescribeGarminFile YYYY-MM-DD [--out f.html]    one day
                       DescribeGarminFile YYYY-MM-DD YYYY-MM-DD        every day in the range
                       DescribeGarminFile --since YYYY-MM-DD [--until YYYY-MM-DD]
                       DescribeGarminFile --all                        every day with data (after a change to the reports)
                       DescribeGarminFile --pages                      only the overview and the other pages
                Options: --open  open the report (one day) or the overview (range) when done
                         --account NAME  another Garmin account's data (src/main/resources/garmin-NAME); default %s""".formatted(MAIN_ACCOUNT));
    }

    /**
     * Writes the reports for every day in the range that has data (also used by {@link DownloadGarminFiles}).
     * Does not rebuild the overview; call {@link Overview#write()} afterwards. Returns the number written.
     */
    static int writeReports(LocalDate since, LocalDate until) throws IOException {
        int written = 0, empty = 0;
        for (LocalDate date = since; !date.isAfter(until); date = date.plusDays(1)) {
            if (writeReport(date, null) == null) empty++;
            else written++;
        }
        System.out.printf("Reports: %d written, %d days without data skipped (%s → %s).%n", written, empty, since, until);
        return written;
    }

    /** A day report is stored next to the downloaded files, e.g. garmin/2026/02/2026-02-01-report.html. */
    static Path reportPath(LocalDate date) {
        return DATA_DIR
                .resolve(String.valueOf(date.getYear()))
                .resolve(String.format("%02d", date.getMonthValue()))
                .resolve(date + "-report.html");
    }

    /** Writes the report for one day; returns its path, or null when there are no files for that day. */
    static Path writeReport(LocalDate date, Path out) throws IOException {
        Day day = loadDay(date);
        Path defaultOut = reportPath(date);
        if (day.activities.isEmpty() && day.wellness == null) {
            // A report generated earlier (e.g. from an empty wellness snapshot) no longer has anything to show.
            if (out == null && Files.deleteIfExists(defaultOut)) System.out.println("Removed report without data: " + defaultOut);
            return null;
        }
        if (out == null) out = defaultOut;
        writeHtml(day, out);
        System.out.printf("Report for %s (%d activities, wellness=%s) written to %s%n",
                date, day.activities.size(), day.wellness != null ? "yes" : "no", out.toAbsolutePath());
        return out;
    }

    private static void writeHtml(Day day, Path out) throws IOException {
        if (out.getParent() != null) Files.createDirectories(out.getParent());
        // The "All reports" link is relative, so it is computed for each location the page is written to.
        String overviewHref = out.toAbsolutePath().getParent()
                .relativize(DATA_DIR.toAbsolutePath().resolve(OVERVIEW_FILE)).toString();
        Files.writeString(out, new Report(day, overviewHref).render(), StandardCharsets.UTF_8);
    }

    /** Shared so consecutive prompts don't lose input buffered by an earlier Scanner. */
    private static final Scanner STDIN = new Scanner(System.in);

    private static LocalDate promptForDate(String label, LocalDate defaultValue) {
        Console console = System.console();
        Scanner scanner = STDIN;
        String prompt = label + " [" + defaultValue + "]: ";
        while (true) {
            String input;
            if (console != null) {
                input = console.readLine(prompt);
            } else {
                System.out.print(prompt);
                input = scanner.hasNextLine() ? scanner.nextLine() : null;
            }
            if (input == null) {
                System.err.println("No input; aborting.");
                System.exit(1);
            }
            input = input.trim();
            if (input.isEmpty()) return defaultValue;
            try {
                return LocalDate.parse(input);
            } catch (Exception e) {
                System.err.println("Not a valid YYYY-MM-DD date. Try again.");
            }
        }
    }

    // ------------------------------------------------------------------ locating files

    private static Optional<LocalDate> latestDate() throws IOException {
        return dataDate(true);
    }

    private static Optional<LocalDate> earliestDate() throws IOException {
        return dataDate(false);
    }

    /** The latest (or earliest) day with an activity or a wellness file. */
    private static Optional<LocalDate> dataDate(boolean latest) throws IOException {
        if (!Files.isDirectory(DATA_DIR)) return Optional.empty();
        LocalDate latestActivity = null, latestWellness = null;
        try (Stream<Path> s = Files.walk(DATA_DIR)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                String n = p.getFileName().toString();
                if (p.getParent() != null && p.getParent().getFileName().toString().equals(SwimCorrection.DIR)) continue;
                var m = ACTIVITY_FILE.matcher(n);
                if (m.matches()) {
                    LocalDate d = LocalDate.parse(m.group(1));
                    if (latestActivity == null || (latest ? d.isAfter(latestActivity) : d.isBefore(latestActivity))) latestActivity = d;
                } else if (p.getParent() != null && p.getParent().getFileName().toString().equals("wellness")
                        && n.matches("\\d{4}-\\d{2}-\\d{2}\\.json")) {
                    LocalDate d = LocalDate.parse(n.substring(0, 10));
                    if (latestWellness == null || (latest ? d.isAfter(latestWellness) : d.isBefore(latestWellness))) latestWellness = d;
                }
            }
        }
        // A rest day with only wellness data after the last activity still gets its report.
        if (latestActivity == null || latestWellness == null) return Optional.ofNullable(latestActivity != null ? latestActivity : latestWellness);
        return Optional.of(latest == latestWellness.isAfter(latestActivity) ? latestWellness : latestActivity);
    }

    record ActivityFiles(String base, long id, String name, Path fit, Path tcx, Path gpx, Path json) {}

    static final class Day {
        LocalDate date;
        List<Activity> activities = new ArrayList<>();
        Path wellnessFile;
        Map<String, Object> wellness;
    }

    private static Day loadDay(LocalDate date) throws IOException {
        Day day = new Day();
        day.date = date;
        Path monthDir = DATA_DIR.resolve(String.valueOf(date.getYear()))
                .resolve(String.format("%02d", date.getMonthValue()));
        Map<String, Path[]> byBase = new TreeMap<>();
        // Activities from Garmin, plus the ones only Strava has (imported by StravaImport into strava/YYYY/MM).
        Path stravaDir = DATA_DIR.resolve(StravaImport.FOLDER).resolve(String.valueOf(date.getYear()))
                .resolve(String.format("%02d", date.getMonthValue()));
        for (Path dir : List.of(monthDir, stravaDir)) {
        if (Files.isDirectory(dir)) {
            try (Stream<Path> s = Files.list(dir)) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    var m = ACTIVITY_FILE.matcher(p.getFileName().toString());
                    if (!m.matches() || !m.group(1).equals(date.toString())) continue;
                    // An activity renamed in Garmin Connect is downloaded again: only its newest files count.
                    if (Duplicates.isOldCopy(p.getFileName().toString())) continue;
                    String base = p.getFileName().toString().replaceFirst("\\.(fit|tcx|gpx|json)$", "");
                    Path[] slots = byBase.computeIfAbsent(base, k -> new Path[4]);
                    switch (m.group(4)) {
                        case "fit" -> slots[0] = p;
                        case "tcx" -> slots[1] = p;
                        case "gpx" -> slots[2] = p;
                        default -> slots[3] = p;
                    }
                }
            }
        }
        }
        for (var e : byBase.entrySet()) {
            var m = ACTIVITY_FILE.matcher(e.getKey() + ".json");
            m.matches();
            Path[] s = e.getValue();
            day.activities.add(Activity.load(new ActivityFiles(e.getKey(), Long.parseLong(m.group(2)),
                    m.group(3).replace('-', ' '), s[0], s[1], s[2], s[3])));
        }
        day.activities.sort(Comparator.comparing(a -> a.start == null ? Instant.MAX : a.start));
        Path w = monthDir.resolve("wellness").resolve(date + ".json");
        if (Files.exists(w)) {
            try {
                String text = Files.readString(w);
                // Snapshots for days without any recording (e.g. before the first watch) are ignored.
                if (!DownloadGarminFiles.hasWellnessData(text)) return day;
                day.wellnessFile = w;
                day.wellness = asMap(Json.parse(text));
            } catch (RuntimeException ex) {
                System.err.println("Could not parse " + w + ": " + ex.getMessage());
            }
        }
        return day;
    }

    // ------------------------------------------------------------------ activity model

    static final class Activity {
        ActivityFiles files;
        Map<String, Object> json;
        FitFile fit;
        Xml tcx;
        Xml gpx;
        List<String> errors = new ArrayList<>();
        Instant start;
        ZoneId zone = ZoneId.systemDefault();
        String sport = "";
        /** The type Garmin recorded, and why the activity counts as another sport (null when it doesn't). */
        String garminSport = "", sportReason;
        /** The other recording of the same outing that counts instead of this one ({@link Duplicates}), or null. */
        Long duplicateOf;
        /** Why it sets no record ({@link SportCorrection#NO_RECORD}), or null. */
        String noRecordReason;
        /** Corrected pool-swim distance (its own file next to the data), or null. */
        SwimCorrection.Result correction;
        /** Open-water swims: distance estimated from swim time and pool pace, since GPS loses its fix under water. */
        OpenWaterCorrection.Result openWater;

        static Activity load(ActivityFiles f) {
            Activity a = new Activity();
            a.files = f;
            if (f.json != null) {
                try {
                    a.json = StillTail.read(f.json);
                } catch (Exception e) {
                    a.errors.add(f.json.getFileName() + ": " + e.getMessage());
                }
            }
            if (f.fit != null) {
                try {
                    a.fit = FitFile.parse(Files.readAllBytes(f.fit));
                } catch (Exception e) {
                    a.errors.add(f.fit.getFileName() + ": " + e.getMessage());
                }
            }
            if (f.tcx != null) {
                try {
                    a.tcx = Xml.load(f.tcx);
                } catch (Exception e) {
                    a.errors.add(f.tcx.getFileName() + ": " + e.getMessage());
                }
            }
            // Some older activities were downloaded without Garmin's summary: their TCX file gives sport, time and distance.
            if (a.json == null && f.json == null && a.tcx != null) a.json = tcxAsJson(a.tcx);
            if (f.gpx != null) {
                try {
                    a.gpx = Xml.load(f.gpx);
                } catch (Exception e) {
                    a.errors.add(f.gpx.getFileName() + ": " + e.getMessage());
                }
            }
            String tz = str(at(a.json, "timeZoneUnitDTO", "timeZone"));
            if (!tz.isEmpty()) {
                try {
                    a.zone = ZoneId.of(tz);
                } catch (Exception ignored) {
                }
            }
            String gmt = str(at(a.json, "summaryDTO", "startTimeGMT"));
            if (!gmt.isEmpty()) a.start = parseGarminTime(gmt).toInstant(ZoneOffset.UTC);
            if (a.start == null && a.fit != null) {
                FitMessage s = a.fit.first(18);
                if (s != null && s.num(2) != null) a.start = fitInstant(s.num(2));
            }
            a.sport = str(at(a.json, "activityTypeDTO", "typeKey"));
            if (a.sport.isEmpty() && a.fit != null && a.fit.first(18) != null) {
                a.sport = Objects2.toStr(a.fit.first(18).display(5));
            }
            // A run that was really a ride counts as cycling; Garmin's type is kept for the report's note.
            a.garminSport = a.sport;
            double sm = numOr(at(a.json, "summaryDTO", "distance"), 0), ss = numOr(at(a.json, "summaryDTO", "duration"), 0);
            a.sportReason = SportCorrection.reason(f.id(), a.sport, sm, ss);
            if (a.sportReason != null) a.sport = SportCorrection.sport(f.id(), a.sport, sm, ss);
            a.correction = SwimCorrection.update(a).orElse(null);
            a.openWater = OpenWaterCorrection.correct(a);
            a.duplicateOf = Overview.HIDDEN_SPORTS.contains(a.sport) ? null : Duplicates.keptFor(f.id());
            a.noRecordReason = SportCorrection.noRecordReason(f.id());
            return a;
        }

        /** The sport to show: Garmin's for an excluded activity (its counted sport is just "excluded"). */
        String shownSport() {
            return SportCorrection.EXCLUDED.equals(sport) ? garminSport : sport;
        }

        /** Garmin's distance, or the swim correction's where it differs (as the overview counts it). */
        double shownDistance() {
            if (correction != null && correction.differs()) return correction.distance();
            if (openWater != null && openWater.differs()) return openWater.distance();
            return numOr(at(json, "summaryDTO", "distance"), 0);
        }

        /** The fields ElevationCorrection reads, as the overview's summary entry holds them. */
        Map<String, Object> summaryEntry() {
            Map<String, Object> m = new HashMap<>();
            m.put("sport", sport);
            m.put("name", title());
            Object d = at(json, "summaryDTO", "distance"), up = at(json, "summaryDTO", "elevationGain"),
                    device = at(json, "metadataDTO", "deviceMetaDataDTO", "deviceTypePk");
            if (d != null) m.put("distance", d);
            if (correction != null && correction.differs()) m.put("correctedDistance", correction.distance());
            else if (openWater != null && openWater.differs()) m.put("correctedDistance", openWater.distance());
            if (up != null) m.put("elevationGain", up);
            if (device != null) m.put("device", device);
            return m;
        }

        String title() {
            String n = str(at(json, "activityName"));
            return n.isEmpty() ? files.name : n;
        }
    }

    /** Tiny helpers so the code above stays readable. */
    static final class Objects2 {
        static String toStr(Object o) {
            return o == null ? "" : o.toString();
        }
    }

    // ------------------------------------------------------------------ report

    static final class Report {
        final Day day;
        final String overviewHref;
        final StringBuilder h = new StringBuilder();
        int chartSeq = 0;

        Report(Day day, String overviewHref) {
            this.day = day;
            this.overviewHref = overviewHref;
        }

        /** Machine-readable digest of the day, embedded in the page so the overview can be rebuilt from the reports. */
        String summaryJson() {
            StringBuilder j = new StringBuilder("{\"date\":\"").append(day.date).append("\",\"activities\":[");
            for (int i = 0; i < day.activities.size(); i++) {
                Activity a = day.activities.get(i);
                Map<String, Object> s = asMap(at(a.json, "summaryDTO"));
                if (i > 0) j.append(',');
                j.append("{\"name\":\"").append(jsonEscape(a.title())).append("\",\"sport\":\"").append(jsonEscape(a.sport))
                        .append("\",\"start\":\"").append(a.start == null ? "" : HM.format(a.start.atZone(a.zone))).append('"');
                if (a.duplicateOf != null) j.append(",\"duplicate\":true");
                if (a.noRecordReason != null) j.append(",\"norecord\":true");
                Map<Integer, Double> sb = SwimBests.of(a);
                if (!sb.isEmpty()) {
                    j.append(",\"swimBests\":{");
                    sb.forEach((d, t) -> j.append(j.charAt(j.length() - 1) == '{' ? "" : ",").append('"').append(d).append("\":").append(trimNum(t)));
                    j.append('}');
                }
                jsonNum(j, "distance", at(s, "distance"));
                if (a.correction != null && a.correction.differs()) jsonNum(j, "correctedDistance", a.correction.distance());
                else if (a.openWater != null && a.openWater.differs()) jsonNum(j, "correctedDistance", a.openWater.distance());
                jsonNum(j, "duration", at(s, "duration"));
                jsonNum(j, "calories", at(s, "calories"));
                jsonNum(j, "elevationGain", at(s, "elevationGain"));
                // The watch, so ElevationCorrection knows which ones measure altitude by GPS only.
                jsonNum(j, "device", at(a.json, "metadataDTO", "deviceMetaDataDTO", "deviceTypePk"));
                jsonNum(j, "averageHR", at(s, "averageHR"));
                jsonNum(j, "trainingEffect", at(s, "trainingEffect"));
                j.append('}');
            }
            j.append(']');
            Map<String, Object> ds = asMap(at(day.wellness, "dailySummary"));
            jsonNum(j, "steps", at(ds, "totalSteps"));
            jsonNum(j, "totalKcal", at(ds, "totalKilocalories"));
            jsonNum(j, "restingHR", at(ds, "restingHeartRate"));
            jsonNum(j, "avgStress", at(ds, "averageStressLevel"));
            jsonNum(j, "bodyBatteryHigh", at(ds, "bodyBatteryHighestValue"));
            jsonNum(j, "sleepScore", at(day.wellness, "sleep", "dailySleepDTO", "sleepScores", "overall", "value"));
            jsonNum(j, "sleepSeconds", at(day.wellness, "sleep", "dailySleepDTO", "sleepTimeSeconds"));
            jsonNum(j, "hrv", at(day.wellness, "hrv", "hrvSummary", "lastNightAvg"));
            return j.append('}').toString().replace("</", "<\\/");
        }

        private static void jsonNum(StringBuilder j, String key, Object v) {
            Double d = num(v);
            if (d != null && !d.isNaN()) j.append(",\"").append(key).append("\":").append(trimNum(d));
        }

        String render() {
            boolean anyMap = day.activities.stream().anyMatch(a -> !track(a).isEmpty());
            h.append("<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">")
                    .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">").append(favicon("#2563eb"))
                    .append("<title>Garmin ").append(day.date).append("</title>").append(Site.HEAD);
            if (anyMap) {
                // Leaflet also wants the global L, which Site.HEAD uses for translations: give that back, keep Leaflet as LEAF.
                h.append("<link rel=\"stylesheet\" href=\"https://unpkg.com/leaflet@1.9.4/dist/leaflet.css\" integrity=\"sha256-p4NxAoJBhIIN+hmNHrzRCf9tD/miZyoHS5obTRR9BMY=\" crossorigin=\"\">")
                        .append("<script src=\"https://unpkg.com/leaflet@1.9.4/dist/leaflet.js\" integrity=\"sha256-20nQCchB9co0qIjJZRGuk2/Z9VM+kNiyxNV1lvTlZBo=\" crossorigin=\"\"></script>")
                        .append("<script>window.LEAF=window.L&&window.L.map?window.L.noConflict():null;</script>");
            }
            h.append("<style>").append(CSS).append("</style>").append(SUMMARY_START).append(summaryJson())
                    .append("</script></head><body class=\"report\"><main>");
            h.append(Site.nav("", 2));
            // The way around first, then the day and its activities; where the values come from is at the end, folded.
            nav();
            h.append("<div class=\"day-foot\"><a class=\"day-big\" id=\"prevDay2\" hidden></a><a class=\"day-big next\" id=\"nextDay2\" hidden></a></div>");
            header();
            for (int i = 0; i < day.activities.size(); i++) activity(day.activities.get(i), i);
            if (day.wellness != null) wellness();
            sources();
            h.append("<footer>").append(t("Hover a chart for exact values.", "Ga met de muis over een grafiek voor de exacte waarden."))
                    .append(" <span class=\"srcinfo\">").append(t("Updated ", "Bijgewerkt op ")).append(DT.format(LocalDateTime.now()))
                    .append(".</span></footer>");
            String base = overviewHref.replace('\\', '/');
            base = base.contains("/") ? base.substring(0, base.lastIndexOf('/') + 1) : "";
            h.append("</main><div id=\"tip\"></div><script src=\"").append(esc(base)).append(DAYS_FILE).append("\"></script>")
                    .append("<script>var FILTER_KEY=").append(jsStr(filterKey())).append(",DAY_BASE=").append(jsStr(base)).append(",THIS_DAY=\"").append(day.date).append("\",SITE_PAGES=").append(Site.pagesJs()).append(";")
                    .append(DAY_STEP_JS).append(JS).append("</script></body></html>");
            return localize(h.toString());
        }

        // ---- header + overview

        void header() {
            String weekday = day.date.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.ENGLISH);
            String label = esc(accountLabel(account));
            h.append("<header class=\"dayhead\"><div class=\"title\"><div class=\"eyebrow\" data-nl=\"Garmin-dagrapport · ").append(esc(label)).append("\">Garmin day report · ").append(label)
                    .append("</div><h1 data-nl=\"").append(weekdayNl(day.date)).append(" ").append(day.date.getDayOfMonth()).append(" ")
                    .append(monthNl(day.date)).append(" ").append(day.date.getYear()).append("\">")
                    .append(weekday).append(" ").append(day.date.getDayOfMonth()).append(" ")
                    .append(day.date.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH)).append(" ")
                    .append(day.date.getYear()).append("</h1>");
            String device = deviceName();
            if (!device.isEmpty()) h.append("<p class=\"sub\">").append(t("Recorded with", "Opgenomen met")).append(" ").append(esc(device)).append("</p>");
            h.append("</div>");

            double dist = 0, time = 0, cal = 0;
            // Excluded activities (sport-overrides.tsv) and accidental recordings are shown below but not counted.
            List<Activity> counted = day.activities.stream().filter(a -> !Overview.HIDDEN_SPORTS.contains(a.sport) && a.duplicateOf == null).toList();
            int notCounted = day.activities.size() - counted.size();
            boolean anyCorrected = false;
            for (Activity a : counted) {
                double garmin = numOr(at(a.json, "summaryDTO", "distance"), 0);
                dist += a.shownDistance();
                anyCorrected |= a.shownDistance() != garmin;
                time += numOr(at(a.json, "summaryDTO", "duration"), 0);
                cal += numOr(at(a.json, "summaryDTO", "calories"), 0);
            }
            final double dist0 = dist, time0 = time, cal0 = cal;
            final String distField = anyCorrected ? "sum of summaryDTO.distance, swims at their corrected distance" : "sum of summaryDTO.distance";
            int n = counted.size();
            Grp act = new Grp("Activities", "Activiteiten");
            String count = t(n + (n == 1 ? " activity" : " activities"), n + (n == 1 ? " activiteit" : " activiteiten"))
                    + (notCounted > 0 ? " (+" + notCounted + " " + t("not counted", "niet geteld") + ")" : "");
            if (dist0 > 0) act.big(fmtDist(dist0), count, distField, "JSON");
            else act.big(String.valueOf(n), count, "count of activity files for this date", null);
            if (time0 > 0) act.row("Time", "Tijd", esc(fmtDur(time0)), "sum of summaryDTO.duration", "JSON");
            if (cal0 > 0) act.row("Calories", "Calorieën", esc(fmtNum(cal0, 0) + " kcal"), "sum of summaryDTO.calories", "JSON");
            Grp dg = new Grp("The day", "De dag");
            Map<String, Object> ds = asMap(at(day.wellness, "dailySummary"));
            if (ds != null) {
                Double steps = num(ds.get("totalSteps"));
                if (steps != null) dg.big(fmtNum(steps, 0), t("steps", "stappen"), "dailySummary.totalSteps", "Wellness");
                dg.w(ds, "totalKilocalories", "Total burned", "Totaal verbruikt", v -> fmtNum(v, 0) + " kcal", "dailySummary.");
                dg.w(ds, "restingHeartRate", "Resting heart rate", "Rusthartslag", v -> fmtNum(v, 0) + " bpm", "dailySummary.");
                Double sleepScore = num(at(day.wellness, "sleep", "dailySleepDTO", "sleepScores", "overall", "value"));
                if (sleepScore != null) dg.row("Sleep score", "Slaapscore", fmtNum(sleepScore, 0), "sleep.dailySleepDTO.sleepScores.overall.value", "Wellness");
            }
            Map<String, String> files = new HashMap<>();
            String jsons = String.join(", ", counted.stream().filter(a -> a.files.json != null).map(a -> a.files.json.getFileName().toString()).toList());
            if (!jsons.isEmpty()) files.put("JSON", jsons);
            if (day.wellnessFile != null) files.put("Wellness", day.wellnessFile.getFileName().toString());
            srcFiles = files;
            // One activity: its own card follows right away with the same numbers.
            if (n == 1 && notCounted == 0) groups(dg);
            else groups(act, dg);
            h.append("</header>");
        }

        String deviceName() {
            for (Activity a : day.activities) {
                if (a.tcx != null) {
                    Element c = a.tcx.first("Creator");
                    if (c != null) {
                        String n = Xml.text(c, "Name");
                        if (!n.isEmpty()) return n;
                    }
                }
            }
            List<Object> devices = asList(at(day.wellness, "trainingStatus", "recordedDevices"));
            if (devices != null && !devices.isEmpty()) return str(at(devices.getFirst(), "deviceName"));
            return "";
        }

        void sources() {
            // Folded: open it, and every value in the report shows the file it came from (kept for the next reports too).
            h.append("<details class=\"card sources\" id=\"sources\"><summary><h2 data-nl=\"Bronbestanden\">Source files</h2>")
                    .append("<span class=\"muted\" data-nl=\"Uit welk bestand elke waarde komt\">Which file each value comes from</span></summary><p class=\"muted\">")
                    .append(t("Every value in this report is tagged with the file it came from: " + chip("FIT") + " binary recording from the watch, "
                                    + chip("TCX") + " Training Center XML export, " + chip("GPX") + " GPS track export, "
                                    + chip("JSON") + " Garmin Connect activity summary, " + chip("Wellness") + " Garmin Connect daily health snapshot.",
                            "Bij elke waarde in dit rapport staat uit welk bestand ze komt: " + chip("FIT") + " binaire opname van het horloge, "
                                    + chip("TCX") + " Training Center XML-export, " + chip("GPX") + " GPS-trackexport, "
                                    + chip("JSON") + " Garmin Connect-activiteitsoverzicht, " + chip("Wellness") + " dagelijkse gezondheidsmomentopname van Garmin Connect."))
                    .append("</p>")
                    .append("<div class=\"scroll\"><table><thead><tr><th>File</th><th>Type</th><th>Size</th><th>Contains</th></tr></thead><tbody>");
            for (Activity a : day.activities) {
                fileRow(a.files.fit, "FIT", a.fit == null ? "could not be read" : a.fit.summary());
                fileRow(a.files.tcx, "TCX", a.tcx == null ? "could not be read" : tcxSummary(a.tcx));
                fileRow(a.files.gpx, "GPX", a.gpx == null ? "could not be read" : gpxSummary(a.gpx));
                fileRow(a.files.json, "JSON", a.json == null ? "could not be read" : "activity summary: " + a.json.size() + " top-level sections, "
                        + Optional.ofNullable(asMap(a.json.get("summaryDTO"))).map(Map::size).orElse(0) + " summary fields");
            }
            if (day.wellnessFile != null) {
                fileRow(day.wellnessFile, "Wellness", day.wellness == null ? "could not be read"
                        : "daily snapshot sections: " + String.join(", ", day.wellness.keySet().stream()
                        .filter(k -> day.wellness.get(k) != null && !(day.wellness.get(k) instanceof List<?> l && l.isEmpty()))
                        .filter(k -> !k.equals("schemaVersion") && !k.equals("date")).toList()));
            }
            h.append("</tbody></table></div>");
            for (Activity a : day.activities) {
                for (String e : a.errors) h.append("<p class=\"warn\">⚠ ").append(esc(e)).append("</p>");
            }
            h.append("<p class=\"muted\">").append(t("Generated by DescribeGarminFile from the files in ", "Gemaakt door DescribeGarminFile uit de bestanden in "))
                    .append("<code>").append(esc(DATA_DIR.toString())).append("</code>. ")
                    .append(t("Hover a tile to see the exact field.", "Ga met de muis over een tegel voor het exacte veld.")).append("</p></details>");
        }

        void fileRow(Path p, String type, String what) {
            if (p == null) return;
            long size = 0;
            try {
                size = Files.size(p);
            } catch (IOException ignored) {
            }
            h.append("<tr><td><code>").append(esc(p.getFileName().toString())).append("</code></td><td>")
                    .append(chip(type)).append("</td><td class=\"num\">").append(fmtBytes(size))
                    .append("</td><td>").append(esc(what)).append("</td></tr>");
        }

        /** Asks the helper on this Mac ({@link RefreshServer}) to download the day again and publish it (DAY_STEP_JS). */
        static final String REFRESH_BUTTON = "<button type=\"button\" class=\"refresh\" id=\"refreshDay\" title=\"Download this day again from Garmin Connect, after a change there\""
                + " data-nl-title=\"Deze dag opnieuw ophalen uit Garmin Connect, na een aanpassing daar\" data-nl=\"⟳ Vernieuw vanuit Garmin\">⟳ Refresh from Garmin</button>";
        static final String REFRESH_MSG = "<p class=\"note refresh-msg\" id=\"refreshMsg\" hidden></p>";

        void nav() {
            // Sticky bar: back to the overview, plus jumps within the page when there is more than one section.
            h.append("<nav><a class=\"home\" href=\"").append(esc(overviewHref.replace('\\', '/'))).append("\" data-day=\"").append(day.date).append("\" onclick=\"return toOverview(this)\" data-nl=\"← Overzicht\">← Overview</a>");
            // "← Heatmap" etc. when the report was opened from that page (filled in by DAY_STEP_JS).
            h.append("<a class=\"home\" id=\"backTo\" hidden></a>");
            // Filled in from days.js (written with the overview), so they stay right when later days are added.
            h.append("<a class=\"day-step\" id=\"prevDay\" hidden title=\"Previous day with a report (←)\" data-nl-title=\"Vorige dag met een rapport (←)\"></a>")
                    .append("<a class=\"day-step\" id=\"nextDay\" hidden title=\"Next day with a report (→)\" data-nl-title=\"Volgende dag met een rapport (→)\"></a>");
            if (day.activities.size() + (day.wellness != null ? 1 : 0) < 2) {
                h.append(REFRESH_BUTTON).append("</nav>").append(REFRESH_MSG);
                return;
            }
            for (int i = 0; i < day.activities.size(); i++) {
                Activity a = day.activities.get(i);
                h.append("<a href=\"#act").append(i).append("\">").append(sportIcon(a.shownSport())).append(" ")
                        .append(esc(a.title())).append(a.start != null ? " · " + HM.format(a.start.atZone(a.zone)) : "")
                        .append("</a>");
            }
            if (day.wellness != null) h.append("<a href=\"#wellness\" data-nl=\"❤ Gezondheid &amp;amp; welzijn\">❤ Health &amp; wellness</a>");
            h.append(REFRESH_BUTTON).append("</nav>").append(REFRESH_MSG);
        }

        // ---- activity

        void activity(Activity a, int idx) {
            Map<String, Object> s = asMap(at(a.json, "summaryDTO"));
            String jsonName = a.files.json == null ? "" : a.files.json.getFileName().toString();
            // Besides #act<n> (the order on this day) a stable anchor #a<garmin id>, used by the heatmap's links.
            h.append("<section class=\"card activity\" id=\"act").append(idx).append("\"><span class=\"anchor\" id=\"a").append(a.files.id()).append("\"></span><h2>")
                    .append(sportIcon(a.shownSport())).append(" ").append(esc(a.title())).append("</h2><p class=\"sub\">");
            if (a.start != null) {
                ZonedDateTime st = a.start.atZone(a.zone);
                Double el = num(at(s, "elapsedDuration"));
                String from = HM.format(st), to = el == null ? null : HM.format(st.plusSeconds(el.longValue()));
                h.append(t("Started " + from + (to == null ? "" : " – ended " + to), "Gestart " + from + (to == null ? "" : " – gestopt " + to)))
                        .append(" (").append(esc(a.zone.getId())).append(") · ");
            }
            h.append(sportSpan(a.shownSport())).append(" · ").append(t("activity id", "activiteit-id")).append(" ").append(a.files.id);
            if (!"strava".equals(str(at(a.json, "source"))))
                h.append(" · <a class=\"garmin-link\" href=\"https://connect.garmin.com/app/activity/").append(a.files.id())
                        .append("\" target=\"_blank\" rel=\"noopener\">").append(t("Open in Garmin Connect ↗", "Openen in Garmin Connect ↗")).append("</a>");
            h.append("</p>");
            if ("strava".equals(str(at(a.json, "source")))) {
                String url = esc(str(at(a.json, "stravaUrl")));
                h.append("<p class=\"note\">📥 ").append(t("From Strava: this activity is not in Garmin Connect. <a href=\"" + url + "\">Open it on Strava</a>.",
                        "Uit Strava: deze activiteit staat niet in Garmin Connect. <a href=\"" + url + "\">Open ze op Strava</a>.")).append("</p>");
            }
            if (a.duplicateOf != null) {
                long kept = a.duplicateOf;
                int k = -1;
                for (int i = 0; i < day.activities.size(); i++) if (day.activities.get(i).files.id() == kept) k = i;
                String other = k >= 0 ? "<a href=\"#act" + k + "\">" + esc(day.activities.get(k).title()) + "</a>" : t("activity ", "activiteit ") + kept;
                h.append("<p class=\"note\">♊ ").append(t("The same outing was recorded twice (e.g. on the watch and the bike computer); only "
                                + other + " counts, this one is left out of every total and page.",
                        "Deze tocht is twee keer opgenomen (bv. op het horloge en de fietscomputer); alleen " + other
                                + " telt, deze wordt nergens meegeteld.")).append("</p>");
            }
            String still = a.json == null ? null : StillTail.describe(a.json, a.zone != null ? a.zone : java.time.ZoneOffset.UTC);
            if (still != null) {
                String[] p = still.split("\\|");
                h.append("<p class=\"note\">✂ ").append(t("Shortened: the watch kept recording for another " + p[1] + " after " + p[0]
                                + " while lying still. Counted up to " + p[0] + ": " + p[3] + " instead of Garmin's " + p[2] + ". The downloaded files are unchanged.",
                        "Ingekort: het horloge nam na " + p[0] + " nog " + p[1] + " op terwijl het stil lag. Geteld tot " + p[0] + ": " + p[3]
                                + " in plaats van " + p[2] + " volgens Garmin. De gedownloade bestanden zijn ongewijzigd.")).append("</p>");
            }
            if (a.noRecordReason != null && !SportCorrection.EXCLUDED.equals(a.sport))
                h.append("<p class=\"note\">🏁 ").append(t("Counted in the totals, but left out of the records, best efforts and segment times: " + esc(a.noRecordReason) + ".",
                        "Meegeteld in de totalen, maar niet in de records, beste prestaties en segmenttijden: " + esc(a.noRecordReason) + ".")).append("</p>");
            if (a.sportReason != null && SportCorrection.EXCLUDED.equals(a.sport))
                h.append("<p class=\"note\">🚫 ").append(t("Not counted anywhere (overview, records, maps, fitness): " + esc(a.sportReason) + ". The downloaded files are unchanged.",
                        "Nergens meegeteld (overzicht, records, kaarten, conditie): " + esc(a.sportReason) + ". De gedownloade bestanden zijn ongewijzigd.")).append("</p>");
            else if (a.sportReason != null)
                h.append("<p class=\"note\">🔁 ").append(t("Garmin recorded this as <b>" + esc(humanize(a.garminSport)) + "</b>; counted as "
                                        + esc(humanize(a.sport)) + " here: " + esc(a.sportReason) + ". The downloaded files are unchanged.",
                                "Garmin registreerde dit als <b>" + esc(sportNameNl(a.garminSport)) + "</b>; hier geteld als "
                                        + esc(sportNameNl(a.sport)) + ": " + esc(a.sportReason) + ". De gedownloade bestanden zijn ongewijzigd."))
                        .append("</p>");

            if (s != null) summaryGroups(a, s, jsonName);
            correctionNote(a);
            if (s == null) fitSessionTiles(a);
            mapBlock(a, idx);
            activityCharts(a);
            hrZones(a);
            laps(a);
            swimLengths(a);
            // What only matters when digging: folded, at the end of the activity.
            h.append("<details class=\"tech\"><summary>").append(t("Devices, events and every field in the files", "Toestellen, gebeurtenissen en alle velden uit de bestanden"))
                    .append("</summary>");
            devices(a);
            events(a);

            h.append("<h3>Everything in the files</h3>");
            if (a.json != null) {
                details("Garmin Connect summary — all fields", "JSON", jsonName, () -> tree(a.json, 0));
            }
            if (a.fit != null) {
                details("FIT file — all messages", "FIT", a.files.fit.getFileName().toString(), () -> fitAll(a));
            }
            if (a.tcx != null) {
                details("TCX file — laps, creator and track content", "TCX", a.files.tcx.getFileName().toString(), () -> tcxDetails(a.tcx));
            }
            if (a.gpx != null) {
                details("GPX file — track content", "GPX", a.files.gpx.getFileName().toString(), () -> gpxDetails(a.gpx));
            }
            h.append("</details></section>");
        }

        void correctionNote(Activity a) {
            OpenWaterCorrection.Result w = a.openWater;
            if (w != null && w.differs()) {
                h.append("<p class=\"note\"><b>").append(t("Corrected distance:", "Gecorrigeerde afstand:")).append(" ").append(fmtDist(w.distance())).append("</b> (Garmin: ")
                        .append(fmtDist(w.watch())).append(") · ").append(t(esc(w.explanation()), esc(openWaterNl(w)))).append("</p>");
            } else if (w != null && w.edited()) {
                h.append("<p class=\"note\">").append(t(esc(w.explanation()), esc(openWaterNl(w)))).append("</p>");
            }
            SwimCorrection.Result c = a.correction;
            if (c == null) return;
            long recounted = c.laps().stream().filter(SwimCorrection.Lap::recounted).count();
            h.append("<p class=\"note\"><b>").append(t("Corrected distance:", "Gecorrigeerde afstand:")).append(" ").append(fmtDist(c.distance())).append("</b> (Garmin: ")
                    .append(fmtDist(c.garminDistance())).append(") · ");
            // The same explanation in English and in Dutch (HTML: the file names are <code>).
            StringBuilder en = new StringBuilder(), nl = new StringBuilder();
            String refs = String.join(", ", c.referenceSwims().stream().map(LocalDate::toString).toList());
            if (c.manualDistance() != null) {
                en.append("set by hand in <code>overrides.distance</code>");
                nl.append("met de hand ingesteld in <code>overrides.distance</code>");
            } else if (c.referenceSource().startsWith("none")) {
                en.append("the length times are too irregular, and too few look like real lengths, to correct reliably, so Garmin's count is kept")
                        .append(" — set <code>overrides.distance</code> if you know the real distance");
                nl.append("de baantijden zijn te onregelmatig, en te weinig lijken op echte banen, om betrouwbaar te corrigeren, dus Garmins telling blijft staan")
                        .append(" — zet <code>overrides.distance</code> als je de echte afstand kent");
            } else if (recounted == 0) {
                en.append("every lap's strokes per length look normal, so the watch's length count stands");
                nl.append("de slagen per baan zien er in elke ronde normaal uit, dus de baantelling van het horloge blijft staan");
            } else {
                String spl = fmtNum(c.strokesPerLength(), 1), tol = fmtNum(SwimCorrection.TOLERANCE * 100, 0);
                en.append(recounted).append(" of ").append(c.laps().size()).append(" laps recounted at ").append(spl).append(" strokes per length")
                        .append(c.customReference() ? " (from <code>overrides.strokesPerLength</code>)"
                                : c.referenceSwims().isEmpty() ? " (this swim's normal lengths)"
                                : c.referenceSource().startsWith("this swim")
                                ? " (this swim's length times vary too much to be its own reference; its lengths taking about as long as in the consistent swims of "
                                  + refs + " give the strokes per length)"
                                : " (this swim's length times vary too much to be its own reference, so taken from the consistent swims of " + refs + ")")
                        .append(", because their strokes per length were more than ").append(tol)
                        .append("% off and their length times show missed or phantom turns");
                nl.append(recounted).append(" van ").append(c.laps().size()).append(" rondes herteld met ").append(spl).append(" slagen per baan")
                        .append(c.customReference() ? " (uit <code>overrides.strokesPerLength</code>)"
                                : c.referenceSwims().isEmpty() ? " (de normale banen van deze zwembeurt)"
                                : c.referenceSource().startsWith("this swim")
                                ? " (de baantijden van deze zwembeurt verschillen te veel om zelf de maat te zijn; de banen die ongeveer even lang duren als in de regelmatige zwembeurten van "
                                  + refs + " geven de slagen per baan)"
                                : " (de baantijden van deze zwembeurt verschillen te veel om zelf de maat te zijn, dus overgenomen van de regelmatige zwembeurten van " + refs + ")")
                        .append(", omdat hun slagen per baan meer dan ").append(tol)
                        .append("% afweken en hun baantijden gemiste of spookkeerpunten tonen");
            }
            String file = esc(DATA_DIR.relativize(c.file()).toString());
            en.append(". From <code>").append(file).append("</code>; the Garmin files are unchanged.");
            nl.append(". Uit <code>").append(file).append("</code>; de Garmin-bestanden blijven ongewijzigd.");
            h.append(t(en.toString(), nl.toString())).append("</p>");
        }

        /** OpenWaterCorrection's explanation in Dutch. */
        static String openWaterNl(OpenWaterCorrection.Result w) {
            if (w.edited()) return "Afstand met de hand ingesteld in Garmin Connect; de gps van het horloge mat " + fmtDist(w.watch()) + ".";
            List<LocalDate> d = w.references();
            return "Geschat uit " + fmtDur(w.seconds()) + " zwemmen aan " + fmtDur(w.secondsPer100())
                    + " per 100 m, het mediaantempo van je " + d.size() + " dichtstbijzijnde regelmatige zwembadbeurten ("
                    + (d.isEmpty() ? "" : d.size() == 1 ? d.getFirst() : d.getFirst() + " tot " + d.getLast())
                    + "); de gps van het horloge, die onder water zijn signaal verliest, mat " + fmtDist(w.watch()) + ".";
        }

        void activityTiles(Activity a, Map<String, Object> s, String file) {
            String sport = a.shownSport();
            boolean swim = sport.contains("swim");
            boolean pace = swim || sport.contains("run") || sport.contains("walk") || sport.contains("hik");
            h.append(srcLine("JSON", file, "summaryDTO"));
            tiles(() -> {
                jt(s, "distance", "Distance", v -> fmtDist(v));
                jt(s, "duration", "Duration", v -> fmtDur(v));
                jt(s, "movingDuration", "Moving time", v -> fmtDur(v));
                jt(s, "elapsedDuration", "Elapsed time", v -> fmtDur(v));
                if (pace) jt(s, "averageSpeed", "Avg pace", v -> fmtPace(v, swim));
                jt(s, "averageSpeed", "Avg speed", v -> fmtNum(v * 3.6, 1) + " km/h");
                jt(s, "averageMovingSpeed", "Avg moving speed", v -> fmtNum(v * 3.6, 1) + " km/h");
                jt(s, "maxSpeed", "Max speed", v -> fmtNum(v * 3.6, 1) + " km/h");
                jt(s, "averageHR", "Avg heart rate", v -> fmtNum(v, 0) + " bpm");
                jt(s, "maxHR", "Max heart rate", v -> fmtNum(v, 0) + " bpm");
                jt(s, "minHR", "Min heart rate", v -> fmtNum(v, 0) + " bpm");
                jt(s, "calories", "Calories", v -> fmtNum(v, 0) + " kcal");
                Double gain = num(s.get("elevationGain"));
                Map<String, Object> entry = a.summaryEntry();
                if (gain != null && ElevationCorrection.corrected(entry)) {
                    // The same estimate the overview, Records and Year in review show.
                    tile("≈ " + fmtNum(ElevationCorrection.gainOf(entry), 0) + " m <small>(Garmin: " + fmtNum(gain, 0) + " m)</small>", "Elevation gain",
                            "Estimated: the altimeter went wrong; summaryDTO.elevationGain = " + s.get("elevationGain"), "JSON");
                } else jt(s, "elevationGain", "Elevation gain", v -> fmtNum(v, 0) + " m");
                jt(s, "elevationLoss", "Elevation loss", v -> fmtNum(v, 0) + " m");
                jt(s, "maxElevation", "Max elevation", v -> fmtNum(v, 0) + " m");
                jt(s, "minElevation", "Min elevation", v -> fmtNum(v, 0) + " m");
                jt(s, "averageRunCadence", "Avg cadence", v -> fmtNum(v, 0) + " spm");
                jt(s, "averageBikeCadence", "Avg cadence", v -> fmtNum(v, 0) + " rpm");
                jt(s, "averageSwimCadence", "Avg stroke rate", v -> fmtNum(v, 0) + " /min");
                jt(s, "averagePower", "Avg power", v -> fmtNum(v, 0) + " W");
                jt(s, "normalizedPower", "Normalized power", v -> fmtNum(v, 0) + " W");
                jt(s, "trainingEffect", "Aerobic TE <small>" + esc(humanize(str(s.get("aerobicTrainingEffectMessage")))) + "</small>", v -> fmtNum(v, 1));
                jt(s, "anaerobicTrainingEffect", "Anaerobic TE <small>" + esc(humanize(str(s.get("anaerobicTrainingEffectMessage")))) + "</small>", v -> fmtNum(v, 1));
                jt(s, "activityTrainingLoad", "Training load", v -> fmtNum(v, 0));
                jt(s, "moderateIntensityMinutes", "Moderate int. min", v -> fmtNum(v, 0));
                jt(s, "vigorousIntensityMinutes", "Vigorous int. min", v -> fmtNum(v, 0));
                jt(s, "poolLength", "Pool length", v -> fmtNum(v, 0) + " m");
                jt(s, "numberOfActiveLengths", "Active lengths", v -> fmtNum(v, 0));
                jt(s, "totalNumberOfStrokes", "Strokes", v -> fmtNum(v, 0));
                jt(s, "averageSWOLF", "Avg SWOLF", v -> fmtNum(v, 0));
                jt(s, "averageStrokes", "Avg strokes/length", v -> fmtNum(v, 0));
                jt(s, "steps", "Steps", v -> fmtNum(v, 0));
                jt(s, "averageTemperature", "Avg temperature", v -> fmtNum(v, 0) + " °C");
                jt(s, "waterEstimated", "Sweat loss (est.)", v -> fmtNum(v, 0) + " ml");
                jt(s, "differenceBodyBattery", "Body battery", v -> (v > 0 ? "+" : "") + fmtNum(v, 0));
                String label = str(s.get("trainingEffectLabel"));
                if (!label.isEmpty()) tile(humanize(label), "Primary benefit", "summaryDTO.trainingEffectLabel", "JSON");
            });
        }

        /**
         * The activity's numbers in groups (distance and time, speed, heart rate, height, training, cadence, power,
         * body): each with its headline value and the rest in a short list. From the JSON summary, completed with the
         * FIT session's values the summary lacks; the field behind each number is in its tooltip.
         */
        void summaryGroups(Activity a, Map<String, Object> s, String file) {
            String sport = a.shownSport();
            boolean swim = sport.contains("swim"), run = sport.contains("run"), bike = sport.contains("cycl") || sport.contains("bik") || sport.contains("ride");
            boolean pace = swim || run || sport.contains("walk") || sport.contains("hik");
            FitMessage fs = a.fit == null ? null : a.fit.first(18);
            String fitFile = a.fit == null ? null : a.files.fit.getFileName().toString();
            String profile = fs != null && fs.has(110) ? fs.display(110) : "";
            h.append("<p class=\"from\">").append(chip("JSON")).append(" <code>").append(esc(file)).append("</code> · summaryDTO");
            if (fs != null) h.append(" &nbsp;").append(chip("FIT")).append(" <code>").append(esc(fitFile)).append("</code> · session");
            if (!profile.isEmpty()) h.append(" · ").append(t("sport profile", "sportprofiel")).append(" <b>").append(esc(profile)).append("</b>");
            h.append(" · ").append(t("hover a number for its field", "wijs een getal aan voor het veld")).append("</p>");
            List<Grp> gs = new ArrayList<>();

            Grp g = new Grp("Distance and time", "Afstand en tijd");
            double shown = a.shownDistance();
            Double garminDist = num(s.get("distance"));
            if (shown > 0) g.big(fmtDist(shown), garminDist != null && Math.abs(garminDist - shown) > 1 ? t("corrected · Garmin " + esc(fmtDist(garminDist)), "gecorrigeerd · Garmin " + esc(fmtDist(garminDist))) : "",
                    "summaryDTO.distance = " + s.get("distance"), "JSON");
            g.json(s, "duration", "Duration", "Duur", DescribeGarminFile::fmtDur);
            g.json(s, "movingDuration", "Moving", "In beweging", DescribeGarminFile::fmtDur);
            g.json(s, "elapsedDuration", "Elapsed", "Totale tijd", DescribeGarminFile::fmtDur);
            g.json(s, "poolLength", "Pool", "Zwembad", v -> fmtNum(v, 0) + " m");
            g.json(s, "numberOfActiveLengths", "Lengths", "Baantjes", v -> fmtNum(v, 0));
            gs.add(g);

            g = new Grp("Speed", "Snelheid");
            Double avg = num(s.get("averageSpeed")), mov = num(s.get("averageMovingSpeed")), max = num(s.get("maxSpeed"));
            java.util.function.DoubleFunction<String> kmh = v -> fmtNum(v * 3.6, 1) + " km/h";
            java.util.function.DoubleFunction<String> both = pace ? v -> fmtPace(v, swim) + " <small>" + kmh.apply(v) + "</small>" : kmh;
            if (avg != null && avg > 0) g.big(pace ? fmtPace(avg, swim) : kmh.apply(avg), pace ? t("average · " + kmh.apply(avg), "gemiddeld · " + kmh.apply(avg)) : t("average", "gemiddeld"),
                    "summaryDTO.averageSpeed = " + s.get("averageSpeed"), "JSON");
            if (mov != null && mov > 0) g.row("Moving", "In beweging", both.apply(mov), "summaryDTO.averageMovingSpeed = " + s.get("averageMovingSpeed"), "JSON");
            if (max != null && max > 0) g.row("Fastest", "Snelste", both.apply(max), "summaryDTO.maxSpeed = " + s.get("maxSpeed"), "JSON");
            gs.add(g);

            g = new Grp("Heart rate", "Hartslag");
            Double hr = num(s.get("averageHR"));
            if (hr != null) g.big(fmtNum(hr, 0) + " bpm", t("average", "gemiddeld"), "summaryDTO.averageHR = " + s.get("averageHR"), "JSON");
            g.json(s, "maxHR", "Highest", "Hoogste", v -> fmtNum(v, 0) + " bpm");
            if (!g.json(s, "minHR", "Lowest", "Laagste", v -> fmtNum(v, 0) + " bpm")) g.fit(fs, 64, "Lowest", "Laagste", v -> fmtNum(v, 0) + " bpm");
            g.fit(fs, 192, "Avg SpO₂", "Gem. SpO₂", v -> fmtNum(v, 0) + " %");
            g.fit(fs, 193, "Avg stress", "Gem. stress", v -> fmtNum(v, 0));
            gs.add(g);

            g = new Grp("Climbing", "Hoogte");
            Double gain = num(s.get("elevationGain"));
            Map<String, Object> entry = a.summaryEntry();
            if (gain != null && ElevationCorrection.corrected(entry)) {
                g.big("≈ ↑ " + fmtNum(ElevationCorrection.gainOf(entry), 0) + " m", t("estimated: the altimeter went wrong · Garmin " + fmtNum(gain, 0) + " m",
                        "geschat: de hoogtemeter liep fout · Garmin " + fmtNum(gain, 0) + " m"), "summaryDTO.elevationGain = " + s.get("elevationGain"), "JSON");
            } else if (gain != null && !swim) g.big("↑ " + fmtNum(gain, 0) + " m", t("climbed", "geklommen"), "summaryDTO.elevationGain = " + s.get("elevationGain"), "JSON");
            if (!swim) {
                g.json(s, "elevationLoss", "Descended", "Gedaald", v -> "↓ " + fmtNum(v, 0) + " m");
                Double hi = num(s.get("maxElevation")), lo = num(s.get("minElevation"));
                if (hi != null && lo != null) g.row("Lowest – highest", "Laagste – hoogste", fmtNum(lo, 0) + " – " + fmtNum(hi, 0) + " m",
                        "summaryDTO.minElevation = " + s.get("minElevation") + ", maxElevation = " + s.get("maxElevation"), "JSON");
            }
            gs.add(g);

            g = new Grp("Training", "Training");
            Double te = num(s.get("trainingEffect"));
            String benefit = str(s.get("trainingEffectLabel"));
            if (te != null) g.big(fmtNum(te, 1) + " <small>" + t("aerobic", "aeroob") + "</small>",
                    teMessage(str(s.get("aerobicTrainingEffectMessage"))), "summaryDTO.trainingEffect = " + s.get("trainingEffect"), "JSON");
            Double ana = num(s.get("anaerobicTrainingEffect"));
            if (ana != null) g.row("Anaerobic", "Anaeroob", fmtNum(ana, 1), "summaryDTO.anaerobicTrainingEffect = " + s.get("anaerobicTrainingEffect"), "JSON",
                    teMessage(str(s.get("anaerobicTrainingEffectMessage"))));
            if (!benefit.isEmpty()) g.row("Main benefit", "Belangrijkste effect", benefitLabel(benefit), "summaryDTO.trainingEffectLabel = " + benefit, "JSON");
            g.json(s, "activityTrainingLoad", "Load", "Belasting", v -> fmtNum(v, 0));
            Double mod = num(s.get("moderateIntensityMinutes")), vig = num(s.get("vigorousIntensityMinutes"));
            g.json(s, "moderateIntensityMinutes", "Moderate intensity", "Matige intensiteit", v -> fmtNum(v, 0) + " min");
            g.json(s, "vigorousIntensityMinutes", "Vigorous intensity", "Hoge intensiteit", v -> fmtNum(v, 0) + " min");
            g.fit(fs, 35, "Training stress score", "Training stress score", v -> fmtNum(v, 0));
            g.fit(fs, 36, "Intensity factor", "Intensiteitsfactor", v -> fmtNum(v, 2));
            gs.add(g);

            if (swim) {
                g = new Grp("Strokes", "Slagen");
                Double sr = num(s.get("averageSwimCadence"));
                if (sr != null) g.big(fmtNum(sr, 0) + " /min", t("stroke rate", "slagfrequentie"), "summaryDTO.averageSwimCadence = " + s.get("averageSwimCadence"), "JSON");
                g.json(s, "averageStrokes", "Per length", "Per baan", v -> fmtNum(v, 0));
                g.json(s, "averageSWOLF", "SWOLF", "SWOLF", v -> fmtNum(v, 0));
                g.json(s, "totalNumberOfStrokes", "Total", "Totaal", v -> fmtNum(v, 0));
            } else if (run || !bike && num(s.get("averageRunCadence")) != null) {
                g = new Grp(run ? "Running form" : "Steps", run ? "Loopdynamiek" : "Passen");
                Double cad = num(s.get("averageRunCadence"));
                if (cad != null) g.big(fmtNum(cad, 0) + " spm", t("steps per minute", "passen per minuut"), "summaryDTO.averageRunCadence = " + s.get("averageRunCadence"), "JSON");
                g.fit(fs, 134, "Step length", "Paslengte", v -> fmtNum(v / 1000, 2) + " m");
                g.fit(fs, 89, "Vertical oscillation", "Verticale oscillatie", v -> fmtNum(v / 10, 1) + " cm");
                g.fit(fs, 132, "Vertical ratio", "Verticale verhouding", v -> fmtNum(v, 1) + " %");
                g.fit(fs, 91, "Ground contact", "Grondcontact", v -> fmtNum(v, 0) + " ms");
            } else {
                g = new Grp("Cadence", "Trapfrequentie");
                Double cad = num(s.get("averageBikeCadence"));
                if (cad != null) g.big(fmtNum(cad, 0) + " rpm", t("average", "gemiddeld"), "summaryDTO.averageBikeCadence = " + s.get("averageBikeCadence"), "JSON");
                g.fit(fs, 19, "Highest", "Hoogste", v -> fmtNum(v, 0) + " rpm");
            }
            gs.add(g);

            g = new Grp("Power", "Vermogen");
            Double pw = num(s.get("averagePower"));
            if (pw != null) g.big(fmtNum(pw, 0) + " W", t("average", "gemiddeld"), "summaryDTO.averagePower = " + s.get("averagePower"), "JSON");
            if (!g.json(s, "normalizedPower", "Normalized", "Genormaliseerd", v -> fmtNum(v, 0) + " W")) g.fit(fs, 34, "Normalized", "Genormaliseerd", v -> fmtNum(v, 0) + " W");
            g.fit(fs, 21, "Highest", "Hoogste", v -> fmtNum(v, 0) + " W");
            g.fit(fs, 48, "Work", "Arbeid", v -> fmtNum(v / 1000, 0) + " kJ");
            gs.add(g);

            g = new Grp("Body", "Lichaam");
            Double kcal = num(s.get("calories"));
            if (kcal != null) g.big(fmtNum(kcal, 0) + " kcal", t("burned", "verbruikt"), "summaryDTO.calories = " + s.get("calories"), "JSON");
            g.json(s, "steps", "Steps", "Stappen", v -> fmtNum(v, 0));
            g.json(s, "waterEstimated", "Sweat loss (est.)", "Zweetverlies (schatting)", v -> fmtNum(v / 1000, 1) + " l");
            g.json(s, "differenceBodyBattery", "Body Battery", "Body Battery", v -> (v > 0 ? "+" : "") + fmtNum(v, 0));
            if (!g.json(s, "averageTemperature", "Temperature", "Temperatuur", v -> fmtNum(v, 0) + " °C")) g.fit(fs, 57, "Temperature", "Temperatuur", v -> fmtNum(v, 0) + " °C");
            gs.add(g);

            Map<String, String> files = new HashMap<>();
            files.put("JSON", file);
            if (fitFile != null) files.put("FIT", fitFile);
            srcFiles = files;
            groups(gs.toArray(Grp[]::new));
        }

        /** The file behind each source (JSON, FIT, Wellness) of the groups being written, for their tooltips. */
        Map<String, String> srcFiles = Map.of();

        /** Groups side by side; nothing when none has a value. */
        void groups(Grp... gs) {
            int before = h.length();
            h.append("<div class=\"grps\">");
            int inner = h.length(), n = 0;
            for (Grp g : gs) {
                int l = h.length();
                g.render(h, srcFiles);
                if (h.length() > l) n++;
            }
            if (h.length() == inner) h.setLength(before);
            else {
                // two or three cards share the full width instead of leaving an empty column on the right
                if (n == 2 || n == 3) h.insert(before + "<div class=\"grps".length(), " n" + n);
                h.append("</div>");
            }
        }

        /** A Garmin status word ("PRODUCTIVE_3", "BALANCED", "Above targets") in English and Dutch. */
        static String words(String key) {
            String en = humanize(key.replaceAll("_\\d+$", ""));
            if (en.isEmpty()) return "";
            String nl = switch (en.toLowerCase(Locale.ROOT)) {
                case "productive" -> "Productief";
                case "maintaining" -> "Behouden";
                case "recovery" -> "Herstel";
                case "unproductive" -> "Onproductief";
                case "detraining" -> "Conditieverlies";
                case "peaking" -> "Piek";
                case "overreaching" -> "Overbelasting";
                case "strained" -> "Overbelast";
                case "no status" -> "Geen status";
                case "balanced" -> "In balans";
                case "unbalanced" -> "Uit balans";
                case "low" -> "Laag";
                case "high" -> "Hoog";
                case "very high" -> "Zeer hoog";
                case "optimal" -> "Optimaal";
                case "above targets" -> "Boven de doelen";
                case "below targets" -> "Onder de doelen";
                case "excellent" -> "Uitstekend";
                case "good" -> "Goed";
                case "fair" -> "Redelijk";
                case "poor" -> "Slecht";
                case "well trained" -> "Goed getraind";
                case "trained" -> "Getraind";
                case "intermediate" -> "Gemiddeld";
                default -> en;
            };
            return t(esc(en), nl);
        }

        /** Garmin's training effect message ("HIGHLY_IMPROVING_VO2_MAX_13") in words, in English and Dutch. */
        static String teMessage(String key) {
            String k = key.replaceAll("_\\d+$", "");
            if (k.isEmpty()) return "";
            String[] parts = k.toLowerCase(Locale.ROOT).split("_");
            Map<String, String> nl = Map.ofEntries(Map.entry("no", "geen"), Map.entry("minor", "klein"), Map.entry("some", "enig"),
                    Map.entry("maintaining", "behoudt"), Map.entry("improving", "verbetert"), Map.entry("highly", "sterk"),
                    Map.entry("impacting", "belast"), Map.entry("overreaching", "overbelast"), Map.entry("benefit", "effect"),
                    Map.entry("aerobic", "aeroob"), Map.entry("anaerobic", "anaeroob"), Map.entry("base", "basis"),
                    Map.entry("vo2", "VO₂"), Map.entry("max", "max"), Map.entry("lactate", "lactaat"), Map.entry("threshold", "drempel"),
                    Map.entry("tempo", "tempo"), Map.entry("capacity", "capaciteit"), Map.entry("speed", "snelheid"),
                    Map.entry("and", "en"), Map.entry("recovery", "herstel"), Map.entry("economy", "efficiëntie"));
            StringBuilder en = new StringBuilder(), n = new StringBuilder();
            for (String p : parts) {
                if (en.length() > 0) { en.append(' '); n.append(' '); }
                en.append(p.equals("vo2") ? "VO₂" : p);
                n.append(nl.getOrDefault(p, p));
            }
            en.setCharAt(0, Character.toUpperCase(en.charAt(0)));
            n.setCharAt(0, Character.toUpperCase(n.charAt(0)));
            return t(esc(en.toString()), n.toString());
        }

        /** Garmin's primary benefit ("VO2MAX", "AEROBIC_BASE") in words. */
        static String benefitLabel(String key) {
            return switch (key) {
                case "VO2MAX" -> "VO₂ max";
                case "AEROBIC_BASE" -> t("Base", "Basis");
                case "TEMPO" -> "Tempo";
                case "LACTATE_THRESHOLD" -> t("Threshold", "Drempel");
                case "ANAEROBIC_CAPACITY" -> t("Anaerobic", "Anaeroob");
                case "SPRINT" -> "Sprint";
                case "RECOVERY" -> t("Recovery", "Herstel");
                default -> esc(humanize(key));
            };
        }

        /** One group of {@link #summaryGroups}: a headline value and a list of the others. */
        static final class Grp {
            final String en, nl;
            String big, caption, bigField, bigSrc;
            final List<String[]> rows = new ArrayList<>();

            Grp(String en, String nl) {
                this.en = en;
                this.nl = nl;
            }

            void big(String value, String caption, String field, String src) {
                big = value;
                this.caption = caption;
                bigField = field;
                bigSrc = src;
            }

            void row(String en, String nl, String value, String field, String src) {
                row(en, nl, value, field, src, "");
            }

            /** With a note under the row (Garmin's training effect message). */
            void row(String en, String nl, String value, String field, String src, String note) {
                rows.add(new String[]{t(esc(en), nl), value, field, src, note});
            }

            boolean json(Map<String, Object> s, String key, String en, String nl, java.util.function.DoubleFunction<String> f) {
                Double v = num(s.get(key));
                if (v == null) return false;
                row(en, nl, esc(f.apply(v)), "summaryDTO." + key + " = " + s.get(key), "JSON");
                return true;
            }

            /** A wellness value ({@code prefix} + key in its tooltip); false when the file does not have it. */
            boolean w(Map<String, Object> m, String key, String en, String nl, java.util.function.DoubleFunction<String> f, String prefix) {
                Double v = m == null ? null : num(m.get(key));
                if (v == null) return false;
                row(en, nl, esc(f.apply(v)), prefix + key + " = " + m.get(key), "Wellness");
                return true;
            }

            void fit(FitMessage m, int field, String en, String nl, java.util.function.DoubleFunction<String> f) {
                if (m == null || !m.has(field)) return;
                Double v = m.scaled(field);
                FitProfile.F pf = FitProfile.field(18, field);
                if (v == null || pf == null) return;
                row(en, nl, esc(f.apply(v)), "FIT session." + pf.name() + " = " + m.display(field), "FIT");
            }

            /** The tooltip: the field, and the file it is in. */
            static String tip(String field, String src, Map<String, String> files) {
                String f = src == null ? null : files.get(src);
                return f == null ? field : field + "\n" + src + ": " + f;
            }

            void render(StringBuilder h, Map<String, String> files) {
                if (big == null && rows.isEmpty()) return;
                Set<String> srcs = new LinkedHashSet<>();
                if (bigSrc != null) srcs.add(bigSrc);
                for (String[] r : rows) if (r[3] != null) srcs.add(r[3]);
                h.append("<section class=\"grp\"><h4>").append(t(esc(en), nl));
                // With the sources shown: which files this group comes from.
                if (!srcs.isEmpty()) {
                    h.append("<span class=\"srcs\">");
                    for (String x : srcs) h.append(chip(x));
                    h.append("</span>");
                }
                h.append("</h4>");
                if (big != null) {
                    h.append("<div class=\"big\" title=\"").append(esc(tip(bigField, bigSrc, files))).append("\">").append(big.contains("<") ? big : esc(big)).append("</div>");
                    if (!caption.isEmpty()) h.append("<div class=\"cap\">").append(caption).append("</div>");
                }
                if (!rows.isEmpty()) {
                    h.append(big == null ? "<dl class=\"only\">" : "<dl>");
                    for (String[] r : rows)
                        h.append("<div title=\"").append(esc(tip(r[2], r[3], files))).append("\"><dt>").append(r[0]).append("</dt><dd>").append(r[1])
                                .append(r[3].equals("FIT") ? "<i class=\"fit\">FIT</i>" : "").append("</dd>")
                                .append(r[4].isEmpty() ? "" : "<small class=\"msg\">" + r[4] + "</small>").append("</div>");
                    h.append("</dl>");
                }
                h.append("</section>");
            }
        }

        void jt(Map<String, Object> s, String key, String label, java.util.function.DoubleFunction<String> f) {
            Double v = num(s.get(key));
            if (v == null) return;
            tile(f.apply(v), label, "summaryDTO." + key + " = " + s.get(key), "JSON");
        }

        void fitSessionTiles(Activity a) {
            if (a.fit == null) return;
            FitMessage s = a.fit.first(18);
            if (s == null) return;
            List<String[]> extra = new ArrayList<>();
            // Values the FIT session holds that the Connect summary usually does not expose.
            int[] interesting = {110, 168, 33, 47, 44, 43, 57, 58, 150, 64, 132, 134, 89, 90, 91, 41, 34, 35, 36, 48, 192, 193};
            for (int f : interesting) {
                if (!s.has(f)) continue;
                FitProfile.F pf = FitProfile.field(18, f);
                if (pf == null) continue;
                extra.add(new String[]{s.display(f), humanize(pf.name()), "FIT session." + pf.name()});
            }
            if (extra.isEmpty()) return;
            h.append(srcLine("FIT", a.files.fit.getFileName().toString(), "session message (extra values not in the JSON summary)"));
            tiles(() -> {
                for (String[] e : extra) tile(e[0], e[1], e[2], "FIT");
            });
        }

        void mapBlock(Activity a, int idx) {
            List<double[]> pts = track(a);
            if (pts.isEmpty()) return;
            String src = a.fit != null && !fitTrack(a.fit).isEmpty() ? "FIT" : "GPX";
            Path f = src.equals("FIT") ? a.files.fit : a.files.gpx;
            h.append(srcLine(src, f.getFileName().toString(), src.equals("FIT") ? "record.position_lat / position_long" : "trkpt lat/lon"));
            StringBuilder js = new StringBuilder("[");
            int step = Math.max(1, pts.size() / 2500);
            for (int i = 0; i < pts.size(); i += step) {
                if (js.length() > 1) js.append(',');
                js.append('[').append(fmt6(pts.get(i)[0])).append(',').append(fmt6(pts.get(i)[1])).append(']');
            }
            js.append(']');
            h.append("<div class=\"map\" id=\"map").append(idx).append("\" data-track='").append(js).append("'></div>");
        }

        void activityCharts(Activity a) {
            Series hr = new Series(), speed = new Series(), alt = new Series(), cad = new Series(), pow = new Series(),
                    temp = new Series(), resp = new Series();
            String src;
            String file;
            String sport = a.shownSport();
            boolean swim = sport.contains("swim");
            boolean run = sport.contains("run") || sport.contains("walk") || sport.contains("hik");
            if (a.fit != null && a.fit.count(20) > 0) {
                src = "FIT";
                file = a.files.fit.getFileName().toString();
                for (FitMessage r : a.fit.messages(20)) {
                    Double ts = r.num(253);
                    if (ts == null) continue;
                    long ms = fitInstant(ts).toEpochMilli();
                    hr.add(ms, r.scaled(3));
                    Double sp = r.has(73) ? r.scaled(73) : r.scaled(6);
                    if (sp != null) speed.add(ms, run ? (sp > 0.4 ? 1000 / 60.0 / sp : Double.NaN) : sp * 3.6);
                    alt.add(ms, r.has(78) ? r.scaled(78) : r.scaled(2));
                    Double c = r.scaled(4);
                    if (c != null && r.has(53)) c += r.scaled(53);
                    if (c != null && run) c *= 2;
                    cad.add(ms, c);
                    pow.add(ms, r.scaled(7));
                    temp.add(ms, r.scaled(13));
                    resp.add(ms, r.scaled(108));
                }
            } else if (a.tcx != null) {
                src = "TCX";
                file = a.files.tcx.getFileName().toString();
                for (Element tp : a.tcx.all("Trackpoint")) {
                    String t = Xml.text(tp, "Time");
                    if (t.isEmpty()) continue;
                    long ms = Instant.parse(t).toEpochMilli();
                    Element hrEl = Xml.child(tp, "HeartRateBpm");
                    hr.add(ms, hrEl == null ? null : parseD(Xml.text(hrEl, "Value")));
                    alt.add(ms, parseD(Xml.text(tp, "AltitudeMeters")));
                    Double sp = parseD(Xml.text(tp, "Speed"));
                    if (sp != null) speed.add(ms, run ? (sp > 0.4 ? 1000 / 60.0 / sp : Double.NaN) : sp * 3.6);
                    cad.add(ms, parseD(Xml.text(tp, "Cadence")));
                    pow.add(ms, parseD(Xml.text(tp, "Watts")));
                }
            } else {
                return;
            }
            if (hr.isEmpty() && speed.isEmpty() && alt.isEmpty()) return;
            h.append("<h3>Over time</h3>").append(srcLine(src, file, src.equals("FIT") ? "record messages (one per second)" : "Trackpoints"));
            h.append("<div class=\"charts\">");
            if (!hr.isEmpty()) h.append(lineChart("Heart rate", "bpm", hr, "var(--c-hr)", a.zone, false, 0));
            if (!speed.isEmpty() && !swim) {
                h.append(run ? lineChart("Pace", "min/km", speed.clip(2, 20), "var(--c-speed)", a.zone, true, 2)
                        : lineChart("Speed", "km/h", speed, "var(--c-speed)", a.zone, false, 1));
            }
            if (!alt.isEmpty() && alt.range() > 2) h.append(lineChart("Elevation", "m", alt, "var(--c-alt)", a.zone, false, 0));
            if (!cad.isEmpty() && cad.max() > 0) h.append(lineChart("Cadence", run ? "spm" : swim ? "strokes/min" : "rpm", cad, "var(--c-cad)", a.zone, false, 0));
            if (!pow.isEmpty() && pow.max() > 0) h.append(lineChart("Power", "W", pow, "var(--c-pow)", a.zone, false, 0));
            if (!resp.isEmpty()) h.append(lineChart("Respiration", "brpm", resp, "var(--c-resp)", a.zone, false, 1));
            if (!temp.isEmpty()) h.append(lineChart("Temperature (device)", "°C", temp, "var(--c-temp)", a.zone, false, 0));
            h.append("</div>");
        }

        void hrZones(Activity a) {
            if (a.fit == null) return;
            FitMessage tz = null;
            for (FitMessage m : a.fit.messages(216)) {
                if (Double.valueOf(18).equals(m.num(0)) && m.has(2)) tz = m;
            }
            if (tz == null) return;
            double[] secs = tz.scaledArray(2);
            double[] bounds = tz.scaledArray(6);
            if (secs == null) return;
            double total = 0;
            for (double v : secs) total += v;
            if (total <= 0) return;
            h.append("<h3>Heart-rate zones</h3>").append(srcLine("FIT", a.files.fit.getFileName().toString(),
                    "time_in_zone message for the session" + (tz.has(11) ? " · max HR " + tz.display(11) : "")
                            + (tz.has(12) ? " · resting HR " + tz.display(12) : "")
                            + (tz.has(10) ? " · zones based on " + tz.display(10) : "")));
            h.append("<div class=\"zones\">");
            String[] colors = {"#9aa5b1", "#5aa9e6", "#4cbb6c", "#f2c14e", "#f08a4b", "#e5484d"};
            for (int i = 0; i < secs.length; i++) {
                String range;
                if (bounds != null && i < bounds.length) {
                    double lo = i == 0 ? 0 : bounds[i - 1] + 1;
                    range = i == 0 ? "< " + fmtNum(bounds[0], 0) : fmtNum(lo, 0) + "–" + fmtNum(bounds[i], 0);
                } else if (bounds != null && i == bounds.length) {
                    range = "> " + fmtNum(bounds[bounds.length - 1], 0);
                } else range = "";
                double pct = secs[i] * 100 / total;
                h.append("<div class=\"zone\"><span class=\"zl\">Zone ").append(i).append(" <small>").append(range)
                        .append(range.isEmpty() ? "" : " bpm").append("</small></span><span class=\"bar\"><span style=\"width:")
                        .append(fmtNum(pct, 1).replace(',', '.')).append("%;background:").append(colors[Math.min(i, colors.length - 1)])
                        .append("\"></span></span><span class=\"zv\">").append(fmtDur(secs[i])).append(" · ")
                        .append(fmtNum(pct, 0)).append("%</span></div>");
            }
            h.append("</div>");
        }

        void laps(Activity a) {
            if (a.fit == null || a.fit.count(19) == 0) return;
            String sport = a.shownSport();
            boolean swim = sport.contains("swim");
            boolean run = sport.contains("run") || sport.contains("walk") || sport.contains("hik");
            List<FitMessage> laps = a.fit.messages(19);
            h.append("<h3>Laps (").append(laps.size()).append(")</h3>")
                    .append(srcLine("FIT", a.files.fit.getFileName().toString(), "lap messages"));
            Map<Integer, SwimCorrection.Lap> fixed = new HashMap<>();
            if (swim && a.correction != null) a.correction.laps().forEach(cl -> fixed.put(cl.lap(), cl));
            boolean corr = !fixed.isEmpty();
            h.append("<div class=\"scroll\"><table><thead><tr><th>#</th><th>Start</th><th>Distance</th>")
                    .append(corr ? "<th title=\"Recounted from strokes per length where the watch's turn detection looks off\" data-nl-title=\"Herteld uit de slagen per baan waar de keerpuntdetectie van het horloge niet klopt\">Corrected</th>" : "")
                    .append("<th>Time</th><th>")
                    .append(run || swim ? "Pace" : "Speed").append("</th><th>Avg HR</th><th>Max HR</th><th>Cadence</th><th>Ascent</th><th>Calories</th>")
                    .append(swim ? "<th>Lengths</th><th>Stroke</th>" : "").append("<th>Intensity</th><th>Trigger</th></tr></thead><tbody>");
            List<FitMessage> lens = a.fit.messages(101);
            double pool = poolLength(a);
            int cols = (swim ? 14 : 12) + (corr ? 1 : 0);
            int n = 1;
            for (FitMessage l : laps) {
                // A swim lap points at its pool lengths through first_length_index + num_lengths.
                Double first = l.num(35), count = l.num(32);
                List<FitMessage> own = swim && first != null && count != null && count > 0 && first + count <= lens.size()
                        ? lens.subList(first.intValue(), first.intValue() + count.intValue()) : List.of();
                Double dist = l.scaled(9);
                Double time = l.scaled(8);
                // Derive speed from distance / timer time: the watch's own avg-speed field is occasionally
                // off (e.g. a factor 10 on a long swim lap), while it otherwise equals this ratio.
                // (Double) keeps the conditional boxed: a primitive branch would unbox a missing (null) speed.
                Double sp = dist != null && time != null && dist > 0 && time > 0 ? (Double) (dist / time)
                        : l.has(110) ? l.scaled(110) : l.scaled(13);
                Double start = l.num(2);
                int lapNo = n++;
                h.append(own.isEmpty() ? "<tr><td>" : "<tr class=\"has-sub\" onclick=\"toggleSub(this)\" title=\"Show this lap's lengths\" data-nl-title=\"Toon de banen van deze ronde\"><td>")
                        .append(lapNo).append("</td><td>")
                        .append(start == null ? "" : HMS.format(fitInstant(start).atZone(a.zone)))
                        .append(dist == null ? "</td><td class=\"num\">" : "</td><td class=\"num\" data-value=\"" + dist + "\">" + fmtDist(dist)).append("</td>");
                if (corr) {
                    SwimCorrection.Lap cl = fixed.get(lapNo);
                    if (cl == null) h.append("<td class=\"num\"></td>");
                    else {
                        double cd = cl.lengths() * a.correction.pool();
                        h.append("<td class=\"num").append(cl.recounted() ? " fixed" : "").append("\" data-value=\"").append(cd).append("\" title=\"")
                                .append(cl.recounted()
                                        ? fmtNum(cl.strokes(), 0) + " strokes ÷ " + fmtNum(a.correction.strokesPerLength(), 1) + " per length = "
                                          + cl.lengths() + " lengths (watch: " + cl.garminLengths() + ")"
                                        : fmtNum(cl.strokes() / cl.garminLengths(), 1) + " strokes per length: within "
                                          + fmtNum(SwimCorrection.TOLERANCE * 100, 0) + "%, kept as recorded")
                                .append("\" data-nl-title=\"")
                                .append(cl.recounted()
                                        ? fmtNum(cl.strokes(), 0) + " slagen ÷ " + fmtNum(a.correction.strokesPerLength(), 1) + " per baan = "
                                          + cl.lengths() + " banen (horloge: " + cl.garminLengths() + ")"
                                        : fmtNum(cl.strokes() / cl.garminLengths(), 1) + " slagen per baan: binnen "
                                          + fmtNum(SwimCorrection.TOLERANCE * 100, 0) + "%, behouden zoals opgenomen")
                                .append("\">").append(fmtDist(cd)).append("</td>");
                    }
                }
                h.append("<td class=\"num\">")
                        .append(time == null ? "" : fmtDur(time)).append("</td><td class=\"num\">")
                        .append(sp == null || sp == 0 ? "" : run || swim ? fmtPace(sp, swim) : fmtNum(sp * 3.6, 1) + " km/h")
                        .append("</td><td class=\"num\">").append(l.display(15)).append("</td><td class=\"num\">").append(l.display(16))
                        .append("</td><td class=\"num\">").append(run && l.scaled(17) != null ? fmtNum(l.scaled(17) * 2, 0) + " spm" : l.display(17))
                        .append("</td><td class=\"num\">").append(l.display(21))
                        .append("</td><td class=\"num\">").append(l.display(11)).append("</td>");
                if (swim) h.append("<td class=\"num\">").append(l.display(40)).append(own.isEmpty() ? "" : " <span class=\"caret\">▸</span>")
                        .append("</td><td>").append(l.display(38)).append("</td>");
                h.append("<td>").append(l.display(23)).append("</td><td>").append(l.display(24)).append("</td></tr>");
                if (!own.isEmpty()) {
                    h.append("<tr class=\"sub\" hidden><td colspan=\"").append(cols).append("\">");
                    lengthsTable(a, own, first.intValue() + 1, pool);
                    h.append("</td></tr>");
                }
            }
            h.append("</tbody></table></div>");
        }

        void swimLengths(Activity a) {
            if (a.fit == null || a.fit.count(101) == 0) return;
            List<FitMessage> lens = a.fit.messages(101);
            double pool = poolLength(a);
            h.append("<h3>Pool lengths (").append(lens.size()).append(")</h3>")
                    .append(srcLine("FIT", a.files.fit.getFileName().toString(), "length messages · pool " + fmtNum(pool, 0) + " m"));
            // Compact chart of time per active length.
            Series per = new Series();
            for (FitMessage l : lens) {
                if (!Double.valueOf(1).equals(l.num(12))) continue;
                Double ts = l.num(2);
                Double t = l.scaled(4);
                if (ts != null && t != null) per.add(fitInstant(ts).toEpochMilli(), t);
            }
            if (!per.isEmpty()) h.append("<div class=\"charts\">").append(lineChart("Seconds per active length", "s", per, "var(--c-speed)", a.zone, false, 1)).append("</div>");
            h.append("<details><summary>Show all lengths</summary>");
            lengthsTable(a, lens, 1, pool);
            h.append("</details>");
        }

        private static double poolLength(Activity a) {
            Double p = Optional.ofNullable(a.fit.first(18)).map(s -> s.scaled(44)).orElse(null);
            return p == null || p <= 0 ? 25.0 : p;
        }

        /** One row per pool length; {@code n} is the number of the first one in the whole swim. */
        private void lengthsTable(Activity a, List<FitMessage> lens, int n, double pool) {
            // Running totals over the whole swim, so a lap's sub-table continues where the previous lap ended.
            List<FitMessage> all = a.fit.messages(101);
            FitMessage session = a.fit.first(18);
            Double t0 = session != null && session.num(2) != null ? session.num(2) : all.isEmpty() ? null : all.getFirst().num(2);
            double[] garminCum = new double[all.size()];
            for (int i = 0, k = 0; i < all.size(); i++) {
                if (Double.valueOf(1).equals(all.get(i).num(12))) k++;
                garminCum[i] = k * pool;
            }
            double[] corrCum = a.correction != null && a.correction.laps().stream().anyMatch(SwimCorrection.Lap::recounted)
                    && a.correction.cumulative().length == all.size() ? a.correction.cumulative() : null;
            h.append("<div class=\"scroll\"><table><thead><tr><th>#</th><th>Start</th>")
                    .append("<th title=\"Time since the start of the swim, at the end of this length\" data-nl-title=\"Tijd sinds de start van de zwembeurt, aan het einde van deze baan\">Timer</th>")
                    .append("<th title=\"Distance after this length, as counted by the watch\" data-nl-title=\"Afstand na deze baan, zoals het horloge telde\">Distance</th>")
                    .append(corrCum != null ? "<th title=\"Distance after this length, recounted from the strokes\" data-nl-title=\"Afstand na deze baan, herteld uit de slagen\">Corrected</th>" : "")
                    .append("<th>Type</th><th>Stroke</th><th>Time</th><th>Strokes</th><th>SWOLF</th><th>Pace /100m</th><th>Stroke rate</th></tr></thead><tbody>");
            for (FitMessage l : lens) {
                int idx = n - 1;
                Double t = l.scaled(4);
                Double strokes = l.scaled(5);
                Double start = l.num(2);
                Double elapsed = l.scaled(3);
                boolean active = Double.valueOf(1).equals(l.num(12));
                Double timer = t0 != null && start != null ? start - t0 + (elapsed != null ? elapsed : t != null ? t : 0) : null;
                h.append("<tr").append(active ? "" : " class=\"rest\"").append("><td>").append(n++).append("</td><td>")
                        .append(start == null ? "" : HMS.format(fitInstant(start).atZone(a.zone))).append("</td><td class=\"num\">")
                        .append(timer == null ? "" : fmtDur(timer)).append("</td><td class=\"num\">")
                        .append(idx < garminCum.length ? fmtNum(garminCum[idx], 0) + " m" : "").append("</td>");
                if (corrCum != null) h.append("<td class=\"num corr\">").append(idx < corrCum.length ? "≈ " + fmtNum(corrCum[idx], 0) + " m" : "").append("</td>");
                h.append("<td>")
                        .append(l.display(12)).append("</td><td>").append(active ? l.display(7) : "").append("</td><td class=\"num\">")
                        .append(t == null ? "" : fmtDur(t)).append("</td><td class=\"num\">").append(active ? l.display(5) : "")
                        .append("</td><td class=\"num\">").append(active && t != null && strokes != null ? fmtNum(t + strokes, 0) : "")
                        .append("</td><td class=\"num\">").append(active && t != null ? fmtDur(t * 100 / pool) : "")
                        .append("</td><td class=\"num\">").append(active ? l.display(9) : "").append("</td></tr>");
            }
            h.append("</tbody></table></div>");
        }

        void devices(Activity a) {
            if (a.fit == null) return;
            List<FitMessage> devs = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (FitMessage d : a.fit.messages(23)) {
                String key = d.display(0) + "|" + d.display(3) + "|" + d.display(1) + "|" + d.display(21);
                if (seen.add(key)) devs.add(d);
            }
            FitMessage fid = a.fit.first(0);
            if (devs.isEmpty() && fid == null) return;
            h.append("<h3>Devices &amp; sensors</h3>").append(srcLine("FIT", a.files.fit.getFileName().toString(), "file_id and device_info messages"));
            if (fid != null) {
                h.append("<p>File created ").append(fid.display(4)).append(" by ").append(fid.display(1)).append(" product ")
                        .append(fid.display(2)).append(fid.has(8) ? " (" + esc(fid.display(8)) + ")" : "")
                        .append(fid.has(3) ? ", serial " + fid.display(3) : "").append(".</p>");
            }
            if (devs.isEmpty()) return;
            h.append("<div class=\"scroll\"><table><thead><tr><th>Index</th><th>Type</th><th>Manufacturer</th><th>Product</th><th>Serial</th><th>Software</th><th>Source</th><th>Battery</th></tr></thead><tbody>");
            for (FitMessage d : devs) {
                String battery = d.has(32) ? d.display(32) : d.has(11) ? d.display(11) : "";
                if (d.has(10)) battery += (battery.isEmpty() ? "" : " · ") + d.display(10);
                h.append("<tr><td>").append(d.display(0)).append("</td><td>").append(esc(deviceType(d))).append("</td><td>")
                        .append(d.display(2)).append("</td><td>").append(d.has(27) ? esc(d.display(27)) : d.display(4))
                        .append("</td><td>").append(d.has(3) ? d.display(3) : d.display(21)).append("</td><td>").append(d.display(5))
                        .append("</td><td>").append(d.display(25)).append("</td><td>").append(esc(battery)).append("</td></tr>");
            }
            h.append("</tbody></table></div>");
        }

        String deviceType(FitMessage d) {
            Double t = d.num(1);
            if (t == null) return "";
            Map<Integer, String> m = Double.valueOf(5).equals(d.num(25)) ? FitProfile.LOCAL_DEVICE_TYPE : FitProfile.ANTPLUS_DEVICE_TYPE;
            return humanize(m.getOrDefault(t.intValue(), "type " + t.intValue()));
        }

        void events(Activity a) {
            if (a.fit == null || a.fit.count(21) == 0) return;
            List<FitMessage> ev = a.fit.messages(21);
            h.append("<details><summary>Events (").append(ev.size()).append(") ").append(chip("FIT")).append("</summary><div class=\"scroll\"><table><thead><tr><th>Time</th><th>Event</th><th>Type</th><th>Data</th></tr></thead><tbody>");
            for (FitMessage e : ev) {
                Double ts = e.num(253);
                h.append("<tr><td>").append(ts == null ? "" : HMS.format(fitInstant(ts).atZone(a.zone))).append("</td><td>")
                        .append(esc(humanize(e.display(0)))).append("</td><td>").append(esc(humanize(e.display(1))))
                        .append("</td><td>").append(e.display(3)).append("</td></tr>");
            }
            h.append("</tbody></table></div></details>");
        }

        void fitAll(Activity a) {
            FitFile f = a.fit;
            h.append("<p class=\"muted\">FIT protocol ").append(f.protocol).append(", profile ").append(f.profile / 100.0)
                    .append(", ").append(f.messages.size()).append(" messages, ").append(f.developerFields.size())
                    .append(" developer fields. Names and units follow the Garmin FIT SDK profile; fields marked <i>#n</i> are not in the public profile (Garmin-internal).</p>");
            Map<Integer, List<FitMessage>> byType = new TreeMap<>();
            for (FitMessage m : f.messages) byType.computeIfAbsent(m.global, k -> new ArrayList<>()).add(m);
            for (var e : byType.entrySet()) {
                List<FitMessage> list = e.getValue();
                String name = FitProfile.MESG_NAMES.getOrDefault(e.getKey(), "#" + e.getKey());
                h.append("<details class=\"inner\"><summary><b>").append(esc(name)).append("</b> <span class=\"muted\">× ")
                        .append(list.size()).append("</span></summary>");
                Set<String> cols = new LinkedHashSet<>();
                Map<String, Integer> colNums = new HashMap<>();
                for (FitMessage m : list) {
                    for (int fn : m.fields.keySet()) {
                        FitProfile.F pf = FitProfile.field(m.global, fn);
                        String c = pf == null ? "#" + fn : pf.name();
                        cols.add(c);
                        colNums.put(c, fn);
                    }
                    cols.addAll(m.dev.keySet());
                }
                int limit = e.getKey() == 20 ? 20 : 200;
                if (list.size() > limit) {
                    h.append("<p class=\"muted\">Showing ").append(limit).append(" of ").append(list.size())
                            .append(e.getKey() == 20 ? " (the full series is charted above)" : "").append(".</p>");
                }
                h.append("<div class=\"scroll\"><table class=\"dense\"><thead><tr>");
                for (String c : cols) h.append("<th>").append(esc(c)).append("</th>");
                h.append("</tr></thead><tbody>");
                int stride = Math.max(1, list.size() / limit);
                int shown = 0;
                for (int i = 0; i < list.size() && shown < limit; i += stride, shown++) {
                    FitMessage m = list.get(i);
                    h.append("<tr>");
                    for (String c : cols) {
                        String v;
                        if (m.dev.containsKey(c)) v = Objects2.toStr(m.dev.get(c));
                        else {
                            Integer fn = colNums.get(c);
                            v = fn != null && m.has(fn) ? m.display(fn) : "";
                        }
                        h.append("<td>").append(esc(v)).append("</td>");
                    }
                    h.append("</tr>");
                }
                h.append("</tbody></table></div></details>");
            }
        }

        void tcxDetails(Xml x) {
            Element act = x.first("Activity");
            if (act != null) {
                h.append("<p>Sport: <b>").append(esc(act.getAttribute("Sport"))).append("</b> · Id ").append(esc(Xml.text(act, "Id"))).append("</p>");
            }
            Element creator = x.first("Creator");
            if (creator != null) {
                Element v = Xml.child(creator, "Version");
                h.append("<p>Creator: <b>").append(esc(Xml.text(creator, "Name"))).append("</b>, unit id ")
                        .append(esc(Xml.text(creator, "UnitId"))).append(", product id ").append(esc(Xml.text(creator, "ProductID")));
                if (v != null) h.append(", firmware ").append(esc(Xml.text(v, "VersionMajor") + "." + Xml.text(v, "VersionMinor")));
                h.append("</p>");
            }
            Element author = x.first("Author");
            if (author != null) {
                h.append("<p>Exported by: ").append(esc(Xml.text(author, "Name"))).append(", part number ")
                        .append(esc(Xml.text(author, "PartNumber"))).append(", language ").append(esc(Xml.text(author, "LangID"))).append("</p>");
            }
            List<Element> laps = x.all("Lap");
            h.append("<div class=\"scroll\"><table><thead><tr><th>#</th><th>Start</th><th>Time</th><th>Distance</th><th>Max speed</th><th>Calories</th><th>Avg HR</th><th>Max HR</th><th>Intensity</th><th>Trigger</th><th>Cadence</th><th>Avg speed (ext)</th><th>Trackpoints</th></tr></thead><tbody>");
            int n = 1;
            for (Element l : laps) {
                Element ahr = Xml.child(l, "AverageHeartRateBpm");
                Element mhr = Xml.child(l, "MaximumHeartRateBpm");
                Double t = parseD(Xml.text(l, "TotalTimeSeconds"));
                Double d = parseD(Xml.text(l, "DistanceMeters"));
                Double ms = parseD(Xml.text(l, "MaximumSpeed"));
                Double as = parseD(Xml.textDeep(l, "AvgSpeed"));
                h.append("<tr><td>").append(n++).append("</td><td>").append(esc(l.getAttribute("StartTime"))).append("</td><td class=\"num\">")
                        .append(t == null ? "" : fmtDur(t)).append("</td><td class=\"num\">").append(d == null ? "" : fmtDist(d))
                        .append("</td><td class=\"num\">").append(ms == null ? "" : fmtNum(ms * 3.6, 1) + " km/h").append("</td><td class=\"num\">")
                        .append(esc(Xml.text(l, "Calories"))).append("</td><td class=\"num\">").append(ahr == null ? "" : esc(Xml.text(ahr, "Value")))
                        .append("</td><td class=\"num\">").append(mhr == null ? "" : esc(Xml.text(mhr, "Value"))).append("</td><td>")
                        .append(esc(Xml.text(l, "Intensity"))).append("</td><td>").append(esc(Xml.text(l, "TriggerMethod"))).append("</td><td class=\"num\">")
                        .append(esc(Xml.text(l, "Cadence"))).append("</td><td class=\"num\">").append(as == null ? "" : fmtNum(as * 3.6, 1) + " km/h")
                        .append("</td><td class=\"num\">").append(l.getElementsByTagNameNS("*", "Trackpoint").getLength()).append("</td></tr>");
            }
            h.append("</tbody></table></div>");
            h.append("<p class=\"muted\">").append(esc(tcxSummary(x))).append("</p>");
        }

        void gpxDetails(Xml x) {
            Element root = x.doc.getDocumentElement();
            h.append("<p>Creator: <b>").append(esc(root.getAttribute("creator"))).append("</b>, GPX ").append(esc(root.getAttribute("version")));
            Element meta = x.first("metadata");
            if (meta != null) h.append(", metadata time ").append(esc(Xml.text(meta, "time")));
            h.append("</p>");
            for (Element trk : x.all("trk")) {
                h.append("<p>Track <b>").append(esc(Xml.text(trk, "name"))).append("</b>, type ").append(esc(Xml.text(trk, "type"))).append("</p>");
            }
            h.append("<p class=\"muted\">").append(esc(gpxSummary(x))).append("</p>");
        }

        // ---- wellness

        void wellness() {
            Map<String, Object> w = day.wellness;
            String file = day.wellnessFile.getFileName().toString();
            ZoneId zone = ZoneId.systemDefault();
            h.append("<section class=\"card\" id=\"wellness\"><h2>❤ Health &amp; wellness</h2>");
            h.append(srcLine("Wellness", file, "Garmin Connect daily snapshot (" + day.wellnessFile + ")"));
            srcFiles = Map.of("Wellness", file);

            Map<String, Object> ds = asMap(w.get("dailySummary"));
            if (ds != null) {
                h.append("<h3>Day summary</h3>");
                Grp mv = new Grp("Moving", "Beweging");
                Double steps = num(ds.get("totalSteps")), stepGoal = num(ds.get("dailyStepGoal"));
                if (steps != null) mv.big(fmtNum(steps, 0), t("steps", "stappen") + (stepGoal == null ? "" : " · " + t("goal ", "doel ") + fmtNum(stepGoal, 0)),
                        "dailySummary.totalSteps", "Wellness");
                mv.w(ds, "totalDistanceMeters", "Distance", "Afstand", v -> fmtDist(v), "dailySummary.");
                mv.w(ds, "floorsAscended", "Floors up", "Verdiepingen op", v -> fmtNum(v, 0) + goal(ds, "userFloorsAscendedGoal"), "dailySummary.");
                mv.w(ds, "floorsDescended", "Floors down", "Verdiepingen af", v -> fmtNum(v, 0), "dailySummary.");
                mv.w(ds, "moderateIntensityMinutes", "Moderate intensity", "Matige intensiteit", v -> fmtNum(v, 0) + " min", "dailySummary.");
                mv.w(ds, "vigorousIntensityMinutes", "Vigorous intensity", "Hoge intensiteit", v -> fmtNum(v, 0) + " min", "dailySummary.");

                Grp kc = new Grp("Calories", "Calorieën");
                Double kcal = num(ds.get("totalKilocalories"));
                if (kcal != null) kc.big(fmtNum(kcal, 0) + " kcal", t("burned in total", "in totaal verbruikt"), "dailySummary.totalKilocalories", "Wellness");
                kc.w(ds, "activeKilocalories", "Active", "Actief", v -> fmtNum(v, 0) + " kcal", "dailySummary.");
                kc.w(ds, "bmrKilocalories", "At rest (BMR)", "In rust (BMR)", v -> fmtNum(v, 0) + " kcal", "dailySummary.");

                Grp hr = new Grp("Heart and breathing", "Hart en ademhaling");
                Double rhr = num(ds.get("restingHeartRate")), rhr7 = num(ds.get("lastSevenDaysAvgRestingHeartRate"));
                if (rhr != null) hr.big(fmtNum(rhr, 0) + " bpm", t("resting", "in rust") + (rhr7 == null ? "" : " · " + t("7-day avg ", "gem. 7 dagen ") + fmtNum(rhr7, 0)),
                        "dailySummary.restingHeartRate", "Wellness");
                hr.w(ds, "minHeartRate", "Lowest", "Laagste", v -> fmtNum(v, 0) + " bpm", "dailySummary.");
                hr.w(ds, "maxHeartRate", "Highest", "Hoogste", v -> fmtNum(v, 0) + " bpm", "dailySummary.");
                hr.w(ds, "avgWakingRespirationValue", "Breathing (awake)", "Ademhaling (wakker)", v -> fmtNum(v, 0) + " brpm", "dailySummary.");
                hr.w(ds, "averageSpo2", "Avg SpO₂", "Gem. SpO₂", v -> fmtNum(v, 0) + " %", "dailySummary.");
                hr.w(ds, "lowestSpo2", "Lowest SpO₂", "Laagste SpO₂", v -> fmtNum(v, 0) + " %", "dailySummary.");

                Grp st = new Grp("Stress and Body Battery", "Stress en Body Battery");
                Double stress = num(ds.get("averageStressLevel")), maxStress = num(ds.get("maxStressLevel"));
                if (stress != null) st.big(fmtNum(stress, 0), t("average stress", "gemiddelde stress") + (maxStress == null ? "" : " · max " + fmtNum(maxStress, 0)),
                        "dailySummary.averageStressLevel", "Wellness");
                Double bbHi = num(ds.get("bodyBatteryHighestValue")), bbLo = num(ds.get("bodyBatteryLowestValue"));
                if (bbHi != null && bbLo != null) st.row("Body Battery", "Body Battery", fmtNum(bbLo, 0) + " – " + fmtNum(bbHi, 0),
                        "dailySummary.bodyBatteryLowestValue, bodyBatteryHighestValue", "Wellness");
                st.w(ds, "bodyBatteryAtWakeTime", "At wake-up", "Bij ontwaken", v -> fmtNum(v, 0), "dailySummary.");
                st.w(ds, "bodyBatteryChargedValue", "Charged", "Opgeladen", v -> "+" + fmtNum(v, 0), "dailySummary.");
                st.w(ds, "bodyBatteryDrainedValue", "Drained", "Verbruikt", v -> "−" + fmtNum(v, 0), "dailySummary.");

                Grp tm = new Grp("The day's hours", "De uren van de dag");
                tm.w(ds, "highlyActiveSeconds", "Highly active", "Zeer actief", v -> fmtDur(v), "dailySummary.");
                tm.w(ds, "activeSeconds", "Active", "Actief", v -> fmtDur(v), "dailySummary.");
                tm.w(ds, "sedentarySeconds", "Sedentary", "Inactief", v -> fmtDur(v), "dailySummary.");
                tm.w(ds, "sleepingSeconds", "Sleeping", "Slapen", v -> fmtDur(v), "dailySummary.");
                groups(mv, kc, hr, st, tm);
                String fb = str(at(ds, "bodyBatteryDynamicFeedbackEvent", "feedbackLongType"));
                if (!fb.isEmpty()) h.append("<p class=\"note\">").append(t("Body battery feedback:", "Body Battery-feedback:")).append(" ").append(esc(humanize(fb))).append("</p>");
            }

            sleep(w, zone);
            // Recovery and training right after the night; the charts through the day come after.
            hrv(w, zone);
            readiness(w);
            training(w);

            Series hrS = pairs(at(w, "heartRate", "heartRateValues"), 1);
            Series stress = pairs(at(w, "stress", "stressValuesArray"), 1).positiveOnly();
            Series bb = pairs(at(w, "stress", "bodyBatteryValuesArray"), 2);
            Series resp = pairs(at(w, "respiration", "respirationValuesArray"), 1).positiveOnly();
            if (!hrS.isEmpty() || !stress.isEmpty() || !bb.isEmpty() || !resp.isEmpty()) {
                h.append("<h3>Through the day</h3><div class=\"charts\">");
                if (!hrS.isEmpty()) h.append(lineChart("Heart rate", "bpm", hrS, "var(--c-hr)", zone, false, 0, "heartRate.heartRateValues"));
                if (!stress.isEmpty()) h.append(lineChart("Stress", "level 0–100", stress, "var(--c-stress)", zone, false, 0, "stress.stressValuesArray"));
                if (!bb.isEmpty()) h.append(lineChart("Body battery", "level", bb, "var(--c-bb)", zone, false, 0, "stress.bodyBatteryValuesArray"));
                if (!resp.isEmpty()) h.append(lineChart("Respiration", "breaths/min", resp, "var(--c-resp)", zone, false, 1, "respiration.respirationValuesArray"));
                h.append("</div>");
            }

            Map<String, Object> stressM = asMap(ds);
            if (stressM != null && num(stressM.get("restStressDuration")) != null) {
                h.append("<h3>Stress breakdown</h3><div class=\"zones\">");
                String[][] parts = {{"restStressDuration", "Rest", "#5aa9e6"}, {"lowStressDuration", "Low", "#f2c14e"},
                        {"mediumStressDuration", "Medium", "#f08a4b"}, {"highStressDuration", "High", "#e5484d"},
                        {"activityStressDuration", "Activity", "#9aa5b1"}, {"uncategorizedStressDuration", "Not measured", "#cfd6dd"}};
                double total = 0;
                for (String[] p : parts) total += numOr(stressM.get(p[0]), 0);
                for (String[] p : parts) {
                    double v = numOr(stressM.get(p[0]), 0);
                    zoneBar(p[1], v, total, p[2], "dailySummary." + p[0]);
                }
                h.append("</div>");
            }

            bodyBatteryEvents(w, zone);

            Series im = pairs(at(w, "intensityMinutes", "imValuesArray"), 1);
            if (!im.isEmpty()) {
                h.append("<h3>Intensity minutes</h3>");
                Map<String, Object> m = asMap(w.get("intensityMinutes"));
                Grp wk = new Grp("This week", "Deze week");
                Double tot = m == null ? null : num(m.get("weeklyTotal")), wg = m == null ? null : num(m.get("weekGoal"));
                if (tot != null) wk.big(fmtNum(tot, 0) + " min", t("intensity minutes", "intensiteitsminuten") + (wg == null ? "" : " · " + t("goal ", "doel ") + fmtNum(wg, 0)),
                        "intensityMinutes.weeklyTotal = " + tot, "Wellness");
                wk.w(m, "weeklyModerate", "Moderate", "Matig", v -> fmtNum(v, 0) + " min", "intensityMinutes.");
                wk.w(m, "weeklyVigorous", "Vigorous", "Intensief", v -> fmtNum(v, 0) + " min", "intensityMinutes.");
                h.append("<div class=\"pair\">");
                groups(wk);
                h.append("<div class=\"charts\">").append(lineChart("Intensity minutes per 15 min", "min", im, "var(--c-cad)", zone, false, 0, "intensityMinutes.imValuesArray")).append("</div></div>");
            }

            h.append("<h3>Everything in the file</h3>");
            for (var e : w.entrySet()) {
                Object v = e.getValue();
                if (v == null || v instanceof List<?> l && l.isEmpty()) continue;
                if (!(v instanceof Map || v instanceof List)) continue;
                boolean staleVo2 = e.getKey().equals("vo2max") && vo2maxEntries(w).stream().anyMatch(Vo2Entry::stale);
                details(humanize(e.getKey()) + (staleVo2 ? " — ⚠ not from this day (latest value at download time)" : ""),
                        "Wellness", file + " → " + e.getKey(), () -> tree(v, 0));
            }
            List<String> empty = new ArrayList<>();
            for (var e : w.entrySet()) {
                if (e.getValue() == null || e.getValue() instanceof List<?> l && l.isEmpty()) empty.add(humanize(e.getKey()));
            }
            if (!empty.isEmpty()) h.append("<p class=\"muted\">").append(t("No data in this snapshot for:", "Geen gegevens in deze momentopname voor:")).append(" ").append(esc(String.join(", ", empty))).append(".</p>");
            h.append("</section>");
        }

        void sleep(Map<String, Object> w, ZoneId zone) {
            Map<String, Object> d = asMap(at(w, "sleep", "dailySleepDTO"));
            if (d == null || num(d.get("sleepTimeSeconds")) == null) return;
            h.append("<h3>Sleep</h3>");
            Grp sc = new Grp("Sleep score", "Slaapscore");
            Double score = num(at(d, "sleepScores", "overall", "value"));
            if (score != null) sc.big(fmtNum(score, 0), words(str(at(d, "sleepScores", "overall", "qualifierKey"))), "sleep.dailySleepDTO.sleepScores.overall", "Wellness");
            Double need = num(at(d, "sleepNeed", "actual"));
            if (need != null) sc.row("Sleep need", "Slaapbehoefte", esc(fmtDur(need * 60)), "sleep.dailySleepDTO.sleepNeed.actual (minutes)", "Wellness");
            Map<String, Object> sl = asMap(w.get("sleep"));
            sc.w(sl, "bodyBatteryChange", "Body Battery gained", "Body Battery gewonnen", v -> "+" + fmtNum(v, 0), "sleep.");

            Grp ph = new Grp("Asleep", "Geslapen");
            Double total = num(d.get("sleepTimeSeconds"));
            Double s0 = num(d.get("sleepStartTimestampGMT")), e0 = num(d.get("sleepEndTimestampGMT"));
            if (total != null) ph.big(fmtDur(total), s0 != null && e0 != null ? HM.format(Instant.ofEpochMilli(s0.longValue()).atZone(zone)) + " – "
                    + HM.format(Instant.ofEpochMilli(e0.longValue()).atZone(zone)) : "", "sleep.dailySleepDTO.sleepTimeSeconds", "Wellness");
            ph.w(d, "deepSleepSeconds", "Deep", "Diep", v -> fmtDur(v) + pctOf(v, d), "sleep.dailySleepDTO.");
            ph.w(d, "lightSleepSeconds", "Light", "Licht", v -> fmtDur(v) + pctOf(v, d), "sleep.dailySleepDTO.");
            ph.w(d, "remSleepSeconds", "REM", "REM", v -> fmtDur(v) + pctOf(v, d), "sleep.dailySleepDTO.");
            ph.w(d, "awakeSleepSeconds", "Awake", "Wakker", v -> fmtDur(v), "sleep.dailySleepDTO.");
            ph.w(d, "awakeCount", "Times awake", "Keren wakker", v -> fmtNum(v, 0), "sleep.dailySleepDTO.");
            ph.w(sl, "restlessMomentsCount", "Restless moments", "Onrustige momenten", v -> fmtNum(v, 0), "sleep.");

            Grp bd = new Grp("Body during sleep", "Lichaam tijdens de slaap");
            Double avgHr = num(d.get("avgHeartRate"));
            if (avgHr != null) bd.big(fmtNum(avgHr, 0) + " bpm", t("average heart rate", "gemiddelde hartslag"), "sleep.dailySleepDTO.avgHeartRate", "Wellness");
            // Overnight HRV is the heart-rate variability section's headline, right below.
            if (num(at(w, "hrv", "hrvSummary", "lastNightAvg")) == null) bd.w(sl, "avgOvernightHrv", "HRV", "HRV", v -> fmtNum(v, 0) + " ms", "sleep.");
            bd.w(d, "averageRespirationValue", "Breathing", "Ademhaling", v -> fmtNum(v, 0) + " brpm", "sleep.dailySleepDTO.");
            bd.w(d, "avgSleepStress", "Stress", "Stress", v -> fmtNum(v, 0), "sleep.dailySleepDTO.");
            groups(sc, ph, bd);
            Map<String, Object> scores = asMap(d.get("sleepScores"));
            if (scores != null) {
                h.append("<div class=\"chips\">");
                for (var e : scores.entrySet()) {
                    if (e.getKey().equals("overall")) continue;
                    String q = str(at(e.getValue(), "qualifierKey"));
                    if (q.isEmpty()) continue;
                    Double v = num(at(e.getValue(), "value"));
                    h.append("<span class=\"q q-").append(esc(q.toLowerCase())).append("\" title=\"sleep.dailySleepDTO.sleepScores.")
                            .append(esc(e.getKey())).append("\">").append(esc(humanize(e.getKey()))).append(v != null ? " " + fmtNum(v, 0) : "")
                            .append(": <b>").append(esc(humanize(q))).append("</b></span>");
                }
                h.append("</div>");
            }
            String insight = str(d.get("sleepScorePersonalizedInsight"));
            if (!insight.isEmpty() && !insight.equals("NONE")) h.append("<p class=\"note\">").append(t("Insight:", "Inzicht:")).append(" ").append(esc(humanize(insight))).append("</p>");
            List<Object> levels = asList(at(w, "sleep", "sleepLevels"));
            if (levels != null && !levels.isEmpty()) h.append(sleepChart(levels, zone));
            Series sleepHr = new Series();
            List<Object> shr = asList(at(w, "sleep", "sleepHeartRate"));
            if (shr != null) for (Object o : shr) sleepHr.add(numOr(at(o, "startGMT"), 0), num(at(o, "value")));
            Series hrvS = new Series();
            List<Object> hd = asList(at(w, "sleep", "hrvData"));
            if (hd != null) for (Object o : hd) hrvS.add(numOr(at(o, "startGMT"), 0), num(at(o, "value")));
            Series sbb = new Series();
            List<Object> sb = asList(at(w, "sleep", "sleepBodyBattery"));
            if (sb != null) for (Object o : sb) sbb.add(numOr(at(o, "startGMT"), 0), num(at(o, "value")));
            if (!sleepHr.isEmpty() || !hrvS.isEmpty() || !sbb.isEmpty()) {
                int nc = (sleepHr.isEmpty() ? 0 : 1) + (hrvS.isEmpty() ? 0 : 1) + (sbb.isEmpty() ? 0 : 1);
                h.append(nc == 3 ? "<div class=\"charts c3\">" : "<div class=\"charts\">");
                if (!sleepHr.isEmpty()) h.append(lineChart("Heart rate during sleep", "bpm", sleepHr, "var(--c-hr)", zone, false, 0, "sleep.sleepHeartRate"));
                if (!hrvS.isEmpty()) h.append(lineChart("HRV during sleep", "ms", hrvS, "var(--c-resp)", zone, false, 0, "sleep.hrvData"));
                if (!sbb.isEmpty()) h.append(lineChart("Body battery during sleep", "level", sbb, "var(--c-bb)", zone, false, 0, "sleep.sleepBodyBattery"));
                h.append("</div>");
            }
        }

        String sleepChart(List<Object> levels, ZoneId zone) {
            long min = Long.MAX_VALUE, max = Long.MIN_VALUE;
            List<long[]> segs = new ArrayList<>();
            for (Object o : levels) {
                String s = str(at(o, "startGMT"));
                String e = str(at(o, "endGMT"));
                Double lvl = num(at(o, "activityLevel"));
                if (s.isEmpty() || e.isEmpty() || lvl == null) continue;
                long a = parseGarminTime(s).toInstant(ZoneOffset.UTC).toEpochMilli();
                long b = parseGarminTime(e).toInstant(ZoneOffset.UTC).toEpochMilli();
                segs.add(new long[]{a, b, Math.round(lvl)});
                min = Math.min(min, a);
                max = Math.max(max, b);
            }
            if (segs.isEmpty() || max <= min) return "";
            int W = 900, H = 130, L = 52, R = 8, T = 6, B = 20;
            String[] names = {"Deep", "Light", "REM", "Awake"};
            String[] colors = {"var(--c-deep)", "var(--c-light)", "var(--c-rem)", "var(--c-awake)"};
            int[] row = {3, 2, 1, 0}; // awake on top, deep at the bottom
            double rh = (H - T - B) / 4.0;
            StringBuilder s = new StringBuilder("<figure class=\"chart wide\"><figcaption>Sleep stages <span class=\"muted\">· ")
                    .append(chip("Wellness")).append(" sleep.sleepLevels</span></figcaption><svg viewBox=\"0 0 ")
                    .append(W).append(' ').append(H).append("\" role=\"img\" aria-label=\"Sleep stages\">");
            for (int i = 0; i < 4; i++) {
                double y = T + row[i] * rh;
                s.append("<text x=\"").append(L - 6).append("\" y=\"").append(fmt1(y + rh / 2 + 4)).append("\" class=\"ax\" text-anchor=\"end\"")
                        .append(nlAttr(names[i])).append(">").append(names[i]).append("</text>");
            }
            Map<Integer, Long> totals = new TreeMap<>();
            for (long[] g : segs) {
                int lv = (int) Math.max(0, Math.min(3, g[2]));
                double x1 = L + (g[0] - min) * (double) (W - L - R) / (max - min);
                double x2 = L + (g[1] - min) * (double) (W - L - R) / (max - min);
                double y = T + row[lv] * rh;
                s.append("<rect x=\"").append(fmt1(x1)).append("\" y=\"").append(fmt1(y + 2)).append("\" width=\"").append(fmt1(Math.max(0.5, x2 - x1)))
                        .append("\" height=\"").append(fmt1(rh - 4)).append("\" rx=\"2\" fill=\"").append(colors[lv]).append("\"><title>")
                        .append(names[lv]).append(" ").append(HM.format(Instant.ofEpochMilli(g[0]).atZone(zone))).append("–")
                        .append(HM.format(Instant.ofEpochMilli(g[1]).atZone(zone))).append("</title></rect>");
                totals.merge(lv, g[1] - g[0], Long::sum);
            }
            for (int i = 0; i <= 6; i++) {
                long t = min + (max - min) * i / 6;
                double x = L + (W - L - R) * i / 6.0;
                s.append("<text x=\"").append(fmt1(x)).append("\" y=\"").append(H - 6).append("\" class=\"ax\" text-anchor=\"middle\">")
                        .append(HM.format(Instant.ofEpochMilli(t).atZone(zone))).append("</text>");
            }
            s.append("</svg><div class=\"legend\">");
            for (int i = 3; i >= 0; i--) {
                s.append("<span><i style=\"background:").append(colors[i]).append("\"></i>").append(tr(names[i])).append(" ")
                        .append(fmtDur(totals.getOrDefault(i, 0L) / 1000.0)).append("</span>");
            }
            return s.append("</div></figure>").toString();
        }

        void bodyBatteryEvents(Map<String, Object> w, ZoneId zone) {
            List<Object> ev = asList(at(w, "bodyBatteryEvents"));
            if (ev == null || ev.isEmpty()) return;
            h.append("<h3>Body battery events</h3>").append(srcLine("Wellness", day.wellnessFile.getFileName().toString(), "bodyBatteryEvents"));
            h.append("<div class=\"scroll\"><table><thead><tr><th>Start</th><th>Type</th><th>Duration</th><th>Impact</th><th>Avg stress</th><th>Feedback</th></tr></thead><tbody>");
            for (Object o : ev) {
                Map<String, Object> e = asMap(at(o, "event"));
                if (e == null) continue;
                String st = str(e.get("eventStartTimeGmt"));
                Double impact = num(e.get("bodyBatteryImpact"));
                h.append("<tr><td>").append(st.isEmpty() ? "" : HM.format(parseGarminTime(st).atZone(ZoneOffset.UTC).withZoneSameInstant(zone)))
                        .append("</td><td>").append(esc(humanize(str(e.get("eventType")))))
                        .append(str(at(o, "activityName")).isEmpty() ? "" : " · " + esc(str(at(o, "activityName"))))
                        .append("</td><td class=\"num\">").append(fmtDur(numOr(e.get("durationInMilliseconds"), 0) / 1000))
                        .append("</td><td class=\"num ").append(impact != null && impact < 0 ? "neg" : "pos").append("\">")
                        .append(impact == null ? "" : (impact > 0 ? "+" : "") + fmtNum(impact, 0)).append("</td><td class=\"num\">")
                        .append(num(at(o, "averageStress")) == null ? "" : fmtNum(num(at(o, "averageStress")), 0)).append("</td><td>")
                        .append(esc(humanize(str(e.get("shortFeedback"))))).append("</td></tr>");
            }
            h.append("</tbody></table></div>");
        }

        void hrv(Map<String, Object> w, ZoneId zone) {
            Map<String, Object> hs = asMap(at(w, "hrv", "hrvSummary"));
            if (hs == null) return;
            h.append("<h3>Heart-rate variability</h3>");
            // The card and its chart side by side.
            h.append("<div class=\"pair\">");
            Grp g = new Grp("Last night", "Afgelopen nacht");
            Double last = num(hs.get("lastNightAvg"));
            String st = str(hs.get("status"));
            if (last != null) g.big(fmtNum(last, 0) + " ms", st.isEmpty() ? t("average", "gemiddeld") : words(st), "hrv.hrvSummary.lastNightAvg · " + str(hs.get("feedbackPhrase")), "Wellness");
            g.w(hs, "lastNight5MinHigh", "Highest 5 min", "Hoogste 5 min", v -> fmtNum(v, 0) + " ms", "hrv.hrvSummary.");
            g.w(hs, "weeklyAvg", "7-day avg", "Gem. 7 dagen", v -> fmtNum(v, 0) + " ms", "hrv.hrvSummary.");
            Double lo = num(at(hs, "baseline", "balancedLow")), hi = num(at(hs, "baseline", "balancedUpper"));
            if (lo != null && hi != null) g.row("Normal range", "Normaal bereik", fmtNum(lo, 0) + " – " + fmtNum(hi, 0) + " ms", "hrv.hrvSummary.baseline", "Wellness");
            groups(g);
            Series r = new Series();
            List<Object> rs = asList(at(w, "hrv", "hrvReadings"));
            if (rs != null) {
                for (Object o : rs) {
                    String t = str(at(o, "readingTimeGMT"));
                    if (!t.isEmpty()) r.add(parseGarminTime(t).toInstant(ZoneOffset.UTC).toEpochMilli(), num(at(o, "hrvValue")));
                }
            }
            if (!r.isEmpty()) h.append("<div class=\"charts\">").append(lineChart("HRV readings (5-min)", "ms", r, "var(--c-resp)", zone, false, 0, "hrv.hrvReadings")).append("</div>");
            h.append("</div>");
        }

        void readiness(Map<String, Object> w) {
            List<Object> tr = asList(w.get("trainingReadiness"));
            if (tr == null || tr.isEmpty()) return;
            h.append("<h3>Training readiness</h3>").append(srcLine("Wellness", day.wellnessFile.getFileName().toString(), "trainingReadiness (one row per update during the day)"));
            h.append("<div class=\"scroll\"><table><thead><tr><th>Time</th><th>Score</th><th>Level</th><th>Feedback</th><th>Sleep</th><th>Recovery time</th><th>HRV</th><th>Load (ACWR)</th><th>Stress history</th><th>Sleep history</th></tr></thead><tbody>");
            List<Object> rows = new ArrayList<>(tr);
            rows.sort(Comparator.comparing(o -> str(at(o, "timestampLocal"))));
            for (Object o : rows) {
                String t = str(at(o, "timestampLocal"));
                h.append("<tr><td>").append(t.length() >= 16 ? esc(t.substring(11, 16)) : esc(t)).append("</td><td class=\"num\"><b>")
                        .append(fmtNum(numOr(at(o, "score"), 0), 0)).append("</b></td><td>").append(esc(humanize(str(at(o, "level")))))
                        .append("</td><td>").append(esc(humanize(str(at(o, "feedbackShort"))))).append("</td><td>")
                        .append(factor(o, "sleepScore", "sleepScoreFactorPercent", "sleepScoreFactorFeedback")).append("</td><td>")
                        .append(fmtDur(numOr(at(o, "recoveryTime"), 0) * 60)).append(" · ").append(factor(o, null, "recoveryTimeFactorPercent", "recoveryTimeFactorFeedback"))
                        .append("</td><td>").append(factor(o, "hrvWeeklyAverage", "hrvFactorPercent", "hrvFactorFeedback")).append("</td><td>")
                        .append(factor(o, "acuteLoad", "acwrFactorPercent", "acwrFactorFeedback")).append("</td><td>")
                        .append(factor(o, null, "stressHistoryFactorPercent", "stressHistoryFactorFeedback")).append("</td><td>")
                        .append(factor(o, null, "sleepHistoryFactorPercent", "sleepHistoryFactorFeedback")).append("</td></tr>");
            }
            h.append("</tbody></table></div><p class=\"muted\">").append(t("Factor cells: raw value · contribution % · Garmin rating.", "Factorcellen: ruwe waarde · bijdrage % · beoordeling van Garmin.")).append("</p>");
        }

        String factor(Object o, String valueKey, String pctKey, String fbKey) {
            StringBuilder s = new StringBuilder();
            if (valueKey != null && num(at(o, valueKey)) != null) s.append(fmtNum(num(at(o, valueKey)), 0)).append(" · ");
            if (num(at(o, pctKey)) != null) s.append(fmtNum(num(at(o, pctKey)), 0)).append("% · ");
            s.append(humanize(str(at(o, fbKey))));
            return esc(s.toString());
        }

        void training(Map<String, Object> w) {
            Map<String, Object> ts = asMap(w.get("trainingStatus"));
            Map<String, Object> es = asMap(w.get("enduranceScore"));
            Map<String, Object> hs = asMap(w.get("hillScore"));
            List<Vo2Entry> vo2Entries = vo2maxEntries(w);
            boolean stale = vo2Entries.stream().anyMatch(Vo2Entry::stale);
            if (ts == null && es == null && hs == null && vo2Entries.isEmpty()) return;
            int start = h.length();
            h.append("<h3>Fitness &amp; training status</h3>");
            int afterHeader = h.length();
            if (stale) {
                h.append("<p class=\"warn\">⚠ The <code>vo2max</code> section of this file is <b>not from this day</b>: it holds ")
                        .append(esc(String.join(", ", vo2Entries.stream().filter(Vo2Entry::stale)
                                .map(v -> humanize(v.sport) + " " + fmtNum(v.value, 1) + " measured " + v.date).toList())))
                        .append(". The file was downloaded with an older DownloadGarminFiles that asked Garmin for the <i>latest</i> VO₂ max ")
                        .append("instead of the value on this date, so it is ignored here. Run DownloadGarminFiles again for this period to replace it.</p>");
            }
            Grp vo = new Grp("VO₂ max", "VO₂ max");
            for (Vo2Entry v : vo2Entries) {
                if (v.stale) continue;
                String sp = v.sport.equals("generic") ? t("running", "hardlopen") : v.sport.equals("cycling") ? t("cycling", "fietsen") : esc(v.sport);
                if (vo.big == null) vo.big(fmtNum(v.value, 1), sp + " · " + t("measured this day", "gemeten op deze dag"), "vo2max." + v.sport + ".vo2MaxPreciseValue, calendarDate " + v.date, "Wellness");
                else vo.row(v.sport.equals("cycling") ? "Cycling" : v.sport, v.sport.equals("cycling") ? "Fietsen" : v.sport, fmtNum(v.value, 1), "vo2max." + v.sport + ".vo2MaxPreciseValue", "Wellness");
            }
            Map<String, Object> vo2 = asMap(at(ts, "mostRecentVO2Max"));
            if (vo2 != null) {
                for (String k : List.of("generic", "cycling")) {
                    Double v = num(at(vo2, k, "vo2MaxPreciseValue"));
                    String when = str(at(vo2, k, "calendarDate"));
                    boolean shown = vo2Entries.stream().anyMatch(x -> !x.stale() && x.sport().equals(k) && x.date().equals(when));
                    if (v == null || shown) continue;
                    String en = k.equals("generic") ? "Running" : "Cycling", nl = k.equals("generic") ? "Hardlopen" : "Fietsen";
                    if (vo.big == null) vo.big(fmtNum(v, 1), t(en.toLowerCase(Locale.ROOT), nl.toLowerCase(Locale.ROOT)) + " · " + esc(when), "trainingStatus.mostRecentVO2Max." + k, "Wellness");
                    else vo.row(en, nl, fmtNum(v, 1) + " <small>" + esc(when) + "</small>", "trainingStatus.mostRecentVO2Max." + k, "Wellness");
                }
            }
            Grp tsg = new Grp("Training status", "Trainingsstatus");
            Map<String, Object> latest = firstValue(asMap(at(ts, "mostRecentTrainingStatus", "latestTrainingStatusData")));
            if (latest != null) {
                String p = str(latest.get("trainingStatusFeedbackPhrase"));
                if (!p.isEmpty()) tsg.big(words(p), "", "trainingStatus.mostRecentTrainingStatus…trainingStatusFeedbackPhrase", "Wellness");
                Map<String, Object> acute = asMap(latest.get("acuteTrainingLoadDTO"));
                if (acute != null) {
                    Double al = num(acute.get("dailyTrainingLoadAcute"));
                    if (al != null) tsg.row("Acute load", "Acute belasting", fmtNum(al, 0) + " <small>" + fmtNum(numOr(acute.get("minTrainingLoadChronic"), 0), 0) + "–"
                            + fmtNum(numOr(acute.get("maxTrainingLoadChronic"), 0), 0) + "</small>", "acuteTrainingLoadDTO.dailyTrainingLoadAcute (optimal range)", "Wellness");
                    Double ratio = num(acute.get("dailyAcuteChronicWorkloadRatio"));
                    if (ratio != null) tsg.row("Acute:chronic", "Acuut:chronisch", fmtNum(ratio, 1) + " <small>" + words(str(acute.get("acwrStatus"))) + "</small>",
                            "acuteTrainingLoadDTO.dailyAcuteChronicWorkloadRatio", "Wellness");
                }
            }
            Map<String, Object> bal0 = firstValue(asMap(at(ts, "mostRecentTrainingLoadBalance", "metricsTrainingLoadBalanceDTOMap")));
            if (bal0 != null) {
                String p = str(bal0.get("trainingBalanceFeedbackPhrase"));
                if (!p.isEmpty()) tsg.row("Focus", "Focus", words(p), "metricsTrainingLoadBalanceDTOMap.trainingBalanceFeedbackPhrase", "Wellness");
            }
            Grp sc = new Grp("Scores", "Scores");
            if (es != null && num(es.get("overallScore")) != null)
                sc.row("Endurance", "Uithouding", fmtNum(num(es.get("overallScore")), 0) + " <small>" + words(enduranceClass(es)) + "</small>", "enduranceScore.overallScore", "Wellness");
            if (hs != null && num(hs.get("overallScore")) != null)
                sc.row("Hills", "Heuvels", fmtNum(num(hs.get("overallScore")), 0), "hillScore.overallScore", "Wellness",
                        t("strength " + fmtNum(numOr(hs.get("strengthScore"), 0), 0) + " · endurance " + fmtNum(numOr(hs.get("enduranceScore"), 0), 0),
                                "kracht " + fmtNum(numOr(hs.get("strengthScore"), 0), 0) + " · uithouding " + fmtNum(numOr(hs.get("enduranceScore"), 0), 0)));
            groups(vo, tsg, sc);
            Map<String, Object> bal = firstValue(asMap(at(ts, "mostRecentTrainingLoadBalance", "metricsTrainingLoadBalanceDTOMap")));
            if (bal != null && num(bal.get("monthlyLoadAerobicLow")) != null) {
                h.append("<p class=\"muted\">").append(t("4-week load focus " + chip("Wellness") + " (bar = your load, band = Garmin target):",
                        "Belastingsfocus over 4 weken " + chip("Wellness") + " (balk = jouw belasting, band = doel van Garmin):")).append("</p><div class=\"zones\">");
                String[][] parts = {{"monthlyLoadAnaerobic", "Anaerobic", "#a855f7"}, {"monthlyLoadAerobicHigh", "High aerobic", "#f08a4b"},
                        {"monthlyLoadAerobicLow", "Low aerobic", "#5aa9e6"}};
                double max = 0;
                for (String[] p : parts) max = Math.max(max, Math.max(numOr(bal.get(p[0]), 0), numOr(bal.get(p[0] + "TargetMax"), 0)));
                for (String[] p : parts) {
                    double v = numOr(bal.get(p[0]), 0);
                    double lo = numOr(bal.get(p[0] + "TargetMin"), 0), hi = numOr(bal.get(p[0] + "TargetMax"), 0);
                    h.append("<div class=\"zone\"><span class=\"zl\">").append(p[1]).append("</span><span class=\"bar\"><span class=\"band\" style=\"left:")
                            .append(pct(lo, max)).append("%;width:").append(pct(hi - lo, max)).append("%\"></span><span style=\"width:")
                            .append(pct(v, max)).append("%;background:").append(p[2]).append("\"></span></span><span class=\"zv\">")
                            .append(fmtNum(v, 0)).append(" <small>(").append(t("target", "doel")).append(" ").append(fmtNum(lo, 0)).append("–").append(fmtNum(hi, 0)).append(")</small></span></div>");
                }
                h.append("</div>");
            }
            if (h.length() == afterHeader) h.setLength(start);
        }

        record Vo2Entry(String sport, double value, String date, boolean stale) {}

        /**
         * VO₂ max values in the snapshot's {@code vo2max} section. Current files hold a list of that day's measurements;
         * files from older downloaders hold one object with the account's latest values, usually from another date.
         */
        List<Vo2Entry> vo2maxEntries(Map<String, Object> w) {
            List<Vo2Entry> out = new ArrayList<>();
            Object v = w.get("vo2max");
            List<Object> items = v instanceof List<?> ? asList(v) : v instanceof Map ? List.of(v) : List.of();
            String day = str(w.get("date"));
            for (Object item : items) {
                for (String sport : List.of("generic", "cycling")) {
                    Double val = num(at(item, sport, "vo2MaxPreciseValue"));
                    if (val == null) val = num(at(item, sport, "vo2MaxValue"));
                    String date = str(at(item, sport, "calendarDate"));
                    if (val == null) continue;
                    out.add(new Vo2Entry(sport, val, date, !date.isEmpty() && !date.equals(day)));
                }
            }
            return out;
        }

        String enduranceClass(Map<String, Object> es) {
            double v = numOr(es.get("overallScore"), 0);
            String[][] c = {{"classificationLowerLimitElite", "Elite"}, {"classificationLowerLimitSuperior", "Superior"},
                    {"classificationLowerLimitExpert", "Expert"}, {"classificationLowerLimitWellTrained", "Well trained"},
                    {"classificationLowerLimitTrained", "Trained"}, {"classificationLowerLimitIntermediate", "Intermediate"}};
            for (String[] x : c) {
                Double lim = num(es.get(x[0]));
                if (lim != null && v >= lim) return x[1];
            }
            return "Recreational";
        }

        // ---- building blocks

        interface Body {
            void run();
        }

        void tiles(Body b) {
            int before = h.length();
            h.append("<div class=\"tiles\">");
            int inner = h.length();
            b.run();
            if (h.length() == inner) h.setLength(before);
            else h.append("</div>");
        }

        void tile(String value, String label, String field, String src) {
            int sm = label.indexOf(" <small>");
            h.append("<div class=\"tile\" title=\"").append(esc(field)).append("\"><div class=\"v\">").append(value.contains("<small>") ? value : esc(value))
                    .append("</div><div class=\"l\">").append(sm >= 0 ? tileLabel(label.substring(0, sm)) + label.substring(sm) : tileLabel(label));
            if (src != null) h.append(" ").append(chip(src));
            h.append("</div></div>");
        }

        /** A tile label in its Dutch version too ("VO₂ max running" has a Dutch word for the sport). */
        static String tileLabel(String label) {
            if (label.startsWith("VO₂ max ")) {
                String sp = label.substring(8);
                return t(esc(label), "VO₂ max " + esc(sp.equals("running") ? "hardlopen" : sp.equals("cycling") ? "fietsen" : sp));
            }
            if (label.startsWith("Aerobic TE")) return t("Aerobic TE", "Aeroob TE");
            if (label.startsWith("Anaerobic TE")) return t("Anaerobic TE", "Anaeroob TE");
            return tr(label);
        }

        void wt(Map<String, Object> m, String key, String label, java.util.function.DoubleFunction<String> f) {
            wt(m, key, label, f, "dailySummary.");
        }

        void wt(Map<String, Object> m, String key, String label, java.util.function.DoubleFunction<String> f, String prefix) {
            if (m == null) return;
            Double v = num(m.get(key));
            if (v == null) return;
            tile(f.apply(v), label, prefix + key + " = " + m.get(key), "Wellness");
        }

        void zoneBar(String label, double v, double total, String color, String field) {
            double p = total <= 0 ? 0 : v * 100 / total;
            h.append("<div class=\"zone\" title=\"").append(esc(field)).append("\"><span class=\"zl\">").append(esc(label))
                    .append("</span><span class=\"bar\"><span style=\"width:").append(fmtNum(p, 1).replace(',', '.'))
                    .append("%;background:").append(color).append("\"></span></span><span class=\"zv\">").append(fmtDur(v))
                    .append(" · ").append(fmtNum(p, 0)).append("%</span></div>");
        }

        void details(String title, String src, String file, Body b) {
            h.append("<details><summary>").append(esc(title)).append(" ").append(chip(src)).append(" <code class=\"muted\">")
                    .append(esc(file)).append("</code></summary><div class=\"det\">");
            b.run();
            h.append("</div></details>");
        }

        /** Generic renderer for any JSON value: nothing in the file is left out. */
        void tree(Object v, int depth) {
            if (v instanceof Map<?, ?> m) {
                List<Map.Entry<?, ?>> scalars = new ArrayList<>(), nested = new ArrayList<>();
                for (var e : m.entrySet()) {
                    if (e.getValue() instanceof Map || e.getValue() instanceof List<?> l && !l.isEmpty()) nested.add(e);
                    else scalars.add(e);
                }
                if (!scalars.isEmpty()) {
                    h.append("<table class=\"kv\"><tbody>");
                    for (var e : scalars) {
                        String k = String.valueOf(e.getKey());
                        String pretty = prettyValue(k, e.getValue());
                        String raw = e.getValue() == null ? "—" : String.valueOf(e.getValue());
                        h.append("<tr><th title=\"").append(esc(k)).append("\">").append(esc(humanize(k))).append("</th><td>")
                                .append(esc(pretty));
                        if (!pretty.equals(raw) && e.getValue() != null) h.append(" <span class=\"muted\">(").append(esc(raw)).append(")</span>");
                        h.append("</td></tr>");
                    }
                    h.append("</tbody></table>");
                }
                for (var e : nested) {
                    h.append("<details class=\"inner\"").append(depth == 0 && nested.size() <= 3 ? " open" : "").append("><summary>")
                            .append(esc(humanize(String.valueOf(e.getKey())))).append(sizeHint(e.getValue())).append("</summary><div class=\"det\">");
                    tree(e.getValue(), depth + 1);
                    h.append("</div></details>");
                }
            } else if (v instanceof List<?> l) {
                if (l.isEmpty()) {
                    h.append("<p class=\"muted\">(empty)</p>");
                } else if (l.stream().allMatch(x -> x instanceof Map)) {
                    Set<String> cols = new LinkedHashSet<>();
                    boolean simple = true;
                    for (Object o : l) {
                        for (var e : ((Map<?, ?>) o).entrySet()) {
                            cols.add(String.valueOf(e.getKey()));
                            if (e.getValue() instanceof Map || e.getValue() instanceof List) simple = false;
                        }
                    }
                    if (simple || l.size() > 5) {
                        tableOfMaps(l, cols);
                    } else {
                        int i = 1;
                        for (Object o : l) {
                            h.append("<details class=\"inner\"><summary>#").append(i++).append("</summary><div class=\"det\">");
                            tree(o, depth + 1);
                            h.append("</div></details>");
                        }
                    }
                } else if (l.stream().allMatch(x -> x instanceof List)) {
                    h.append("<p class=\"muted\">").append(l.size()).append(" samples");
                    h.append(l.size() > 10 ? " (charted above where meaningful). First and last: " : ": ");
                    h.append("</p><div class=\"scroll\"><table class=\"dense\"><tbody>");
                    for (int i = 0; i < l.size(); i++) {
                        if (l.size() > 10 && i == 5) {
                            h.append("<tr><td colspan=\"9\">…</td></tr>");
                            i = l.size() - 5;
                        }
                        h.append("<tr>");
                        for (Object c : (List<?>) l.get(i)) h.append("<td>").append(esc(prettyValue("timestamp", c))).append("</td>");
                        h.append("</tr>");
                    }
                    h.append("</tbody></table></div>");
                } else {
                    h.append("<p>").append(esc(String.join(", ", l.stream().map(String::valueOf).toList()))).append("</p>");
                }
            } else {
                h.append("<p>").append(esc(String.valueOf(v))).append("</p>");
            }
        }

        void tableOfMaps(List<?> l, Set<String> cols) {
            int limit = 300;
            h.append("<div class=\"scroll\"><table class=\"dense\"><thead><tr>");
            for (String c : cols) h.append("<th title=\"").append(esc(c)).append("\">").append(esc(humanize(c))).append("</th>");
            h.append("</tr></thead><tbody>");
            int n = 0;
            for (Object o : l) {
                if (n++ >= limit) break;
                Map<?, ?> m = (Map<?, ?>) o;
                h.append("<tr>");
                for (String c : cols) {
                    Object v = m.get(c);
                    String s = v instanceof Map || v instanceof List ? Json.compact(v, 160) : prettyValue(c, v);
                    h.append("<td>").append(esc(s)).append("</td>");
                }
                h.append("</tr>");
            }
            h.append("</tbody></table></div>");
            if (l.size() > limit) h.append("<p class=\"muted\">… ").append(l.size() - limit).append(" more rows</p>");
        }

        String sizeHint(Object v) {
            if (v instanceof List<?> l) return " <span class=\"muted\">(" + l.size() + ")</span>";
            return "";
        }

        // ---- charts

        String lineChart(String title, String unit, Series s, String color, ZoneId zone, boolean invert, int decimals) {
            return lineChart(title, unit, s, color, zone, invert, decimals, null);
        }

        String lineChart(String title, String unit, Series s, String color, ZoneId zone, boolean invert, int decimals, String field) {
            Series d = s.downsample(700);
            int W = 600, H = 200, L = 40, R = 8, T = 10, B = 22;
            double lo = d.min(), hi = d.max();
            if (hi - lo < 1e-9) {
                lo -= 1;
                hi += 1;
            }
            double[] ticks = niceTicks(lo, hi, 4);
            lo = Math.min(lo, ticks[0]);
            hi = Math.max(hi, ticks[ticks.length - 1]);
            long x0 = d.xs.getFirst(), x1 = d.xs.getLast();
            if (x1 == x0) x1 = x0 + 1;
            final double flo = lo, fhi = hi;
            final long fx0 = x0, fx1 = x1;
            java.util.function.LongToDoubleFunction px = x -> L + (x - fx0) * (double) (W - L - R) / (fx1 - fx0);
            java.util.function.DoubleUnaryOperator py = y -> invert
                    ? T + (y - flo) * (H - T - B) / (fhi - flo)
                    : H - B - (y - flo) * (H - T - B) / (fhi - flo);
            StringBuilder path = new StringBuilder(), area = new StringBuilder(), pts = new StringBuilder("[");
            boolean pen = false;
            double firstX = 0, lastX = 0;
            boolean anySeg = false;
            for (int i = 0; i < d.size(); i++) {
                double y = d.ys.get(i);
                if (Double.isNaN(y)) {
                    if (pen && anySeg) area.append("L").append(fmt1(lastX)).append(",").append(H - B).append("L").append(fmt1(firstX)).append(",").append(H - B).append("Z");
                    pen = false;
                    continue;
                }
                double X = px.applyAsDouble(d.xs.get(i)), Y = py.applyAsDouble(y);
                if (!pen) {
                    path.append("M");
                    area.append("M").append(fmt1(X)).append(",").append(H - B).append("L");
                    firstX = X;
                } else {
                    path.append("L");
                    area.append("L");
                }
                path.append(fmt1(X)).append(",").append(fmt1(Y));
                area.append(fmt1(X)).append(",").append(fmt1(Y));
                lastX = X;
                pen = true;
                anySeg = true;
                if (pts.length() > 1) pts.append(',');
                pts.append('[').append(fmt1(X)).append(',').append(fmt1(Y)).append(",\"")
                        .append(HMS.format(Instant.ofEpochMilli(d.xs.get(i)).atZone(zone))).append(" · ")
                        .append(invert ? fmtPaceMin(y) : fmtNum(y, decimals)).append(' ').append(unit).append("\"]");
            }
            if (pen) area.append("L").append(fmt1(lastX)).append(",").append(H - B).append("Z");
            pts.append(']');
            String id = "c" + (chartSeq++);
            Series valid = s.validOnly();
            String avg = valid.isEmpty() ? "" : invert ? fmtPaceMin(valid.avg()) : fmtNum(valid.avg(), decimals);
            String mx = valid.isEmpty() ? "" : invert ? fmtPaceMin(valid.min()) : fmtNum(valid.max(), decimals);
            String mn = valid.isEmpty() ? "" : invert ? fmtPaceMin(valid.max()) : fmtNum(valid.min(), decimals);
            StringBuilder svg = new StringBuilder("<figure class=\"chart\"><figcaption>").append(esc(title))
                    .append(" <span class=\"muted\">").append(esc(unit)).append(field != null ? " · " + esc(field) : "")
                    .append("</span><span class=\"stats\">min ").append(mn).append(" · ").append(t("avg", "gem.")).append(" ").append(avg).append(" · max ").append(mx)
                    .append("</span></figcaption><svg viewBox=\"0 0 ").append(W).append(' ').append(H).append("\" id=\"").append(id)
                    .append("\" data-pts='").append(pts).append("' role=\"img\" aria-label=\"").append(esc(title)).append("\">");
            for (double t : ticks) {
                double y = py.applyAsDouble(t);
                svg.append("<line x1=\"").append(L).append("\" x2=\"").append(W - R).append("\" y1=\"").append(fmt1(y)).append("\" y2=\"").append(fmt1(y))
                        .append("\" class=\"grid\"/><text x=\"").append(L - 6).append("\" y=\"").append(fmt1(y + 4)).append("\" class=\"ax\" text-anchor=\"end\">")
                        .append(invert ? fmtPaceMin(t) : fmtTick(t)).append("</text>");
            }
            for (int i = 0; i <= 6; i++) {
                long t = x0 + (x1 - x0) * i / 6;
                svg.append("<text x=\"").append(fmt1(px.applyAsDouble(t))).append("\" y=\"").append(H - 7).append("\" class=\"ax\" text-anchor=\"")
                        .append(i == 0 ? "start" : i == 6 ? "end" : "middle").append("\">").append(HM.format(Instant.ofEpochMilli(t).atZone(zone))).append("</text>");
            }
            svg.append("<path d=\"").append(area).append("\" fill=\"").append(color).append("\" opacity=\".12\"/>")
                    .append("<path d=\"").append(path).append("\" fill=\"none\" stroke=\"").append(color)
                    .append("\" stroke-width=\"1.6\" stroke-linejoin=\"round\" vector-effect=\"non-scaling-stroke\"/>")
                    .append("<line class=\"cursor\" y1=\"").append(T).append("\" y2=\"").append(H - B).append("\" x1=\"-10\" x2=\"-10\"/>")
                    .append("<circle class=\"dot\" r=\"3.5\" cx=\"-10\" cy=\"-10\" fill=\"").append(color).append("\"/>")
                    .append("</svg></figure>");
            return svg.toString();
        }
    }

    // ------------------------------------------------------------------ overview

    /** Rebuilds {@code garmin/index.html} from the summaries embedded in every day report. */
    static final class Overview {
        private static final Pattern REPORT_NAME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}-report\\.html");

        record Entry(LocalDate date, String href, Map<String, Object> summary) {}

        /** Summaries of all reports, kept after the first scan so {@link #update} only reads the changed day. */
        private static TreeMap<LocalDate, Entry> cache;

        /** Rebuilds the overview from every report on disk. */
        static Path write() throws IOException {
            cache = new TreeMap<>();
            if (Files.isDirectory(DATA_DIR)) {
                try (Stream<Path> s = Files.walk(DATA_DIR)) {
                    for (Path p : (Iterable<Path>) s::iterator) {
                        if (!REPORT_NAME.matcher(p.getFileName().toString()).matches()) continue;
                        LocalDate d = LocalDate.parse(p.getFileName().toString().substring(0, 10));
                        cache.put(d, entry(d, p));
                    }
                }
            }
            return render();
        }

        /** The summaries of all reports, oldest first; scans the reports (and writes the overview) the first time. */
        static java.util.Collection<Entry> entries() throws IOException {
            if (cache == null) write();
            return cache.values();
        }

        /** Updates the overview for one day whose report was written or removed; scans everything the first time. */
        static Path update(LocalDate date) throws IOException {
            if (cache == null) return write();
            Path p = reportPath(date);
            if (Files.exists(p)) cache.put(date, entry(date, p));
            else cache.remove(date);
            return render();
        }

        private static Entry entry(LocalDate d, Path p) {
            return new Entry(d, DATA_DIR.relativize(p).toString().replace('\\', '/'), readSummary(p));
        }

        private static Path render() throws IOException {
            List<Entry> entries = new ArrayList<>(cache.descendingMap().values());
            Path out = DATA_DIR.resolve(OVERVIEW_FILE);
            Files.createDirectories(DATA_DIR);
            replace(out, render(entries));
            // The list of all reports, oldest first, for the previous/next day links in the reports.
            StringBuilder js = new StringBuilder("window.GARMIN_DAYS=[");
            for (Entry e : cache.values()) js.append(js.charAt(js.length() - 1) == '[' ? "" : ",").append(jsStr(e.href));
            replace(DATA_DIR.resolve(DAYS_FILE), js.append("];\n").toString());
            return out;
        }

        private static Map<String, Object> readSummary(Path p) {
            try {
                // The summary sits in <head>, so the first part of the file is enough (reports can be several MB).
                String html;
                try (var in = Files.newInputStream(p)) {
                    html = new String(in.readNBytes(256 * 1024), StandardCharsets.UTF_8);
                }
                int i = html.indexOf(SUMMARY_START);
                if (i < 0) return Map.of();
                int j = html.indexOf("</script>", i);
                if (j < 0) return Map.of();
                Map<String, Object> m = asMap(Json.parse(html.substring(i + SUMMARY_START.length(), j).replace("<\\/", "</")));
                return m == null ? Map.of() : m;
            } catch (Exception e) {
                System.err.println("Could not read summary from " + p + ": " + e.getMessage());
                return Map.of();
            }
        }

        private static String render(List<Entry> entries) {
            StringBuilder h = new StringBuilder();
            h.append("<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">")
                    .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">").append(favicon("#2563eb"))
                    .append("<title>Garmin reports · ").append(esc(accountLabel(account))).append("</title>").append(Site.HEAD)
                    .append("<style>").append(CSS).append("</style></head><body class=\"overview\"><main>").append(Site.nav("index.html", 0));
            String label = esc(accountLabel(account));
            LocalDate today = LocalDate.now();
            String now = today.format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH)),
                    nowNl = today.format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag("nl")));
            h.append("<header><div class=\"eyebrow\" data-nl=\"Garmin-dagrapporten · ").append(esc(label)).append("\">Garmin day reports · ").append(label).append("</div>")
                    .append("<h1 data-nl=\"Overzicht\">Overview</h1><p class=\"sub\">")
                    .append(t(fmtNum(entries.size(), 0) + " days · updated " + now, fmtNum(entries.size(), 0) + " dagen · bijgewerkt op " + nowNl))
                    .append("</p></header>");

            Totals all = new Totals();
            entries.forEach(all::add);
            h.append("<div class=\"tiles\" id=\"totals\">");
            all.tiles(h);
            h.append("</div>");
            // Three rows: what (text and sport), how much (distance, speed, climb) and when (quick periods, from–to).
            h.append("<div class=\"filters rows\"><div class=\"frow\"><input class=\"filter\" id=\"q\" type=\"search\" ")
                    .append("placeholder=\"Text, e.g. Zwembad, 2026-09…\" data-nl-placeholder=\"Tekst, bv. Zwembad, 2026-09…\" oninput=\"filterRows()\">")
                    .append("<select id=\"sport\" onchange=\"autoUnit();filterRows()\"><option value=\"\" data-nl=\"Alle activiteiten\">All activities</option>");
            for (var g : all.byCount()) {
                String n = " (" + g.getValue().values().stream().mapToInt(Integer::intValue).sum() + ")";
                h.append("<option value=\"").append(esc(g.getKey())).append("\" data-nl=\"").append(esc(esc(sportNameNl(g.getKey())) + n)).append("\">")
                        .append(esc(sportName(g.getKey()))).append(n).append("</option>");
                // A group of several Garmin types can also be narrowed to one of them ("t:<type>").
                if (g.getValue().size() > 1) for (var t : Totals.typesByCount(g.getValue()))
                    h.append("<option value=\"t:").append(esc(t.getKey())).append("\" data-nl=\"").append(esc("\u2003– " + esc(sportNameNl(t.getKey())) + " (" + t.getValue() + ")"))
                            .append("\">\u2003– ").append(esc(sportName(t.getKey()))).append(" (").append(t.getValue()).append(")</option>");
            }
            h.append("</select></div><div class=\"frow\"><label class=\"rng\"><span>").append(t("Distance", "Afstand")).append("</span><input id=\"dmin\" type=\"text\" inputmode=\"decimal\" placeholder=\"min\" oninput=\"filterRows()\">")
                    .append("<i>–</i><input id=\"dmax\" type=\"text\" inputmode=\"decimal\" placeholder=\"max\" oninput=\"filterRows()\"><b>km</b></label>")
                    .append("<label class=\"rng\"><span>").append(t("Speed", "Snelheid")).append("</span><input id=\"smin\" type=\"text\" inputmode=\"decimal\" placeholder=\"min\" oninput=\"filterRows()\">")
                    .append("<i>–</i><input id=\"smax\" type=\"text\" inputmode=\"decimal\" placeholder=\"max\" oninput=\"filterRows()\">")
                    // Pace units for running/walking (min/km) and swimming (min/100 m); "5:00" or "5.0" both work.
                    .append("<select id=\"sunit\" onchange=\"updUnit();filterRows()\"><option value=\"kmh\">km/h</option>")
                    .append("<option value=\"km\">min/km</option><option value=\"100\">min/100 m</option></select></label>")
                    .append("<label class=\"rng\"><span>").append(t("Elevation gain", "Hoogtemeters")).append("</span><input id=\"emin\" type=\"text\" inputmode=\"numeric\" placeholder=\"min\" oninput=\"filterRows()\">")
                    .append("<i>–</i><input id=\"emax\" type=\"text\" inputmode=\"numeric\" placeholder=\"max\" oninput=\"filterRows()\"><b>m</b></label></div>")
                    .append("<div class=\"frow\"><span class=\"ranges\">")
                    .append("<a href=\"#\" data-range=\"30\" onclick=\"return setRange('30')\" data-nl=\"Laatste 30 dagen\">Last 30 days</a>")
                    .append("<a href=\"#\" data-range=\"month\" onclick=\"return setRange('month')\" data-nl=\"Deze maand\">This month</a>")
                    .append("<a href=\"#\" data-range=\"year\" onclick=\"return setRange('year')\" data-nl=\"Dit jaar\">This year</a>")
                    .append("<a href=\"#\" data-range=\"lastyear\" onclick=\"return setRange('lastyear')\" data-nl=\"Vorig jaar\">Last year</a></span>")
                    .append("<label class=\"rng dates\"><span>").append(t("From", "Van")).append("</span><input id=\"dfrom\" type=\"date\" onchange=\"filterRows()\">")
                    .append("<i>").append(t("to", "tot")).append("</i><input id=\"dto\" type=\"date\" onchange=\"filterRows()\"></label></div>")
                    .append("<span id=\"filterStatus\"></span></div>");

            // The chart and calendar are filled in by the page script from the visible rows, so they follow the filters;
            // they are folded away by default and these buttons open them. Records has its own page.
            // The other pages are in the Site menu at the top.
            h.append("<div class=\"ranges panels\"><a href=\"#\" data-panel=\"trend\" onclick=\"return togglePanel('trend')\" data-nl=\"📊 Grafiek\">📊 Chart</a>")
                    .append("<a href=\"#\" data-panel=\"calendar\" onclick=\"return togglePanel('calendar')\" data-nl=\"📅 Kalender\">📅 Calendar</a>");
            h.append("</div>");
            h.append("<section class=\"card panel folded\" id=\"trend\" hidden><div class=\"trend-head\"><h2 id=\"trendTitle\">Per month</h2>")
                    .append("<span class=\"ranges\" id=\"trendMetric\"><a href=\"#\" data-m=\"dist\" onclick=\"return setMetric('dist')\" data-nl=\"Afstand\">Distance</a>")
                    .append("<a href=\"#\" data-m=\"dur\" onclick=\"return setMetric('dur')\" data-nl=\"Tijd\">Time</a>")
                    .append("<a href=\"#\" data-m=\"n\" onclick=\"return setMetric('n')\" data-nl=\"Activiteiten\">Activities</a></span></div>")
                    .append("<p class=\"sub\" id=\"trendSub\"></p><div class=\"ranges trendnav\" id=\"trendNav\"></div><div class=\"legend\" id=\"trendLegend\"></div><div id=\"trendChart\"></div></section>");
            // Year navigation: ‹ previous year, a menu of the years with matching activities, next year ›.
            h.append("<section class=\"card panel folded\" id=\"calendar\" hidden><div class=\"trend-head\"><h2 id=\"calTitle\">Calendar</h2>")
                    .append("<span class=\"ranges\"><a href=\"#\" id=\"calPrev\" onclick=\"return stepCal(-1)\">‹</a>")
                    .append("<select id=\"calYear\" onchange=\"return pickCal(this.value)\" aria-label=\"Year\" data-nl-aria=\"Jaar\"></select>")
                    .append("<a href=\"#\" id=\"calNext\" onclick=\"return stepCal(1)\">›</a></span></div>")
                    .append("<p class=\"sub\" id=\"calSub\"></p><div class=\"legend\" id=\"calLegend\"></div><div id=\"calChart\"></div></section>");
            Map<String, List<Entry>> byMonth = new LinkedHashMap<>();
            for (Entry e : entries) byMonth.computeIfAbsent(e.date.toString().substring(0, 7), k -> new ArrayList<>()).add(e);
            for (var m : byMonth.entrySet()) {
                LocalDate first = LocalDate.parse(m.getKey() + "-01");
                Totals t = new Totals();
                m.getValue().forEach(t::add);
                h.append("<section class=\"card month\"><h2 data-nl=\"").append(monthNl(first)).append(" ").append(first.getYear()).append("\">")
                        .append(first.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH))
                        .append(" ").append(first.getYear()).append("</h2><p class=\"sub\" data-nl=\"").append(esc(t.line(true))).append("\">").append(t.line(false)).append("</p>")
                        .append("<div class=\"scroll\"><table><thead><tr><th>Date</th><th>Day</th><th>Activities</th><th>Start</th><th>Distance</th><th>Pace / speed</th><th>Climbed</th>")
                        .append("<th>Activity time</th><th>Activity kcal</th><th>Steps</th><th>Sleep score</th><th>Sleep</th>")
                        .append("<th>Resting HR</th><th>HRV</th><th>Body battery max</th><th>Avg stress</th></tr></thead><tbody>");
                for (Entry e : m.getValue()) row(h, e);
                h.append("</tbody></table></div></section>");
            }
            String dir = "<code>" + esc(DATA_DIR.toString()) + "</code>";
            h.append("<footer>").append(t("Click a column header to sort. A distance marked ≈ is a corrected swim distance "
                                    + "(pool swims recounted from the stroke count, open-water swims estimated from swim time; hover for Garmin's value, details in the day report). Reports live in " + dir + ".",
                            "Klik op een kolomkop om te sorteren. Een afstand met ≈ is een gecorrigeerde zwemafstand "
                                    + "(zwembad herteld uit het aantal slagen, open water geschat uit de zwemtijd; ga erover voor de waarde van Garmin, details in het dagrapport). De rapporten staan in " + dir + "."))
                    .append("</footer></main><div id=\"tip\"></div><script>var FILTER_KEY=").append(jsStr(filterKey())).append(",MAP_SEL=").append(jsStr(Heatmap.storeKey() + "-selection"))
                    .append(",MAP_PAGE=").append(jsStr(Heatmap.PAGE_FILE)).append(",SPORT_NL=").append(sportNlJs()).append(";").append(JS)
                    .append(OVERVIEW_JS).append(SUBS_JS)
                    .append("</script></body></html>");
            return localize(h.toString());
        }

        /** English sport name → Dutch, for the page script (activity tooltips, chart legends). */
        private static String sportNlJs() {
            StringBuilder j = new StringBuilder("{");
            for (var e : new TreeMap<>(SPORT_NL).entrySet()) {
                if (j.length() > 1) j.append(',');
                j.append(jsStr(sportName(e.getKey()))).append(':').append(jsStr(e.getValue()));
            }
            return j.append('}').toString();
        }

        private static void row(StringBuilder h, Entry e) {
            Map<String, Object> s = e.summary;
            List<Object> acts = shown(s);
            double dist = 0, time = 0, kcal = 0;
            StringBuilder names = new StringBuilder("<div class=\"acts stack\">");
            // One line per activity, aligned with the activity names, instead of a day total.
            StringBuilder dists = new StringBuilder("<div class=\"stack dists\">");
            StringBuilder paces = new StringBuilder("<div class=\"stack paces\">");
            StringBuilder elevs = new StringBuilder("<div class=\"stack elevs\">");
            StringBuilder starts = new StringBuilder("<div class=\"stack starts\">");
            StringBuilder durs = new StringBuilder("<div class=\"stack durs\">");
            double elev = 0, firstKmh = 0;
            String firstStart = null;
            for (int ai = 0; ai < acts.size(); ai++) {
                Object o = acts.get(ai);
                dist += numOr(distanceOf(o), 0);
                time += numOr(at(o, "duration"), 0);
                kcal += numOr(at(o, "calories"), 0);
                Double d = distanceOf(o), dur = num(at(o, "duration")), garmin = num(at(o, "distance"));
                boolean corrected = num(at(o, "correctedDistance")) != null;
                // Garmin's averageSpeed is exactly distance / (timer) duration, so it can be derived here.
                double kmh = d != null && dur != null && d > 0 && dur > 0 ? d / dur * 3.6 : 0;
                if (firstKmh == 0) firstKmh = kmh;
                // Links to the activity's section in the day report (sections are #act0, #act1, … in the same order).
                names.append("<a class=\"act\" href=\"").append(esc(e.href)).append("#act").append(sectionOf(s, o))
                        .append("\" data-sport=\"").append(esc(str(at(o, "sport")))).append("\" data-group=\"")
                        .append(esc(sportGroup(str(at(o, "sport"))))).append("\" data-dist=\"")
                        .append(d == null ? 0 : Math.round(d)).append("\" data-kmh=\"").append(Math.round(kmh * 100) / 100.0)
                        .append("\" data-dur=\"").append(dur == null ? 0 : Math.round(dur))
                        .append("\" data-elev=\"").append(Math.round(ElevationCorrection.gainOf(o)))
                        .append("\" data-start=\"").append(esc(str(at(o, "start"))))
                        .append("\" title=\"").append(esc(sportName(str(at(o, "sport")))))
                        .append(kmh > 0 ? " · " + fmtNum(kmh, 1) + " km/h" : "").append("\">")
                        .append(sportIcon(str(at(o, "sport")))).append(" ").append(esc(str(at(o, "name")))).append("</a>");
                dists.append(d == null || d <= 0 ? "<span class=\"muted\">–</span>"
                        : corrected ? "<span class=\"corr\" title=\"" + (str(at(o, "sport")).equals("open_water_swimming")
                                      ? "Estimated from swim time and pool pace; Garmin: " : "Corrected from the stroke count; Garmin: ")
                                      + (garmin == null ? "–" : fmtDist(garmin)) + "\">≈ " + fmtDist(d) + "</span>"
                        : "<span>" + fmtDist(d) + "</span>");
                paces.append("<span>").append(kmh > 0 ? esc(paceOrSpeed(str(at(o, "sport")), kmh)) : "<span class=\"muted\">–</span>").append("</span>");
                double up = ElevationCorrection.gainOf(o);
                elev += up;
                elevs.append(up < 1 ? "<span><span class=\"muted\">–</span></span>"
                        : ElevationCorrection.corrected(o) ? "<span class=\"corr\" title=\"Estimated: the altimeter went wrong; Garmin: "
                                + fmtNum(numOr(at(o, "elevationGain"), 0), 0) + " m\">≈ " + fmtNum(up, 0) + " m</span>"
                        : "<span>" + fmtNum(up, 0) + " m</span>");
                String st = str(at(o, "start"));
                if (firstStart == null && !st.isEmpty()) firstStart = st;
                starts.append("<span>").append(st.isEmpty() ? "<span class=\"muted\">–</span>" : esc(st)).append("</span>");
                durs.append("<span>").append(dur != null && dur > 0 ? fmtDur(dur) : "<span class=\"muted\">–</span>").append("</span>");
            }
            starts.append("</div>");
            durs.append("</div>");
            names.append("</div>");
            dists.append("</div>");
            paces.append("</div>");
            elevs.append("</div>");
            Double steps = num(s.get("steps"));
            h.append("<tr data-date=\"").append(e.date).append("\" data-steps=\"").append(steps == null ? 0 : Math.round(steps))
                    .append("\"><td data-value=\"").append(e.date.toString().replace("-", "")).append("\"><a href=\"").append(esc(e.href)).append("\">").append(e.date).append("</a></td><td>")
                    .append(e.date.getDayOfWeek().getDisplayName(TextStyle.SHORT, Locale.ENGLISH)).append("</td><td>")
                    .append(acts.isEmpty() ? "<span class=\"muted\">rest day</span>" : names).append("</td><td class=\"num\"")
                    .append(firstStart != null ? " data-value=\"" + minutesOf(firstStart) + "\">" + starts : ">").append("</td><td class=\"num\"")
                    .append(dist > 0 ? " data-value=\"" + Math.round(dist) + "\">" + dists : ">").append("</td><td class=\"num\"")
                    // One unit for every sport (pace and km/h alike): the first activity's speed.
                    .append(dist > 0 && firstKmh > 0 ? " data-value=\"" + Math.round(firstKmh * 100) / 100.0 + "\">" : ">")
                    .append(dist > 0 ? paces : "").append("</td><td class=\"num\"")
                    .append(elev >= 1 ? " data-value=\"" + Math.round(elev) + "\">" + elevs : ">").append("</td><td class=\"num\"").append(time > 0 ? " data-value=\"" + Math.round(time) + "\">" + durs : ">")
                    .append("</td><td class=\"num\">").append(kcal > 0 ? fmtNum(kcal, 0) : "").append("</td><td class=\"num\">")
                    .append(cell(s, "steps", 0)).append("</td><td class=\"num\">").append(cell(s, "sleepScore", 0))
                    .append("</td><td class=\"num\">").append(num(s.get("sleepSeconds")) == null ? "" : fmtDur(num(s.get("sleepSeconds"))))
                    .append("</td><td class=\"num\">").append(cell(s, "restingHR", 0)).append("</td><td class=\"num\">")
                    .append(cell(s, "hrv", 0)).append("</td><td class=\"num\">").append(cell(s, "bodyBatteryHigh", 0))
                    .append("</td><td class=\"num\">").append(cell(s, "avgStress", 0)).append("</td></tr>");
        }

        /** "HH:mm…" as minutes after midnight, to sort the start column; 0 when it is not a time. */
        private static int minutesOf(String hhmm) {
            var m = java.util.regex.Pattern.compile("^(\\d{1,2}):(\\d\\d)").matcher(hhmm);
            return m.find() ? Integer.parseInt(m.group(1)) * 60 + Integer.parseInt(m.group(2)) : 0;
        }

        /** Pace for sports where that is how you think about it (min/km, min/100 m), else km/h. */
        static String paceOrSpeed(String sport, double kmh) {
            String g = sportGroup(sport);
            if (g.equals("running") || g.equals("walking")) return fmtPace(kmh / 3.6, false);
            if (g.equals("swimming")) return fmtPace(kmh / 3.6, true);
            return fmtNum(kmh, 1) + " km/h";
        }

        /**
         * Garmin activity types that the overview counts together. Garmin's own parent types would put indoor and
         * outdoor rides in one group, so this follows how the rides are actually done; the data keeps Garmin's type.
         */
        private static final Map<String, String> SPORT_GROUPS = Map.ofEntries(
                Map.entry("road_biking", "cycling"),
                Map.entry("mountain_biking", "cycling"),
                Map.entry("cyclocross", "cycling"),
                Map.entry("gravel_cycling", "cycling"),
                Map.entry("virtual_ride", "indoor_cycling"),
                Map.entry("casual_walking", "walking"),
                Map.entry("hiking", "walking"),
                Map.entry("steps", "walking"),
                Map.entry("rowing_v2", "rowing_and_paddling"),
                Map.entry("kayaking_v2", "rowing_and_paddling"),
                Map.entry("paddling_v2", "rowing_and_paddling"),
                Map.entry("whitewater_rafting_v2", "rowing_and_paddling"),
                Map.entry("track_running", "running"),
                Map.entry("trail_running", "running"),
                Map.entry("obstacle_run", "running"),
                Map.entry("street_running", "running"),
                Map.entry("treadmill_running", "running"),
                Map.entry("badminton", "racket_sports"),
                Map.entry("table_tennis", "racket_sports"),
                Map.entry("multi_sport", "others"),
                Map.entry("breathwork", "others"),
                Map.entry("training", "others"),
                Map.entry("indoor_cardio", "others"),
                Map.entry("other", "others"),
                Map.entry("boating_v2", "others"),
                Map.entry("boating", "others"),
                Map.entry("motocross_v2", "others"),
                Map.entry("motocross", "others"),
                Map.entry("lap_swimming", "swimming"),
                Map.entry("open_water_swimming", "swimming"));

        /**
         * Activities ("date start") left out of the records only, because their numbers are not real; they still count in
         * the totals. 2012-12-13 20:33: a 53 km "run" of 8:53, not an actual run (confirmed by the user);
         * 2012-12-17 13:02: the same pattern (46 km in 8:48, also just named "running").
         */
        static final Set<String> NOT_A_RECORD = Set.of("2012-12-13 20:33", "2012-12-17 13:02");

        /** No record, best effort or segment time: the activities in {@link #NOT_A_RECORD}, and treadmill runs (their distance is the watch's estimate). */
        static boolean notARecord(String sport, String date, String start) {
            return NOT_A_RECORD.contains(date + " " + start) || sport.equals("treadmill_running");
        }

        /** "run" or "ride" for the activities that set records, best efforts and segment times, else "". */
        static String recordKind(String sport, String date, String start) {
            if (notARecord(sport, date, start)) return "";
            String g = sportGroup(sport);
            return g.equals("running") ? "run" : g.equals("cycling") ? "ride" : "";
        }

        /**
         * Activity types left out of the overview (tiles, totals and rows); the day report still shows them.
         * overland: a single 5-second recording without distance (2025-02-27), started by accident;
         * excluded: marked by hand in sport-overrides.tsv (someone else's activity, a trip partly by car).
         */
        static final Set<String> HIDDEN_SPORTS = Set.of("overland", SportCorrection.EXCLUDED);

        /** The day's activities as the overview counts them. */
        static List<Object> shown(Map<String, Object> summary) {
            List<Object> acts = Optional.ofNullable(asList(summary.get("activities"))).orElse(List.of());
            return acts.stream().filter(o -> !HIDDEN_SPORTS.contains(str(at(o, "sport"))) && !Boolean.TRUE.equals(at(o, "duplicate"))).toList();
        }

        /** The activity's section in its day report (#act0, #act1, …), counted over all activities, hidden ones too. */
        static int sectionOf(Map<String, Object> summary, Object activity) {
            List<Object> all = Optional.ofNullable(asList(summary.get("activities"))).orElse(List.of());
            for (int i = 0; i < all.size(); i++) if (all.get(i) == activity) return i;
            return Math.max(0, all.indexOf(activity));
        }

        /** Garmin's sport key for display, without its version suffix (kayaking_v2 → Kayaking). */
        static String sportName(String sport) {
            return humanize(sport.replaceAll("_v\\d+$", ""));
        }

        static String sportGroup(String sport) {
            return SPORT_GROUPS.getOrDefault(sport, sport);
        }

        /** The corrected distance where one exists (pool swims), else Garmin's. */
        static Double distanceOf(Object activity) {
            Double c = num(at(activity, "correctedDistance"));
            return c != null ? c : num(at(activity, "distance"));
        }

        private static String cell(Map<String, Object> s, String key, int decimals) {
            Double v = num(s.get(key));
            return v == null ? "" : fmtNum(v, decimals);
        }

        static final class Totals {
            int days, activeDays, activities;
            double dist, time, steps;
            /** Overview group → Garmin activity type → count. */
            Map<String, Map<String, Integer>> groups = new TreeMap<>();

            int count(String group) {
                return groups.get(group).values().stream().mapToInt(Integer::intValue).sum();
            }

            /** Groups with the most activities first (ties by name). */
            List<Map.Entry<String, Map<String, Integer>>> byCount() {
                return groups.entrySet().stream()
                        // "others" is the catch-all, so it always comes last.
                        .sorted(Comparator.<Map.Entry<String, Map<String, Integer>>, Boolean>comparing(g -> g.getKey().equals("others"))
                                .thenComparingInt(g -> -count(g.getKey()))
                                .thenComparing(Map.Entry::getKey))
                        .toList();
            }

            /** A group's Garmin types, most activities first. */
            static List<Map.Entry<String, Integer>> typesByCount(Map<String, Integer> types) {
                return types.entrySet().stream()
                        .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                        .toList();
            }

            void add(Entry e) {
                days++;
                List<Object> acts = shown(e.summary);
                if (!acts.isEmpty()) activeDays++;
                for (Object o : acts) {
                    activities++;
                    dist += numOr(distanceOf(o), 0);
                    time += numOr(at(o, "duration"), 0);
                    String sp = str(at(o, "sport"));
                    if (!sp.isEmpty()) groups.computeIfAbsent(sportGroup(sp), k -> new TreeMap<>()).merge(sp, 1, Integer::sum);
                }
                steps += numOr(e.summary.get("steps"), 0);
            }

            String line(boolean dutch) {
                StringBuilder s = new StringBuilder();
                s.append(days).append(dutch ? " dagen · " : " days · ").append(activities).append(dutch ? " activiteiten · " : " activities · ")
                        .append(fmtDist(dist)).append(" · ").append(fmtDur(time));
                if (!groups.isEmpty()) {
                    s.append(" · ");
                    groups.keySet().stream().sorted((a, b) -> count(b) - count(a))
                            .forEach(g -> s.append(sportIcon(g)).append(" ").append(count(g)).append("  "));
                }
                return s.toString().trim();
            }

            /** Large totals read better rounded: 123 138 km rather than 123 137.53 km. */
            static String bigDist(double m) {
                return m >= 1_000_000 ? fmtNum(Math.round(m / 1000), 0) + " km" : fmtDist(m);
            }

            /** 6 960 h rather than 6959:53:51; up to 100 hours as h:mm:ss. */
            static String bigDur(double s) {
                return s >= 100 * 3600 ? fmtNum(Math.round(s / 3600), 0) + " h" : fmtDur(s);
            }

            void tiles(StringBuilder h) {
                // The ids let the filter show the totals of what is selected.
                tile(h, fmtNum(days, 0), "Days", "Dagen", "tDays");
                tile(h, fmtNum(activities, 0), "Activities", "Activiteiten", "tActs");
                tile(h, bigDist(dist), "Total distance", "Totale afstand", "tDist");
                tile(h, bigDur(time), "Total activity time", "Totale activiteitstijd", "tTime");
                if (steps > 0) tile(h, fmtNum(steps, 0), "Steps", "Stappen", "tSteps");
                // The clickable activity tiles get their own grid, so they always start on a new row.
                h.append("</div><div class=\"tiles sports\">");
                for (var g : byCount()) {
                    String key = g.getKey();
                    h.append("<a class=\"tile link\" href=\"#sport=").append(esc(key)).append("\" data-sport=\"").append(esc(key))
                            .append("\" data-types=\"").append(esc(String.join(" ", g.getValue().keySet())))
                            .append("\" title=\"Show only ").append(esc(sportName(key)))
                            .append(" activities\" data-nl-title=\"Toon alleen ").append(esc(sportNameNl(key).toLowerCase(Locale.ROOT)))
                            .append("\" onclick=\"return toggleSport(this.dataset.sport)\"><div class=\"v\">")
                            .append(esc(sportIcon(key))).append(" <span class=\"n\">").append(count(key)).append("</span></div><div class=\"l\">").append(sportSpan(key));
                    if (g.getValue().size() > 1) {
                        h.append("<small class=\"subs\">");
                        // Only the names are swapped for Dutch: the counts (data-type) are updated by the filter.
                        for (var t : typesByCount(g.getValue())) {
                            String en = sportName(t.getKey()).toLowerCase(Locale.ROOT), nl = sportNameNl(t.getKey()).toLowerCase(Locale.ROOT);
                            h.append("<br><span data-type=\"").append(esc(t.getKey())).append("\">").append(t.getValue()).append("</span> ")
                                    .append(en.equals(nl) ? esc(en) : t(esc(en), esc(nl)));
                        }
                        h.append("</small>");
                    }
                    h.append("</div></a>");
                }
            }

            private static void tile(StringBuilder h, String v, String l, String nl, String id) {
                h.append("<div class=\"tile\"><div class=\"v\" id=\"").append(id).append("\">").append(esc(v)).append("</div><div class=\"l\" data-nl=\"")
                        .append(esc(esc(nl))).append("\">").append(esc(l)).append("</div></div>");
            }
        }
    }

    // ------------------------------------------------------------------ series

    static final class Series {
        final List<Long> xs = new ArrayList<>();
        final List<Double> ys = new ArrayList<>();

        void add(double x, Double y) {
            add((long) x, y);
        }

        void add(long x, Double y) {
            if (y == null) return;
            xs.add(x);
            ys.add(y);
        }

        int size() {
            return xs.size();
        }

        boolean isEmpty() {
            return validOnly().xs.isEmpty();
        }

        Series validOnly() {
            Series s = new Series();
            for (int i = 0; i < size(); i++) if (!Double.isNaN(ys.get(i))) s.add(xs.get(i), ys.get(i));
            return s;
        }

        Series positiveOnly() {
            Series s = new Series();
            for (int i = 0; i < size(); i++) s.add(xs.get(i), ys.get(i) < 0 ? Double.NaN : ys.get(i));
            return s;
        }

        Series clip(double lo, double hi) {
            Series s = new Series();
            for (int i = 0; i < size(); i++) {
                double y = ys.get(i);
                s.add(xs.get(i), y < lo || y > hi ? Double.NaN : y);
            }
            return s;
        }

        double min() {
            return ys.stream().filter(v -> !Double.isNaN(v)).mapToDouble(Double::doubleValue).min().orElse(0);
        }

        double max() {
            return ys.stream().filter(v -> !Double.isNaN(v)).mapToDouble(Double::doubleValue).max().orElse(0);
        }

        double avg() {
            return ys.stream().filter(v -> !Double.isNaN(v)).mapToDouble(Double::doubleValue).average().orElse(0);
        }

        double range() {
            return max() - min();
        }

        /** Averages into buckets; a bucket with only gaps stays a gap. Also splits on long time gaps. */
        Series downsample(int buckets) {
            Series out = new Series();
            if (size() == 0) return out;
            long x0 = xs.getFirst(), x1 = xs.getLast();
            long medianStep = size() > 2 ? Math.max(1, (x1 - x0) / (size() - 1)) : 1;
            if (size() <= buckets) {
                for (int i = 0; i < size(); i++) {
                    if (i > 0 && xs.get(i) - xs.get(i - 1) > Math.max(medianStep * 10, 600_000)) out.add(xs.get(i - 1) + 1, Double.NaN);
                    out.add(xs.get(i), ys.get(i));
                }
                return out;
            }
            double width = (x1 - x0 + 1) / (double) buckets;
            int i = 0;
            for (int b = 0; b < buckets; b++) {
                long end = (long) (x0 + (b + 1) * width);
                double sum = 0;
                int n = 0, total = 0;
                long sx = 0;
                while (i < size() && xs.get(i) < end) {
                    total++;
                    if (!Double.isNaN(ys.get(i))) {
                        sum += ys.get(i);
                        sx += xs.get(i) - x0;
                        n++;
                    }
                    i++;
                }
                if (total == 0) {
                    // No samples in this bucket (pause, watch off): break the line instead of bridging it.
                    if (out.size() > 0 && !Double.isNaN(out.ys.getLast())) out.add(end, Double.NaN);
                    continue;
                }
                if (n == 0) out.add(end, Double.NaN);
                else out.add(x0 + sx / n, sum / n);
            }
            return out;
        }
    }

    /** Converts a Garmin [[timestamp, ..., value], ...] array into a series. */
    private static Series pairs(Object arr, int valueIndex) {
        Series s = new Series();
        List<Object> l = asList(arr);
        if (l == null) return s;
        for (Object o : l) {
            List<Object> row = asList(o);
            if (row == null || row.size() <= valueIndex) continue;
            Double t = num(row.getFirst());
            Double v = num(row.get(valueIndex));
            if (t != null) s.add(t.longValue(), v == null ? Double.NaN : v);
        }
        return s;
    }

    /** Lat/long track from the FIT records, falling back to GPX. */
    private static List<double[]> track(Activity a) {
        if (a.fit != null) {
            List<double[]> t = fitTrack(a.fit);
            if (!t.isEmpty()) return t;
        }
        List<double[]> t = new ArrayList<>();
        if (a.gpx != null) {
            for (Element p : a.gpx.all("trkpt")) {
                Double lat = parseD(p.getAttribute("lat")), lon = parseD(p.getAttribute("lon"));
                if (lat != null && lon != null) t.add(new double[]{lat, lon});
            }
        }
        return t;
    }

    /** Lat/long points of the FIT records; cached on the file itself so it is freed together with the day. */
    private static List<double[]> fitTrack(FitFile f) {
        if (f.track == null) {
            List<double[]> t = new ArrayList<>();
            for (FitMessage r : f.messages(20)) {
                Double lat = r.scaled(0), lon = r.scaled(1);
                if (lat != null && lon != null) t.add(new double[]{lat, lon});
            }
            f.track = t;
        }
        return f.track;
    }

    private static String tcxSummary(Xml x) {
        List<Element> tps = x.all("Trackpoint");
        int pos = 0, hr = 0, alt = 0, cad = 0, spd = 0, watts = 0;
        for (Element tp : tps) {
            if (Xml.child(tp, "Position") != null) pos++;
            if (Xml.child(tp, "HeartRateBpm") != null) hr++;
            if (Xml.child(tp, "AltitudeMeters") != null) alt++;
            if (Xml.child(tp, "Cadence") != null) cad++;
            if (!Xml.textDeep(tp, "Speed").isEmpty()) spd++;
            if (!Xml.textDeep(tp, "Watts").isEmpty()) watts++;
        }
        StringBuilder s = new StringBuilder();
        s.append(x.all("Lap").size()).append(" laps, ").append(tps.size()).append(" trackpoints");
        if (!tps.isEmpty()) {
            s.append(" (with position ").append(pos).append(", heart rate ").append(hr).append(", altitude ").append(alt)
                    .append(", speed ").append(spd).append(", cadence ").append(cad).append(", power ").append(watts).append(")");
        }
        Element c = x.first("Creator");
        if (c != null) s.append(", device ").append(Xml.text(c, "Name"));
        return s.toString();
    }

    private static String gpxSummary(Xml x) {
        List<Element> pts = x.all("trkpt");
        int hr = 0, cad = 0, temp = 0, ele = 0;
        double minE = Double.MAX_VALUE, maxE = -Double.MAX_VALUE;
        for (Element p : pts) {
            if (!Xml.textDeep(p, "hr").isEmpty()) hr++;
            if (!Xml.textDeep(p, "cad").isEmpty()) cad++;
            if (!Xml.textDeep(p, "atemp").isEmpty()) temp++;
            Double e = parseD(Xml.text(p, "ele"));
            if (e != null) {
                ele++;
                minE = Math.min(minE, e);
                maxE = Math.max(maxE, e);
            }
        }
        StringBuilder s = new StringBuilder();
        s.append(x.all("trk").size()).append(" track(s), ").append(pts.size()).append(" GPS points");
        if (!pts.isEmpty()) {
            s.append(" (elevation ").append(ele).append(", heart rate ").append(hr).append(", cadence ").append(cad)
                    .append(", temperature ").append(temp).append(")");
            if (ele > 0) s.append(", elevation ").append(fmtNum(minE, 0)).append("–").append(fmtNum(maxE, 0)).append(" m");
            String t0 = Xml.text(pts.getFirst(), "time"), t1 = Xml.text(pts.getLast(), "time");
            if (!t0.isEmpty() && !t1.isEmpty()) s.append(", ").append(t0).append(" → ").append(t1);
        } else {
            s.append(" (no GPS — e.g. pool swim or indoor)");
        }
        return s.toString();
    }

    // ------------------------------------------------------------------ XML

    static final class Xml {
        final Document doc;

        Xml(Document doc) {
            this.doc = doc;
        }

        static Xml load(Path p) throws Exception {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            f.setExpandEntityReferences(false);
            return new Xml(f.newDocumentBuilder().parse(p.toFile()));
        }

        List<Element> all(String local) {
            NodeList nl = doc.getElementsByTagNameNS("*", local);
            List<Element> out = new ArrayList<>(nl.getLength());
            for (int i = 0; i < nl.getLength(); i++) out.add((Element) nl.item(i));
            return out;
        }

        Element first(String local) {
            NodeList nl = doc.getElementsByTagNameNS("*", local);
            return nl.getLength() == 0 ? null : (Element) nl.item(0);
        }

        static Element child(Element e, String local) {
            for (Node n = e.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (n instanceof Element c && local.equals(c.getLocalName())) return c;
            }
            return null;
        }

        static String text(Element e, String local) {
            Element c = child(e, local);
            return c == null ? "" : c.getTextContent().trim();
        }

        static String textDeep(Element e, String local) {
            NodeList nl = e.getElementsByTagNameNS("*", local);
            return nl.getLength() == 0 ? "" : nl.item(0).getTextContent().trim();
        }
    }

    // ------------------------------------------------------------------ JSON

    /** Small recursive-descent JSON parser producing Map / List / String / Long / Double / Boolean / null. */
    static final class Json {
        private final String s;
        private int i;

        private Json(String s) {
            this.s = s;
        }

        static Object parse(String s) {
            Json j = new Json(s);
            Object v = j.value();
            j.ws();
            if (j.i != s.length()) throw new IllegalArgumentException("Trailing data at " + j.i);
            return v;
        }

        static String compact(Object v, int max) {
            StringBuilder b = new StringBuilder();
            write(b, v);
            return b.length() > max ? b.substring(0, max) + "…" : b.toString();
        }

        private static void write(StringBuilder b, Object v) {
            if (v instanceof Map<?, ?> m) {
                b.append('{');
                boolean first = true;
                for (var e : m.entrySet()) {
                    if (!first) b.append(", ");
                    first = false;
                    b.append(e.getKey()).append(": ");
                    write(b, e.getValue());
                }
                b.append('}');
            } else if (v instanceof List<?> l) {
                b.append('[');
                for (int k = 0; k < l.size(); k++) {
                    if (k > 0) b.append(", ");
                    write(b, l.get(k));
                }
                b.append(']');
            } else b.append(v);
        }

        private void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        private Object value() {
            ws();
            if (i >= s.length()) throw new IllegalArgumentException("Unexpected end of JSON");
            char c = s.charAt(i);
            switch (c) {
                case '{' -> {
                    i++;
                    Map<String, Object> m = new LinkedHashMap<>();
                    ws();
                    if (s.charAt(i) == '}') {
                        i++;
                        return m;
                    }
                    while (true) {
                        ws();
                        String k = string();
                        ws();
                        expect(':');
                        m.put(k, value());
                        ws();
                        if (s.charAt(i) == ',') i++;
                        else {
                            expect('}');
                            return m;
                        }
                    }
                }
                case '[' -> {
                    i++;
                    List<Object> l = new ArrayList<>();
                    ws();
                    if (s.charAt(i) == ']') {
                        i++;
                        return l;
                    }
                    while (true) {
                        l.add(value());
                        ws();
                        if (s.charAt(i) == ',') i++;
                        else {
                            expect(']');
                            return l;
                        }
                    }
                }
                case '"' -> {
                    return string();
                }
                default -> {
                    if (s.startsWith("true", i)) {
                        i += 4;
                        return Boolean.TRUE;
                    }
                    if (s.startsWith("false", i)) {
                        i += 5;
                        return Boolean.FALSE;
                    }
                    if (s.startsWith("null", i)) {
                        i += 4;
                        return null;
                    }
                    int st = i;
                    while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
                    String n = s.substring(st, i);
                    if (n.isEmpty()) throw new IllegalArgumentException("Unexpected '" + c + "' at " + st);
                    if (n.indexOf('.') < 0 && n.indexOf('e') < 0 && n.indexOf('E') < 0) {
                        try {
                            return Long.parseLong(n);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    return Double.parseDouble(n);
                }
            }
        }

        private void expect(char c) {
            if (i >= s.length() || s.charAt(i) != c) throw new IllegalArgumentException("Expected '" + c + "' at " + i);
            i++;
        }

        private String string() {
            expect('"');
            StringBuilder b = new StringBuilder();
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c != '\\') {
                    b.append(c);
                    continue;
                }
                char e = s.charAt(i++);
                switch (e) {
                    case 'n' -> b.append('\n');
                    case 't' -> b.append('\t');
                    case 'r' -> b.append('\r');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'u' -> {
                        b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                    }
                    default -> b.append(e);
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        return o instanceof List<?> l ? (List<Object>) l : null;
    }

    private static Map<String, Object> firstValue(Map<String, Object> m) {
        if (m == null || m.isEmpty()) return null;
        return asMap(m.values().iterator().next());
    }


    // ------------------------------------------------------------------ FIT

    record FitFieldDef(int num, int size, int baseType) {}

    record FitDevFieldDef(int num, int size, int devIndex) {}

    record FitDef(int global, boolean bigEndian, List<FitFieldDef> fields, List<FitDevFieldDef> devFields) {}

    record DevField(String name, int baseType, String units, double scale, double offset) {}

    static final class FitMessage {
        final int global;
        final Map<Integer, Object> fields = new LinkedHashMap<>();
        final Map<String, Object> dev = new LinkedHashMap<>();

        FitMessage(int global) {
            this.global = global;
        }

        boolean has(int f) {
            return fields.containsKey(f);
        }

        /** Raw (unscaled) numeric value, or null. */
        Double num(int f) {
            Object v = fields.get(f);
            return v instanceof Number n ? n.doubleValue() : null;
        }

        /** Value with profile scale/offset applied (semicircles become degrees). */
        Double scaled(int f) {
            Double raw = num(f);
            if (raw == null) return null;
            FitProfile.F pf = FitProfile.field(global, f);
            if (pf == null) return raw;
            if (pf.type().equals("semi")) return raw * (180.0 / 2147483648.0);
            return raw / pf.scale() - pf.offset();
        }

        double[] scaledArray(int f) {
            Object v = fields.get(f);
            FitProfile.F pf = FitProfile.field(global, f);
            double scale = pf == null ? 1 : pf.scale(), off = pf == null ? 0 : pf.offset();
            if (v instanceof Number n) return new double[]{n.doubleValue() / scale - off};
            if (v instanceof double[] a) {
                double[] r = new double[a.length];
                for (int k = 0; k < a.length; k++) r[k] = Double.isNaN(a[k]) ? 0 : a[k] / scale - off;
                return r;
            }
            return null;
        }

        /** Human-readable value with units, enum names and dates. */
        String display(int f) {
            Object v = fields.get(f);
            if (v == null) return "";
            FitProfile.F pf = FitProfile.field(global, f);
            if (v instanceof String s) return s;
            if (v instanceof double[] a) {
                StringBuilder b = new StringBuilder();
                for (int k = 0; k < a.length; k++) {
                    if (k > 0) b.append(", ");
                    b.append(Double.isNaN(a[k]) ? "–" : formatOne(pf, a[k], false));
                }
                if (pf != null && !pf.units().isEmpty()) b.append(' ').append(pf.units());
                return b.toString();
            }
            if (v instanceof byte[] bytes) {
                StringBuilder b = new StringBuilder("0x");
                for (byte x : bytes) b.append(String.format("%02x", x));
                return b.toString();
            }
            return formatOne(pf, ((Number) v).doubleValue(), true);
        }

        private static String formatOne(FitProfile.F pf, double raw, boolean withUnits) {
            if (pf == null) return trimNum(raw);
            switch (pf.type()) {
                case "time" -> {
                    return raw < 0x10000000 ? trimNum(raw) + " s" : DT.format(fitInstant(raw).atZone(ZoneId.systemDefault()));
                }
                case "localtime" -> {
                    return DT.format(LocalDateTime.ofEpochSecond((long) raw + 631065600L, 0, ZoneOffset.UTC));
                }
                case "semi" -> {
                    return String.format(Locale.ROOT, "%.6f°", raw * (180.0 / 2147483648.0));
                }
                case "dur" -> {
                    return fmtDur(raw / pf.scale());
                }
                default -> {
                    if (pf.type().startsWith("enum:")) {
                        Map<Integer, String> m = FitProfile.ENUMS.get(pf.type().substring(5));
                        String n = m == null ? null : m.get((int) raw);
                        return n != null ? n : trimNum(raw);
                    }
                }
            }
            double v = raw / pf.scale() - pf.offset();
            String s = trimNum(v);
            return withUnits && !pf.units().isEmpty() ? s + " " + pf.units() : s;
        }
    }

    static final class FitFile {
        int protocol;
        int profile;
        final List<FitMessage> messages = new ArrayList<>();
        final Map<String, DevField> developerFields = new LinkedHashMap<>();
        private final Map<Integer, List<FitMessage>> index = new HashMap<>();
        List<double[]> track;

        List<FitMessage> messages(int global) {
            return index.getOrDefault(global, List.of());
        }

        FitMessage first(int global) {
            List<FitMessage> l = messages(global);
            return l.isEmpty() ? null : l.getFirst();
        }

        int count(int global) {
            return messages(global).size();
        }

        String summary() {
            Map<Integer, Integer> counts = new TreeMap<>();
            for (FitMessage m : messages) counts.merge(m.global, 1, Integer::sum);
            StringBuilder s = new StringBuilder();
            s.append(messages.size()).append(" messages: ");
            List<Map.Entry<Integer, Integer>> top = new ArrayList<>(counts.entrySet());
            top.sort((a, b) -> b.getValue() - a.getValue());
            int n = 0;
            for (var e : top) {
                if (n++ >= 8) {
                    s.append(", +").append(top.size() - 8).append(" more types");
                    break;
                }
                if (n > 1) s.append(", ");
                s.append(e.getValue()).append(" ").append(FitProfile.MESG_NAMES.getOrDefault(e.getKey(), "#" + e.getKey()));
            }
            return s.toString();
        }

        static FitFile parse(byte[] b) {
            if (b.length < 12) throw new IllegalArgumentException("Too short for a FIT file");
            int hs = b[0] & 0xff;
            FitFile f = new FitFile();
            f.protocol = b[1] & 0xff;
            f.profile = (b[2] & 0xff) | (b[3] & 0xff) << 8;
            long dataSize = (b[4] & 0xffL) | (b[5] & 0xffL) << 8 | (b[6] & 0xffL) << 16 | (b[7] & 0xffL) << 24;
            if (b[8] != '.' || b[9] != 'F' || b[10] != 'I' || b[11] != 'T') throw new IllegalArgumentException("Missing .FIT signature");
            int pos = hs;
            long end = Math.min(b.length, hs + dataSize);
            FitDef[] defs = new FitDef[16];
            long lastTs = 0;
            ByteBuffer buf = ByteBuffer.wrap(b);
            while (pos < end) {
                int h = b[pos++] & 0xff;
                if ((h & 0x80) != 0) {
                    int local = (h >> 5) & 0x3;
                    int off = h & 0x1f;
                    long ts = (lastTs & ~0x1FL) + off;
                    if (off < (lastTs & 0x1F)) ts += 0x20;
                    lastTs = ts;
                    FitDef d = defs[local];
                    if (d == null) throw new IllegalArgumentException("Compressed record without definition at " + pos);
                    FitMessage m = new FitMessage(d.global);
                    pos = readData(f, buf, b, pos, d, m);
                    m.fields.put(253, (double) ts);
                    f.add(m);
                } else if ((h & 0x40) != 0) {
                    int local = h & 0x0f;
                    pos++; // reserved
                    boolean big = b[pos++] == 1;
                    int global = big ? ((b[pos] & 0xff) << 8 | (b[pos + 1] & 0xff)) : ((b[pos] & 0xff) | (b[pos + 1] & 0xff) << 8);
                    pos += 2;
                    int n = b[pos++] & 0xff;
                    List<FitFieldDef> fields = new ArrayList<>(n);
                    for (int k = 0; k < n; k++, pos += 3) fields.add(new FitFieldDef(b[pos] & 0xff, b[pos + 1] & 0xff, b[pos + 2] & 0xff));
                    List<FitDevFieldDef> dev = new ArrayList<>();
                    if ((h & 0x20) != 0) {
                        int nd = b[pos++] & 0xff;
                        for (int k = 0; k < nd; k++, pos += 3) dev.add(new FitDevFieldDef(b[pos] & 0xff, b[pos + 1] & 0xff, b[pos + 2] & 0xff));
                    }
                    defs[local] = new FitDef(global, big, fields, dev);
                } else {
                    FitDef d = defs[h & 0x0f];
                    if (d == null) throw new IllegalArgumentException("Data record without definition at " + pos);
                    FitMessage m = new FitMessage(d.global);
                    pos = readData(f, buf, b, pos, d, m);
                    Double ts = m.num(253);
                    if (ts != null) lastTs = ts.longValue();
                    f.add(m);
                    if (d.global == 206) f.registerDevField(m);
                }
            }
            return f;
        }

        private void add(FitMessage m) {
            messages.add(m);
            index.computeIfAbsent(m.global, k -> new ArrayList<>()).add(m);
        }

        private void registerDevField(FitMessage m) {
            Double di = m.num(0), fn = m.num(1), bt = m.num(2);
            if (di == null || fn == null) return;
            Object name = m.fields.get(3);
            Object units = m.fields.get(8);
            double scale = Optional.ofNullable(m.num(6)).orElse(1.0);
            double offset = Optional.ofNullable(m.num(7)).orElse(0.0);
            developerFields.put(di.intValue() + ":" + fn.intValue(), new DevField(
                    name == null ? "dev " + di.intValue() + ":" + fn.intValue() : name.toString(),
                    bt == null ? 0x0D : bt.intValue(), units == null ? "" : units.toString(), scale == 0 ? 1 : scale, offset));
        }

        private static int readData(FitFile f, ByteBuffer buf, byte[] b, int pos, FitDef d, FitMessage m) {
            buf.order(d.bigEndian ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN);
            for (FitFieldDef fd : d.fields) {
                Object v = readValue(buf, b, pos, fd.size, fd.baseType);
                if (v != null) m.fields.put(fd.num, v);
                pos += fd.size;
            }
            for (FitDevFieldDef dd : d.devFields) {
                DevField df = f.developerFields.get(dd.devIndex + ":" + dd.num);
                Object v = readValue(buf, b, pos, dd.size, df == null ? 0x0D : df.baseType);
                if (v != null) {
                    String name = df == null ? "dev " + dd.devIndex + ":" + dd.num : df.name;
                    String units = df == null || df.units.isEmpty() ? "" : " " + df.units;
                    String shown;
                    if (v instanceof Number n && df != null) shown = trimNum(n.doubleValue() / df.scale - df.offset) + units;
                    else if (v instanceof double[] a) {
                        StringBuilder sb = new StringBuilder();
                        for (double x : a) sb.append(sb.isEmpty() ? "" : ", ").append(trimNum(x));
                        shown = sb + units;
                    } else shown = v + units;
                    m.dev.put(name, shown);
                }
                pos += dd.size;
            }
            return pos;
        }

        private static int baseSize(int t) {
            return switch (t & 0x1F) {
                case 0, 1, 2, 7, 10, 13 -> 1;
                case 3, 4, 11 -> 2;
                case 5, 6, 8, 12 -> 4;
                case 9, 14, 15, 16 -> 8;
                default -> 1;
            };
        }

        private static Object readValue(ByteBuffer buf, byte[] b, int pos, int size, int baseType) {
            int t = baseType & 0x1F;
            if (pos + size > b.length) return null;
            if (t == 7) {
                int len = 0;
                while (len < size && b[pos + len] != 0) len++;
                if (len == 0) return null;
                return new String(b, pos, len, StandardCharsets.UTF_8);
            }
            int bs = baseSize(t);
            if (t == 13 || size % bs != 0) {
                boolean allFF = true;
                for (int k = 0; k < size; k++) if (b[pos + k] != (byte) 0xFF) allFF = false;
                if (allFF) return null;
                if (size == 1) return (double) (b[pos] & 0xff);
                byte[] out = new byte[size];
                System.arraycopy(b, pos, out, 0, size);
                return out;
            }
            int count = size / bs;
            double[] vals = new double[count];
            boolean anyValid = false;
            for (int k = 0; k < count; k++) {
                int p = pos + k * bs;
                double v;
                boolean invalid;
                switch (t) {
                    case 0, 2 -> {
                        int x = b[p] & 0xff;
                        invalid = x == 0xFF;
                        v = x;
                    }
                    case 10 -> {
                        int x = b[p] & 0xff;
                        invalid = x == 0;
                        v = x;
                    }
                    case 1 -> {
                        int x = b[p];
                        invalid = x == 0x7F;
                        v = x;
                    }
                    case 3 -> {
                        short x = buf.getShort(p);
                        invalid = x == 0x7FFF;
                        v = x;
                    }
                    case 4, 11 -> {
                        int x = buf.getShort(p) & 0xffff;
                        invalid = t == 4 ? x == 0xFFFF : x == 0;
                        v = x;
                    }
                    case 5 -> {
                        int x = buf.getInt(p);
                        invalid = x == 0x7FFFFFFF;
                        v = x;
                    }
                    case 6, 12 -> {
                        long x = buf.getInt(p) & 0xffffffffL;
                        invalid = t == 6 ? x == 0xFFFFFFFFL : x == 0;
                        v = x;
                    }
                    case 8 -> {
                        int bits = buf.getInt(p);
                        invalid = bits == 0xFFFFFFFF;
                        v = Float.intBitsToFloat(bits);
                    }
                    case 9 -> {
                        long bits = buf.getLong(p);
                        invalid = bits == 0xFFFFFFFFFFFFFFFFL;
                        v = Double.longBitsToDouble(bits);
                    }
                    case 14 -> {
                        long x = buf.getLong(p);
                        invalid = x == 0x7FFFFFFFFFFFFFFFL;
                        v = x;
                    }
                    default -> { // 15 uint64, 16 uint64z
                        long x = buf.getLong(p);
                        invalid = t == 15 ? x == -1L : x == 0;
                        v = x < 0 ? x + 18446744073709551616.0 : x;
                    }
                }
                vals[k] = invalid ? Double.NaN : v;
                anyValid |= !invalid;
            }
            if (!anyValid) return null;
            return count == 1 ? (Object) vals[0] : vals;
        }
    }

    private static Instant fitInstant(double fitSeconds) {
        return Instant.ofEpochSecond((long) fitSeconds + 631065600L);
    }

    /** Subset of the Garmin FIT SDK profile: message names, field names, scales, units and enums. */
    static final class FitProfile {
        record F(String name, double scale, double offset, String units, String type) {}

        static final Map<Integer, String> MESG_NAMES = new HashMap<>();
        static final Map<Integer, Map<Integer, F>> FIELDS = new HashMap<>();
        static final Map<String, Map<Integer, String>> ENUMS = new HashMap<>();
        static final Map<Integer, String> LOCAL_DEVICE_TYPE = new HashMap<>();
        static final Map<Integer, String> ANTPLUS_DEVICE_TYPE = new HashMap<>();

        static F field(int mesg, int num) {
            if (num == 253) return new F("timestamp", 1, 0, "", "time");
            if (num == 254) return new F("message_index", 1, 0, "", "num");
            if (num == 250) return new F("part_index", 1, 0, "", "num");
            Map<Integer, F> m = FIELDS.get(mesg);
            return m == null ? null : m.get(num);
        }

        private static void enumOf(String name, String spec) {
            Map<Integer, String> m = new HashMap<>();
            for (String part : spec.split(",")) {
                String[] kv = part.trim().split("=");
                m.put(Integer.parseInt(kv[0].trim()), kv[1].trim());
            }
            ENUMS.put(name, m);
        }

        /**
         * Field spec: {@code num name [time|localtime|semi|dur|enum:x] [/scale] [-offset] [units]; ...}
         */
        private static void mesg(int num, String name, String spec) {
            MESG_NAMES.put(num, name);
            Map<Integer, F> m = new HashMap<>();
            for (String part : spec.split(";")) {
                String[] t = part.trim().split("\\s+");
                if (t.length < 2) continue;
                int fn = Integer.parseInt(t[0]);
                double scale = 1, offset = 0;
                String type = "num", units = "";
                for (int k = 2; k < t.length; k++) {
                    String x = t[k];
                    if (x.equals("time") || x.equals("localtime") || x.equals("semi") || x.startsWith("enum:")) type = x;
                    else if (x.equals("dur")) type = "dur";
                    else if (x.startsWith("/")) scale = Double.parseDouble(x.substring(1));
                    else if (x.startsWith("-") && x.length() > 1 && Character.isDigit(x.charAt(1))) offset = Double.parseDouble(x.substring(1));
                    else units = x;
                }
                m.put(fn, new F(t[1], scale, offset, units, type));
            }
            FIELDS.put(num, m);
        }

        static {
            enumOf("sport", "0=generic,1=running,2=cycling,3=transition,4=fitness_equipment,5=swimming,6=basketball,7=soccer,8=tennis,"
                    + "9=american_football,10=training,11=walking,12=cross_country_skiing,13=alpine_skiing,14=snowboarding,15=rowing,"
                    + "16=mountaineering,17=hiking,18=multisport,19=paddling,20=flying,21=e_biking,22=motorcycling,23=boating,24=driving,"
                    + "25=golf,26=hang_gliding,27=horseback_riding,28=hunting,29=fishing,30=inline_skating,31=rock_climbing,32=sailing,"
                    + "33=ice_skating,34=sky_diving,35=snowshoeing,36=snowmobiling,37=stand_up_paddleboarding,38=surfing,39=wakeboarding,"
                    + "40=water_skiing,41=kayaking,42=rafting,43=windsurfing,44=kitesurfing,45=tactical,46=jumpmaster,47=boxing,"
                    + "48=floor_climbing,53=diving,62=hiit,64=racket,67=meditation,69=disc_golf,83=dance,84=jump_rope,254=all");
            enumOf("sub_sport", "0=generic,1=treadmill,2=street,3=trail,4=track,5=spin,6=indoor_cycling,7=road,8=mountain,9=downhill,"
                    + "10=recumbent,11=cyclocross,12=hand_cycling,13=track_cycling,14=indoor_rowing,15=elliptical,16=stair_climbing,"
                    + "17=lap_swimming,18=open_water,19=flexibility_training,20=strength_training,21=warm_up,22=match,23=exercise,"
                    + "24=challenge,25=indoor_skiing,26=cardio_training,27=indoor_walking,28=e_bike_fitness,29=bmx,30=casual_walking,"
                    + "31=speed_walking,32=bike_to_run_transition,33=run_to_bike_transition,34=swim_to_bike_transition,35=atv,"
                    + "36=motocross,37=backcountry,38=resort,39=rc_drone,40=wingsuit,41=whitewater,42=skate_skiing,43=yoga,44=pilates,"
                    + "45=indoor_running,46=gravel_cycling,47=e_bike_mountain,48=commuting,49=mixed_surface,50=navigate,51=track_me,"
                    + "52=map,58=virtual_activity,59=obstacle,62=breathing,67=ultra,68=indoor_climbing,69=bouldering,70=hiit,254=all");
            enumOf("event", "0=timer,3=workout,4=workout_step,5=power_down,6=power_up,7=off_course,8=session,9=lap,10=course_point,"
                    + "11=battery,12=virtual_partner_pace,13=hr_high_alert,14=hr_low_alert,15=speed_high_alert,16=speed_low_alert,"
                    + "17=cad_high_alert,18=cad_low_alert,19=power_high_alert,20=power_low_alert,21=recovery_hr,22=battery_low,"
                    + "23=time_duration_alert,24=distance_duration_alert,25=calorie_duration_alert,26=activity,27=fitness_equipment,"
                    + "28=length,32=user_marker,33=sport_point,36=calibration,42=front_gear_change,43=rear_gear_change,"
                    + "44=rider_position_change,45=elev_high_alert,46=elev_low_alert,47=comm_timeout,75=radar_threat_alert");
            enumOf("event_type", "0=start,1=stop,2=consecutive_depreciated,3=marker,4=stop_all,5=begin_depreciated,6=end_depreciated,"
                    + "7=end_all_depreciated,8=stop_disable,9=stop_disable_all");
            enumOf("manufacturer", "1=garmin,2=garmin_fr405_antfs,13=dynastream_oem,15=dynastream,23=suunto,32=wahoo_fitness,"
                    + "69=stages_cycling,89=tacx,123=polar_electro,255=development,260=zwift,263=favero_electronics,265=strava");
            enumOf("lap_trigger", "0=manual,1=time,2=distance,3=position_start,4=position_lap,5=position_waypoint,6=position_marked,"
                    + "7=session_end,8=fitness_equipment");
            enumOf("session_trigger", "0=activity_end,1=manual,2=auto_multi_sport,3=fitness_equipment");
            enumOf("intensity", "0=active,1=rest,2=warmup,3=cooldown,4=recovery,5=interval,6=other");
            enumOf("swim_stroke", "0=freestyle,1=backstroke,2=breaststroke,3=butterfly,4=drill,5=mixed,6=im");
            enumOf("length_type", "0=idle,1=active");
            enumOf("file", "1=device,2=settings,3=sport,4=activity,5=workout,6=course,7=schedules,9=weight,10=totals,11=goals,"
                    + "14=blood_pressure,15=monitoring_a,20=activity_summary,28=monitoring_daily,32=monitoring_b,34=segment,"
                    + "35=segment_list,40=exd_configuration");
            enumOf("gender", "0=female,1=male");
            enumOf("activity", "0=manual,1=auto_multi_sport");
            enumOf("battery_status", "1=new,2=good,3=ok,4=low,5=critical,6=charging,7=unknown");
            enumOf("source_type", "0=ant,1=antplus,2=bluetooth,3=bluetooth_low_energy,4=wifi,5=local");
            enumOf("hr_zone_calc", "0=custom,1=percent_max_hr,2=percent_hrr,3=percent_lthr");
            enumOf("pwr_zone_calc", "0=custom,1=percent_ftp");
            enumOf("display_measure", "0=metric,1=statute,2=nautical");
            enumOf("display_heart", "0=bpm,1=max,2=reserve");
            enumOf("display_position", "0=degree,1=degree_minute,2=degree_minute_second");
            enumOf("language", "0=english,1=french,2=italian,3=german,4=spanish,5=croatian,6=czech,7=danish,8=dutch,9=finnish,"
                    + "10=greek,11=hungarian,12=norwegian,13=polish,14=portuguese,15=slovakian,16=slovenian,17=swedish,18=russian,"
                    + "19=turkish,20=latvian,21=ukrainian,22=arabic,23=farsi,24=bulgarian,25=romanian,26=chinese,27=japanese,"
                    + "28=korean,29=taiwanese,30=thai,31=hebrew,32=brazilian_portuguese,33=indonesian,34=malaysian,35=vietnamese");
            enumOf("split_type", "1=ascent_split,2=descent_split,3=interval_active,4=interval_rest,5=interval_warmup,"
                    + "6=interval_cooldown,7=interval_recovery,8=interval_other,9=climb_active,10=climb_rest,11=surf_active,"
                    + "12=run_active,13=run_rest,14=workout_round,17=rwd_run,18=rwd_walk,21=windsurf_active,22=rwd_stand,"
                    + "23=transition,28=ski_lift_split,29=ski_run_split");
            enumOf("mesg", "18=session,19=lap,101=length,312=split");

            LOCAL_DEVICE_TYPE.putAll(Map.ofEntries(Map.entry(0, "gps"), Map.entry(1, "glonass"), Map.entry(2, "gps_glonass"),
                    Map.entry(3, "accelerometer"), Map.entry(4, "barometer"), Map.entry(5, "temperature"), Map.entry(10, "wrist_heart_rate"),
                    Map.entry(12, "sensor_hub"), Map.entry(9, "watch"), Map.entry(11, "gps_galileo?"), Map.entry(13, "bluetooth?")));
            ANTPLUS_DEVICE_TYPE.putAll(Map.ofEntries(Map.entry(1, "antfs"), Map.entry(11, "bike_power"), Map.entry(12, "environment_sensor_legacy"),
                    Map.entry(15, "multi_sport_speed_distance"), Map.entry(16, "control"), Map.entry(17, "fitness_equipment"),
                    Map.entry(18, "blood_pressure"), Map.entry(19, "geocache_node"), Map.entry(20, "light_electric_vehicle"),
                    Map.entry(25, "env_sensor"), Map.entry(26, "racquet"), Map.entry(27, "control_hub"), Map.entry(31, "muscle_oxygen"),
                    Map.entry(34, "shifting"), Map.entry(35, "bike_light_main"), Map.entry(36, "bike_light_shared"), Map.entry(38, "exd"),
                    Map.entry(40, "bike_radar"), Map.entry(46, "bike_aero"), Map.entry(119, "weight_scale"), Map.entry(120, "heart_rate"),
                    Map.entry(121, "bike_speed_cadence"), Map.entry(122, "bike_cadence"), Map.entry(123, "bike_speed"),
                    Map.entry(124, "stride_speed_distance")));

            MESG_NAMES.putAll(Map.ofEntries(Map.entry(1, "capabilities"), Map.entry(2, "device_settings"), Map.entry(4, "hrm_profile"),
                    Map.entry(5, "sdm_profile"), Map.entry(6, "bike_profile"), Map.entry(9, "power_zone"), Map.entry(10, "met_zone"),
                    Map.entry(13, "training_settings"), Map.entry(15, "goal"), Map.entry(26, "workout"), Map.entry(27, "workout_step"),
                    Map.entry(28, "schedule"), Map.entry(30, "weight_scale"), Map.entry(31, "course"), Map.entry(32, "course_point"),
                    Map.entry(33, "totals"), Map.entry(35, "software"), Map.entry(37, "file_capabilities"), Map.entry(38, "mesg_capabilities"),
                    Map.entry(39, "field_capabilities"), Map.entry(51, "blood_pressure"), Map.entry(53, "speed_zone"),
                    Map.entry(55, "monitoring"), Map.entry(72, "training_file"), Map.entry(80, "ant_rx"), Map.entry(81, "ant_tx"),
                    Map.entry(82, "ant_channel_id"), Map.entry(103, "monitoring_info"), Map.entry(105, "pad"), Map.entry(106, "slave_device"),
                    Map.entry(127, "connectivity"), Map.entry(128, "weather_conditions"), Map.entry(129, "weather_alert"),
                    Map.entry(131, "cadence_zone"), Map.entry(132, "hr"), Map.entry(142, "segment_lap"), Map.entry(145, "memo_glob"),
                    Map.entry(148, "segment_id"), Map.entry(149, "segment_leaderboard_entry"), Map.entry(150, "segment_point"),
                    Map.entry(151, "segment_file"), Map.entry(158, "workout_session"), Map.entry(159, "watchface_settings"),
                    Map.entry(160, "gps_metadata"), Map.entry(161, "camera_event"), Map.entry(162, "timestamp_correlation"),
                    Map.entry(164, "gyroscope_data"), Map.entry(165, "accelerometer_data"), Map.entry(167, "three_d_sensor_calibration"),
                    Map.entry(169, "video_frame"), Map.entry(174, "obdii_data"), Map.entry(177, "nmea_sentence"),
                    Map.entry(178, "aviation_attitude"), Map.entry(184, "video"), Map.entry(188, "ohr_settings"),
                    Map.entry(200, "exd_screen_configuration"), Map.entry(201, "exd_data_field_configuration"),
                    Map.entry(202, "exd_data_concept_configuration"), Map.entry(208, "magnetometer_data"), Map.entry(209, "barometer_data"),
                    Map.entry(210, "one_d_sensor_calibration"), Map.entry(225, "set"), Map.entry(227, "stress_level"),
                    Map.entry(229, "max_met_data"), Map.entry(258, "dive_settings"), Map.entry(259, "dive_gas"), Map.entry(262, "dive_alarm"),
                    Map.entry(264, "exercise_title"), Map.entry(268, "dive_summary"), Map.entry(269, "spo2_data"), Map.entry(275, "sleep_level"),
                    Map.entry(285, "jump"), Map.entry(290, "beat_intervals"), Map.entry(297, "respiration_rate"), Map.entry(313, "split_summary"),
                    Map.entry(314, "climb_pro"), Map.entry(317, "tank_update"), Map.entry(319, "tank_summary"),
                    Map.entry(323, "sleep_assessment"), Map.entry(346, "hrv_status_summary"), Map.entry(370, "hrv_value"),
                    Map.entry(371, "raw_bbi"), Map.entry(375, "device_aux_battery_info")));

            mesg(0, "file_id", "0 type enum:file; 1 manufacturer enum:manufacturer; 2 product; 3 serial_number; 4 time_created time; 5 number; 8 product_name");
            mesg(49, "file_creator", "0 software_version; 1 hardware_version");
            mesg(3, "user_profile", "0 friendly_name; 1 gender enum:gender; 2 age years; 3 height /100 m; 4 weight /10 kg; 5 language enum:language;"
                    + "6 elev_setting enum:display_measure; 7 weight_setting enum:display_measure; 8 resting_heart_rate bpm;"
                    + "9 default_max_running_heart_rate bpm; 10 default_max_biking_heart_rate bpm; 11 default_max_heart_rate bpm;"
                    + "12 hr_setting enum:display_heart; 13 speed_setting enum:display_measure; 14 dist_setting enum:display_measure;"
                    + "16 power_setting; 17 activity_class; 18 position_setting enum:display_position; 21 temperature_setting enum:display_measure;"
                    + "22 local_id; 28 wake_time; 29 sleep_time; 30 height_setting enum:display_measure; 31 user_running_step_length /1000 m;"
                    + "32 user_walking_step_length /1000 m");
            mesg(7, "zones_target", "1 max_heart_rate bpm; 2 threshold_heart_rate bpm; 3 functional_threshold_power W; 5 hr_calc_type enum:hr_zone_calc; 7 pwr_calc_type enum:pwr_zone_calc");
            mesg(8, "hr_zone", "1 high_bpm bpm; 2 name");
            mesg(12, "sport", "0 sport enum:sport; 1 sub_sport enum:sub_sport; 3 name");
            mesg(18, "session", "0 event enum:event; 1 event_type enum:event_type; 2 start_time time; 3 start_position_lat semi;"
                    + "4 start_position_long semi; 5 sport enum:sport; 6 sub_sport enum:sub_sport; 7 total_elapsed_time dur /1000;"
                    + "8 total_timer_time dur /1000; 9 total_distance /100 m; 10 total_cycles cycles; 11 total_calories kcal; 13 total_fat_calories kcal;"
                    + "14 avg_speed /1000 m/s; 15 max_speed /1000 m/s; 16 avg_heart_rate bpm; 17 max_heart_rate bpm; 18 avg_cadence rpm;"
                    + "19 max_cadence rpm; 20 avg_power W; 21 max_power W; 22 total_ascent m; 23 total_descent m; 24 total_training_effect /10;"
                    + "25 first_lap_index; 26 num_laps; 27 event_group; 28 trigger enum:session_trigger; 29 nec_lat semi; 30 nec_long semi;"
                    + "31 swc_lat semi; 32 swc_long semi; 33 num_lengths lengths; 34 normalized_power W; 35 training_stress_score /10 tss;"
                    + "36 intensity_factor /1000 if; 37 left_right_balance; 38 end_position_lat semi; 39 end_position_long semi;"
                    + "41 avg_stroke_count /10 strokes/lap; 42 avg_stroke_distance /100 m; 43 swim_stroke enum:swim_stroke; 44 pool_length /100 m;"
                    + "45 threshold_power W; 46 pool_length_unit enum:display_measure; 47 num_active_lengths lengths; 48 total_work J;"
                    + "49 avg_altitude /5 -500 m; 50 max_altitude /5 -500 m; 51 gps_accuracy m; 52 avg_grade /100 %; 53 avg_pos_grade /100 %;"
                    + "54 avg_neg_grade /100 %; 55 max_pos_grade /100 %; 56 max_neg_grade /100 %; 57 avg_temperature °C; 58 max_temperature °C;"
                    + "59 total_moving_time dur /1000; 60 avg_pos_vertical_speed /1000 m/s; 61 avg_neg_vertical_speed /1000 m/s;"
                    + "62 max_pos_vertical_speed /1000 m/s; 63 max_neg_vertical_speed /1000 m/s; 64 min_heart_rate bpm; 65 time_in_hr_zone /1000 s;"
                    + "69 avg_lap_time dur /1000; 70 best_lap_index; 71 min_altitude /5 -500 m; 89 avg_vertical_oscillation /10 mm;"
                    + "90 avg_stance_time_percent /100 %; 91 avg_stance_time /10 ms; 92 avg_fractional_cadence /128 rpm; 93 max_fractional_cadence /128 rpm;"
                    + "94 total_fractional_cycles /128 cycles; 110 sport_profile_name; 111 sport_index; 112 time_standing dur /1000; 113 stand_count;"
                    + "124 enhanced_avg_speed /1000 m/s; 125 enhanced_max_speed /1000 m/s; 126 enhanced_avg_altitude /5 -500 m;"
                    + "127 enhanced_min_altitude /5 -500 m; 128 enhanced_max_altitude /5 -500 m; 132 avg_vertical_ratio /100 %;"
                    + "133 avg_stance_time_balance /100 %; 134 avg_step_length /10 mm; 137 total_anaerobic_training_effect /10;"
                    + "139 avg_vam /1000 m/s; 150 min_temperature °C; 168 training_load_peak /65536; 169 enhanced_avg_respiration_rate /100 brpm;"
                    + "170 enhanced_max_respiration_rate /100 brpm; 180 enhanced_min_respiration_rate /100 brpm; 188 workout_feel; 189 workout_rpe /10;"
                    + "192 avg_spo2 %; 193 avg_stress; 196 resting_calories kcal; 197 hrv_sdrr ms; 198 hrv_rmssd ms; 199 total_fractional_ascent /100 m;"
                    + "200 total_fractional_descent /100 m");
            mesg(19, "lap", "0 event enum:event; 1 event_type enum:event_type; 2 start_time time; 3 start_position_lat semi; 4 start_position_long semi;"
                    + "5 end_position_lat semi; 6 end_position_long semi; 7 total_elapsed_time dur /1000; 8 total_timer_time dur /1000;"
                    + "9 total_distance /100 m; 10 total_cycles cycles; 11 total_calories kcal; 12 total_fat_calories kcal; 13 avg_speed /1000 m/s;"
                    + "14 max_speed /1000 m/s; 15 avg_heart_rate bpm; 16 max_heart_rate bpm; 17 avg_cadence rpm; 18 max_cadence rpm; 19 avg_power W;"
                    + "20 max_power W; 21 total_ascent m; 22 total_descent m; 23 intensity enum:intensity; 24 lap_trigger enum:lap_trigger;"
                    + "25 sport enum:sport; 26 event_group; 32 num_lengths lengths; 33 normalized_power W; 34 left_right_balance;"
                    + "35 first_length_index; 37 avg_stroke_distance /100 m; 38 swim_stroke enum:swim_stroke; 39 sub_sport enum:sub_sport;"
                    + "40 num_active_lengths lengths; 41 total_work J; 42 avg_altitude /5 -500 m; 43 max_altitude /5 -500 m; 44 gps_accuracy m;"
                    + "45 avg_grade /100 %; 46 avg_pos_grade /100 %; 47 avg_neg_grade /100 %; 48 max_pos_grade /100 %; 49 max_neg_grade /100 %;"
                    + "50 avg_temperature °C; 51 max_temperature °C; 52 total_moving_time dur /1000; 53 avg_pos_vertical_speed /1000 m/s;"
                    + "54 avg_neg_vertical_speed /1000 m/s; 55 max_pos_vertical_speed /1000 m/s; 56 max_neg_vertical_speed /1000 m/s;"
                    + "57 time_in_hr_zone /1000 s; 61 repetition_num; 62 min_altitude /5 -500 m; 63 min_heart_rate bpm; 71 wkt_step_index;"
                    + "74 opponent_score; 75 stroke_count; 76 zone_count; 77 avg_vertical_oscillation /10 mm; 78 avg_stance_time_percent /100 %;"
                    + "79 avg_stance_time /10 ms; 80 avg_fractional_cadence /128 rpm; 81 max_fractional_cadence /128 rpm;"
                    + "82 total_fractional_cycles /128 cycles; 98 time_standing dur /1000; 99 stand_count; 110 enhanced_avg_speed /1000 m/s;"
                    + "111 enhanced_max_speed /1000 m/s; 112 enhanced_avg_altitude /5 -500 m; 113 enhanced_min_altitude /5 -500 m;"
                    + "114 enhanced_max_altitude /5 -500 m; 118 avg_vertical_ratio /100 %; 119 avg_stance_time_balance /100 %;"
                    + "120 avg_step_length /10 mm; 121 avg_vam /1000 m/s; 136 enhanced_avg_respiration_rate /100 brpm;"
                    + "137 enhanced_max_respiration_rate /100 brpm; 149 total_grit; 150 total_flow; 151 jump_count; 153 avg_grit; 154 avg_flow;"
                    + "156 total_fractional_ascent /100 m; 157 total_fractional_descent /100 m; 158 avg_core_temperature /100 °C");
            mesg(20, "record", "0 position_lat semi; 1 position_long semi; 2 altitude /5 -500 m; 3 heart_rate bpm; 4 cadence rpm;"
                    + "5 distance /100 m; 6 speed /1000 m/s; 7 power W; 8 compressed_speed_distance; 9 grade /100 %; 10 resistance;"
                    + "11 time_from_course dur /1000; 12 cycle_length /100 m; 13 temperature °C; 17 speed_1s /16 m/s; 18 cycles; 19 total_cycles;"
                    + "28 compressed_accumulated_power W; 29 accumulated_power W; 30 left_right_balance; 31 gps_accuracy m;"
                    + "32 vertical_speed /1000 m/s; 33 calories kcal; 39 vertical_oscillation /10 mm; 40 stance_time_percent /100 %;"
                    + "41 stance_time /10 ms; 42 activity_type; 43 left_torque_effectiveness /2 %; 44 right_torque_effectiveness /2 %;"
                    + "45 left_pedal_smoothness /2 %; 46 right_pedal_smoothness /2 %; 47 combined_pedal_smoothness /2 %; 48 time128 /128 s;"
                    + "49 stroke_type; 50 zone; 51 ball_speed /100 m/s; 52 cadence256 /256 rpm; 53 fractional_cadence /128 rpm;"
                    + "54 total_hemoglobin_conc /100 g/dL; 57 saturated_hemoglobin_percent /10 %; 62 device_index; 67 left_pco mm; 68 right_pco mm;"
                    + "73 enhanced_speed /1000 m/s; 78 enhanced_altitude /5 -500 m; 81 battery_soc /2 %; 82 motor_power W;"
                    + "83 vertical_ratio /100 %; 84 stance_time_balance /100 %; 85 step_length /10 mm; 87 cycle_length16 /100 m;"
                    + "91 absolute_pressure Pa; 92 depth /1000 m; 93 next_stop_depth /1000 m; 94 next_stop_time s; 95 time_to_surface s;"
                    + "96 ndl_time s; 97 cns_load %; 98 n2_load %; 99 respiration_rate brpm; 108 enhanced_respiration_rate /100 brpm;"
                    + "114 grit; 115 flow; 116 current_stress /100; 117 ebike_travel_range km; 118 ebike_battery_level %;"
                    + "119 ebike_assist_mode; 120 ebike_assist_level_percent %; 123 air_time_remaining s; 124 pressure_sac /100 bar/min;"
                    + "125 volume_sac /100 L/min; 126 rmv /100 L/min; 127 ascent_rate /1000 m/s; 129 po2 /100 percent; 139 core_temperature /100 °C");
            mesg(21, "event", "0 event enum:event; 1 event_type enum:event_type; 2 data16; 3 data; 4 event_group; 7 score; 8 opponent_score;"
                    + "9 front_gear_num; 10 front_gear; 11 rear_gear_num; 12 rear_gear; 13 device_index; 14 activity_type; 15 start_timestamp time;"
                    + "21 radar_threat_level_max; 22 radar_threat_count; 23 radar_threat_avg_approach_speed /10 m/s; 24 radar_threat_max_approach_speed /10 m/s");
            mesg(23, "device_info", "0 device_index; 1 device_type; 2 manufacturer enum:manufacturer; 3 serial_number; 4 product;"
                    + "5 software_version /100; 6 hardware_version; 7 cum_operating_time dur; 10 battery_voltage /256 V; 11 battery_status enum:battery_status;"
                    + "18 sensor_position; 19 descriptor; 20 ant_transmission_type; 21 ant_device_number; 22 ant_network; 25 source_type enum:source_type;"
                    + "27 product_name; 32 battery_level %");
            mesg(34, "activity", "0 total_timer_time dur /1000; 1 num_sessions; 2 type enum:activity; 3 event enum:event; 4 event_type enum:event_type;"
                    + "5 local_timestamp localtime; 6 event_group");
            mesg(101, "length", "0 event enum:event; 1 event_type enum:event_type; 2 start_time time; 3 total_elapsed_time dur /1000;"
                    + "4 total_timer_time dur /1000; 5 total_strokes strokes; 6 avg_speed /1000 m/s; 7 swim_stroke enum:swim_stroke;"
                    + "9 avg_swimming_cadence strokes/min; 10 event_group; 11 total_calories kcal; 12 length_type enum:length_type;"
                    + "18 player_score; 19 opponent_score; 20 stroke_count; 21 zone_count; 22 enhanced_avg_respiration_rate /100 brpm;"
                    + "23 enhanced_max_respiration_rate /100 brpm; 24 avg_respiration_rate brpm; 25 max_respiration_rate brpm");
            mesg(78, "hrv", "0 time /1000 s");
            mesg(206, "field_description", "0 developer_data_index; 1 field_definition_number; 2 fit_base_type_id; 3 field_name; 4 array;"
                    + "5 components; 6 scale; 7 offset; 8 units; 9 bits; 10 accumulate; 13 fit_base_unit_id; 14 native_mesg_num; 15 native_field_num");
            mesg(207, "developer_data_id", "0 developer_id; 1 application_id; 2 manufacturer_id enum:manufacturer; 3 developer_data_index; 4 application_version");
            mesg(216, "time_in_zone", "0 reference_mesg enum:mesg; 1 reference_index; 2 time_in_hr_zone /1000 s; 3 time_in_speed_zone /1000 s;"
                    + "4 time_in_cadence_zone /1000 s; 5 time_in_power_zone /1000 s; 6 hr_zone_high_boundary bpm; 7 speed_zone_high_boundary /1000 m/s;"
                    + "8 cadence_zone_high_bondary rpm; 9 power_zone_high_boundary W; 10 hr_calc_type enum:hr_zone_calc; 11 max_heart_rate bpm;"
                    + "12 resting_heart_rate bpm; 13 threshold_heart_rate bpm; 14 pwr_calc_type enum:pwr_zone_calc; 15 functional_threshold_power W");
            mesg(312, "split", "0 split_type enum:split_type; 1 total_elapsed_time dur /1000; 2 total_timer_time dur /1000; 3 total_distance /100 m;"
                    + "4 avg_speed /1000 m/s; 9 start_time time; 13 total_ascent m; 14 total_descent m; 21 start_position_lat semi;"
                    + "22 start_position_long semi; 23 end_position_lat semi; 24 end_position_long semi; 25 max_speed /1000 m/s;"
                    + "26 avg_vert_speed /1000 m/s; 27 end_time time; 28 total_calories kcal; 74 start_elevation /5 -500 m; 110 total_moving_time dur /1000");
            mesg(313, "split_summary", "0 split_type enum:split_type; 3 num_splits; 4 total_timer_time dur /1000; 5 total_distance /100 m;"
                    + "6 avg_speed /1000 m/s; 7 max_speed /1000 m/s; 8 total_ascent m; 9 total_descent m; 10 avg_heart_rate bpm;"
                    + "11 max_heart_rate bpm; 12 avg_vert_speed /1000 m/s; 13 total_calories kcal; 77 total_moving_time dur /1000");
            mesg(22, "device_aux", "");
            MESG_NAMES.remove(22);
            mesg(297, "respiration_rate", "0 respiration_rate /100 brpm");
            mesg(227, "stress_level", "0 stress_level_value; 1 stress_level_time time");
            mesg(229, "max_met_data", "0 update_time time; 2 vo2_max /10 mL/kg/min; 5 sport enum:sport; 6 sub_sport enum:sub_sport;"
                    + "8 max_met_category; 9 calibrated_data; 12 hr_source; 13 speed_source");
            mesg(346, "hrv_status_summary", "0 weekly_average /128 ms; 1 last_night_average /128 ms; 2 last_night_5_min_high /128 ms;"
                    + "3 baseline_low_upper /128 ms; 4 baseline_balanced_lower /128 ms; 5 baseline_balanced_upper /128 ms; 6 status");
            mesg(370, "hrv_value", "0 value /128 ms");
            mesg(285, "jump", "0 distance m; 1 height m; 2 rotations; 3 hang_time s; 4 score; 5 position_lat semi; 6 position_long semi;"
                    + "7 speed /1000 m/s; 8 enhanced_speed /1000 m/s");
            mesg(225, "set", "0 duration dur /1000; 3 repetitions; 4 weight /16 kg; 5 set_type; 6 start_time time; 7 category; 8 category_subtype;"
                    + "9 weight_display_unit; 10 message_index; 11 wkt_step_index");
            mesg(26, "workout", "4 sport enum:sport; 5 capabilities; 6 num_valid_steps; 8 wkt_name; 11 sub_sport enum:sub_sport; 14 pool_length /100 m");
            mesg(27, "workout_step", "0 wkt_step_name; 1 duration_type; 2 duration_value; 3 target_type; 4 target_value; 5 custom_target_value_low;"
                    + "6 custom_target_value_high; 7 intensity enum:intensity; 8 notes; 9 equipment");
            mesg(13, "training_settings", "");
            mesg(2, "device_settings", "0 active_time_zone; 1 utc_offset; 2 time_offset s; 4 time_mode; 5 time_zone_offset /4 h;"
                    + "12 backlight_mode; 36 activity_tracker_enabled; 39 clock_time time; 40 pages_enabled; 46 move_alert_enabled;"
                    + "47 date_mode; 55 display_orientation; 56 mounting_side; 57 default_page; 58 autosync_min_steps steps;"
                    + "59 autosync_min_time min; 80 lactate_threshold_autodetect_enabled; 86 ble_auto_upload_enabled; 89 auto_sync_frequency;"
                    + "90 auto_activity_detect; 94 number_of_screens; 95 smart_notification_display_orientation; 134 tap_interface; 174 tap_sensitivity");
            mesg(140, "#140", "");
            MESG_NAMES.remove(140);
        }
    }

    // ------------------------------------------------------------------ formatting

    /** TCX sport → Garmin's type key. */
    static String tcxSport(String sport) {
        return switch (sport) {
            case "Running" -> "running";
            case "Biking" -> "cycling";
            default -> "other";
        };
    }

    /**
     * A stand-in for Garmin's JSON summary, from a TCX file: the type, the start (GMT) and the totals of its laps, in
     * the same fields ({@code activityTypeDTO.typeKey}, {@code summaryDTO.startTimeGMT}, duration, distance, calories,
     * averageHR); "source" is "tcx". Null when the file has no laps.
     */
    static Map<String, Object> tcxAsJson(Xml tcx) {
        Element act = tcx.first("Activity");
        List<Element> laps = tcx.all("Lap");
        if (act == null || laps.isEmpty()) return null;
        double secs = 0, metres = 0, kcal = 0, hrSum = 0, hrSecs = 0;
        for (Element l : laps) {
            double t = tcxNum(Xml.text(l, "TotalTimeSeconds"), 0);
            secs += t;
            metres += tcxNum(Xml.text(l, "DistanceMeters"), 0);
            kcal += tcxNum(Xml.text(l, "Calories"), 0);
            Element hr = Xml.child(l, "AverageHeartRateBpm");
            double v = hr == null ? 0 : tcxNum(Xml.text(hr, "Value"), 0);
            if (v > 0) {
                hrSum += v * t;
                hrSecs += t;
            }
        }
        Map<String, Object> sum = new LinkedHashMap<>();
        String start = laps.getFirst().getAttribute("StartTime");
        if (start.length() >= 19) sum.put("startTimeGMT", start.substring(0, 19));
        sum.put("duration", secs);
        if (metres > 0) sum.put("distance", metres);
        if (kcal > 0) sum.put("calories", kcal);
        if (hrSecs > 0) sum.put("averageHR", (double) Math.round(hrSum / hrSecs));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", "tcx");
        out.put("activityTypeDTO", new LinkedHashMap<>(Map.of("typeKey", tcxSport(act.getAttribute("Sport")))));
        out.put("summaryDTO", sum);
        return out;
    }

    private static double tcxNum(String s, double or) {
        try {
            return s.isEmpty() ? or : Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return or;
        }
    }

    private static LocalDateTime parseGarminTime(String s) {
        String t = s.endsWith("Z") ? s.substring(0, s.length() - 1) : s;
        return LocalDateTime.parse(t);
    }

    private static final Pattern MS_KEY = Pattern.compile("(?i).*(timestamp|gmt|local|date|time|startgmt|endgmt).*");

    /** Best-effort formatting of a JSON scalar based on its key. */
    private static String prettyValue(String key, Object v) {
        if (v == null) return "—";
        if (v instanceof Boolean b) return b ? "yes" : "no";
        if (v instanceof String s) {
            if (s.matches("[A-Z0-9_]+") && s.contains("_") || s.matches("[A-Z]{3,}")) return humanize(s);
            return s;
        }
        if (!(v instanceof Number n)) return String.valueOf(v);
        double d = n.doubleValue();
        String k = key.toLowerCase(Locale.ROOT);
        if (d > 9.0e11 && d < 4.0e12 && MS_KEY.matcher(key).matches()) {
            Instant i = Instant.ofEpochMilli((long) d);
            return k.contains("local") ? DT.format(i.atZone(ZoneOffset.UTC)) : DT.format(i.atZone(ZoneId.systemDefault()));
        }
        if (k.endsWith("seconds") || k.endsWith("duration") && !k.contains("milli")) return fmtDur(d);
        if (k.contains("milliseconds") || k.endsWith("inmilliseconds")) return fmtDur(d / 1000);
        if ((k.endsWith("distance") || k.endsWith("meters")) && !k.contains("stroke") && d >= 1000) return fmtDist(d);
        if (k.contains("speed") && !k.contains("vertical") && d > 0 && d < 100) return fmtNum(d * 3.6, 2) + " km/h";
        return trimNum(d);
    }

    static String humanize(String key) {
        if (key == null || key.isEmpty()) return "";
        String s = key;
        if (s.matches("[A-Z0-9_]+")) {
            s = s.replaceAll("_\\d+$", "").replace('_', ' ').toLowerCase(Locale.ROOT);
        } else {
            s = s.replace('_', ' ').replaceAll("([a-z0-9])([A-Z])", "$1 $2").replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2");
            s = s.replace("DTO", "").replace("Dto", "").trim();
            s = s.toLowerCase(Locale.ROOT).replace(" gmt", " (GMT)").replace("hr ", "HR ").replace("vo2", "VO₂");
            if (s.endsWith(" hr")) s = s.substring(0, s.length() - 3) + " HR";
        }
        s = s.replaceAll("\\s+", " ").trim();
        return s.isEmpty() ? key : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    // ------------------------------------------------------------------ Dutch

    /**
     * Dutch for the fixed English texts of the reports and the overview (tile labels, headings, table headers, chart
     * titles), keyed by the English text as it appears in the HTML (so "&amp;" escaped). The page shows them when the
     * language is Dutch (see {@link Site#HEAD}); anything missing simply stays English.
     */
    private static final Map<String, String> NL = new HashMap<>();

    static {
        String[] pairs = {
                // tiles: day + activity
                "Activities", "Activiteiten", "Activity distance", "Activiteitsafstand", "Activity time", "Activiteitstijd",
                "Activity calories", "Activiteitscalorieën", "Steps", "Stappen", "Total burned", "Totaal verbruikt",
                "Resting HR", "Rusthartslag", "Sleep score", "Slaapscore", "Distance", "Afstand", "Duration", "Duur",
                "Moving time", "Beweegtijd", "Elapsed time", "Totale tijd", "Avg pace", "Gem. tempo", "Avg speed", "Gem. snelheid",
                "Avg moving speed", "Gem. beweegsnelheid", "Max speed", "Max. snelheid", "Avg heart rate", "Gem. hartslag",
                "Max heart rate", "Max. hartslag", "Min heart rate", "Min. hartslag", "Calories", "Calorieën",
                "Elevation gain", "Stijging", "Elevation loss", "Daling", "Max elevation", "Max. hoogte", "Min elevation", "Min. hoogte",
                "Avg cadence", "Gem. cadans", "Avg stroke rate", "Gem. slagfrequentie", "Avg power", "Gem. vermogen",
                "Normalized power", "Genormaliseerd vermogen", "Training load", "Trainingsbelasting",
                "Moderate int. min", "Matig int. min", "Vigorous int. min", "Intensief int. min", "Pool length", "Badlengte",
                "Active lengths", "Actieve banen", "Strokes", "Slagen", "Avg SWOLF", "Gem. SWOLF", "Avg strokes/length", "Gem. slagen/baan",
                "Avg temperature", "Gem. temperatuur", "Sweat loss (est.)", "Zweetverlies (schatting)", "Body battery", "Body Battery",
                "Primary benefit", "Belangrijkste effect",
                // tiles: wellness
                "Total distance", "Totale afstand", "Total calories", "Totaal calorieën", "Active calories", "Actieve calorieën",
                "Resting (BMR) calories", "Rustcalorieën (BMR)", "Min HR", "Min. hartslag", "Max HR", "Max. hartslag",
                "Moderate intensity", "Matige intensiteit", "Vigorous intensity", "Hoge intensiteit", "Floors up", "Verdiepingen op",
                "Floors down", "Verdiepingen af", "Avg stress", "Gem. stress", "Body battery high", "Body Battery hoogste",
                "Body battery low", "Body Battery laagste", "Body battery charged", "Body Battery opgeladen",
                "Body battery drained", "Body Battery verbruikt", "Body battery at wake", "Body Battery bij ontwaken",
                "Waking respiration", "Ademhaling (wakker)", "Avg SpO₂", "Gem. SpO₂", "Lowest SpO₂", "Laagste SpO₂",
                "Highly active", "Zeer actief", "Active", "Actief", "Sedentary", "Inactief", "Sleeping", "Slapen",
                "Asleep", "Geslapen", "Total sleep", "Totale slaap", "Deep", "Diep", "Light", "Licht", "REM", "REM", "Awake", "Wakker",
                "Times awake", "Keren wakker", "Avg sleep HR", "Gem. hartslag in slaap", "Avg respiration", "Gem. ademhaling",
                "Avg sleep stress", "Gem. stress in slaap", "Overnight HRV", "HRV 's nachts", "Body battery gained", "Body Battery gewonnen",
                "Restless moments", "Onrustige momenten", "Sleep need", "Slaapbehoefte", "This week", "Deze week",
                "Week moderate", "Week matig", "Week vigorous", "Week intensief", "Last night avg", "Gem. afgelopen nacht",
                "Highest 5-min", "Hoogste 5 min", "7-day avg", "Gem. 7 dagen", "Balanced range", "Gebalanceerd bereik", "Status", "Status",
                "Training status", "Trainingsstatus", "Acute load", "Acute belasting", "Acute:chronic ratio", "Acuut:chronisch-verhouding",
                "Load focus", "Belastingsfocus", "Endurance score", "Uithoudingsscore", "Hill score", "Heuvelscore",
                // stress / load bars
                "Rest", "Rust", "Low", "Laag", "Medium", "Gemiddeld", "High", "Hoog", "Activity", "Activiteit", "Not measured", "Niet gemeten",
                "Anaerobic", "Anaeroob", "High aerobic", "Hoog aeroob", "Low aerobic", "Laag aeroob",
                // headings
                "Source files", "Bronbestanden", "Over time", "Verloop", "Heart-rate zones", "Hartslagzones", "Laps", "Ronden",
                "Pool lengths", "Banen", "Devices &amp; sensors", "Apparaten &amp; sensoren", "Everything in the files", "Alles in de bestanden",
                "❤ Health &amp; wellness", "❤ Gezondheid &amp; welzijn", "Day summary", "Dagoverzicht", "Sleep", "Slaap",
                "Through the day", "Door de dag", "Stress breakdown", "Stressverdeling", "Body battery events", "Body Battery-gebeurtenissen",
                "Heart-rate variability", "Hartslagvariabiliteit", "Training readiness", "Trainingsgereedheid",
                "Fitness &amp; training status", "Conditie &amp; trainingsstatus", "Intensity minutes", "Intensiteitsminuten",
                "Everything in the file", "Alles in het bestand", "Records", "Records",
                // charts
                "Heart rate", "Hartslag", "Pace", "Tempo", "Speed", "Snelheid", "Elevation", "Hoogte", "Cadence", "Cadans", "Power", "Vermogen",
                "Respiration", "Ademhaling", "Temperature (device)", "Temperatuur (toestel)", "Seconds per active length", "Seconden per actieve baan",
                "Stress", "Stress", "Intensity minutes per 15 min", "Intensiteitsminuten per 15 min",
                "Heart rate during sleep", "Hartslag tijdens de slaap", "HRV during sleep", "HRV tijdens de slaap",
                "Body battery during sleep", "Body Battery tijdens de slaap", "HRV readings (5-min)", "HRV-metingen (5 min)",
                "Sleep stages", "Slaapfasen",
                // table headers
                "File", "Bestand", "Type", "Type", "Size", "Grootte", "Contains", "Bevat", "Start", "Start", "Corrected", "Gecorrigeerd",
                "Time", "Tijd", "Avg HR", "Gem. HS", "Max HR", "Max. HS", "Ascent", "Stijging", "Lengths", "Banen", "Stroke", "Slag",
                "Intensity", "Intensiteit", "Trigger", "Trigger", "Timer", "Timer", "SWOLF", "SWOLF", "Pace /100m", "Tempo /100m",
                "Stroke rate", "Slagfrequentie", "Index", "Index", "Manufacturer", "Fabrikant", "Product", "Product", "Serial", "Serienummer",
                "Software", "Software", "Source", "Bron", "Battery", "Batterij", "Event", "Gebeurtenis", "Data", "Gegevens",
                "Impact", "Effect", "Feedback", "Feedback", "Score", "Score", "Level", "Niveau", "Recovery time", "Hersteltijd",
                "HRV", "HRV", "Load (ACWR)", "Belasting (ACWR)", "Stress history", "Stressgeschiedenis", "Sleep history", "Slaapgeschiedenis",
                "Date", "Datum", "Day", "Dag", "Pace / speed", "Tempo / snelheid", "Climbed", "Hoogtemeters", "Start", "Start", "Activity kcal", "Activiteit kcal", "Body battery max", "Body Battery max.",
                "Max speed", "Max. snelheid", "Avg speed (ext)", "Gem. snelheid (ext)", "Trackpoints", "Trackpunten",
                // details
                "Garmin Connect summary — all fields", "Garmin Connect-samenvatting — alle velden",
                "FIT file — all messages", "FIT-bestand — alle berichten", "TCX file — laps, creator and track content", "TCX-bestand — ronden, maker en track",
                "GPX file — track content", "GPX-bestand — track", "Show all lengths", "Toon alle banen", "Events", "Gebeurtenissen",
        };
        for (int i = 0; i < pairs.length; i += 2) NL.putIfAbsent(pairs[i], pairs[i + 1]);
    }

    /** Dutch for a fixed English text (as HTML), or null. "Laps (12)" finds "Laps". */
    static String nl(String enHtml) {
        String n = NL.get(enHtml);
        if (n != null) return n;
        java.util.regex.Matcher m = COUNT_SUFFIX.matcher(enHtml);
        if (m.matches() && NL.containsKey(m.group(1))) return NL.get(m.group(1)) + m.group(2);
        return null;
    }

    private static final Pattern COUNT_SUFFIX = Pattern.compile("(.+?)( \\(\\d+\\))");

    /** {@code data-nl="…"} for a fixed English text (HTML) that has a Dutch version, else empty. */
    static String nlAttr(String enHtml) {
        String n = nl(enHtml);
        return n == null ? "" : " data-nl=\"" + esc(n) + "\"";
    }

    /** English HTML that turns into the given Dutch HTML when the page is in Dutch. */
    static String t(String en, String nl) {
        return "<span data-nl=\"" + esc(nl) + "\">" + en + "</span>";
    }

    /** A fixed English text (plain), escaped, in a span with its Dutch version when there is one. */
    static String tr(String en) {
        String n = nl(esc(en));
        return n == null ? esc(en) : "<span data-nl=\"" + esc(n) + "\">" + esc(en) + "</span>";
    }

    /** Headings and table headers made of a known text get their Dutch version (one pass over the finished page). */
    private static final Pattern PLAIN_TAG = Pattern.compile("<(th|h2|h3|summary|figcaption|span class=\"zl\")( title=\"[^\"<]*\"(?: data-nl-title=\"[^\"<]*\")?)?>([^<]+)(</|<)");

    static String localize(String html) {
        java.util.regex.Matcher m = PLAIN_TAG.matcher(html);
        StringBuilder out = new StringBuilder(html.length() + 4096);
        while (m.find()) {
            // A title (an explanation on hover) stays as it is; the text itself gets its Dutch version.
            String attr = m.group(2) == null ? "" : m.group(2), text = m.group(3).trim(), n = nl(text);
            String rep;
            if (n == null) rep = m.group(0);
            else if (m.group(4).equals("</")) rep = "<" + m.group(1) + attr + " data-nl=\"" + esc(n) + "\">" + m.group(3) + "</";
            // Text followed by more markup (a chip, a count): only the text itself is swapped.
            else rep = "<" + m.group(1) + attr + "><span data-nl=\"" + esc(n) + "\">" + m.group(3) + "</span><";
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(rep));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** Overview sport groups (and the common Garmin types) in Dutch; anything else keeps its English name. */
    private static final Map<String, String> SPORT_NL = Map.ofEntries(
            Map.entry("running", "Hardlopen"), Map.entry("cycling", "Fietsen"), Map.entry("walking", "Wandelen"),
            Map.entry("swimming", "Zwemmen"), Map.entry("indoor_cycling", "Indoor fietsen"),
            Map.entry("rowing_and_paddling", "Roeien en peddelen"), Map.entry("racket_sports", "Racketsporten"),
            Map.entry("others", "Overige"), Map.entry("other", "Overige"),
            Map.entry("road_biking", "Wegfietsen"), Map.entry("mountain_biking", "Mountainbiken"), Map.entry("gravel_cycling", "Gravelfietsen"),
            Map.entry("cyclocross", "Veldrijden"), Map.entry("virtual_ride", "Virtuele rit"), Map.entry("casual_walking", "Wandelen (rustig)"),
            Map.entry("hiking", "Wandeltocht"), Map.entry("steps", "Stappen"), Map.entry("rowing_v2", "Roeien"), Map.entry("rowing", "Roeien"),
            Map.entry("kayaking_v2", "Kajakken"), Map.entry("paddling_v2", "Peddelen"), Map.entry("whitewater_rafting_v2", "Wildwatervaren"),
            Map.entry("track_running", "Baanlopen"), Map.entry("trail_running", "Traillopen"), Map.entry("obstacle_run", "Hindernisloop"),
            Map.entry("street_running", "Straatlopen"), Map.entry("treadmill_running", "Loopband"), Map.entry("badminton", "Badminton"),
            Map.entry("table_tennis", "Tafeltennis"), Map.entry("multi_sport", "Multisport"), Map.entry("breathwork", "Ademhalingsoefening"),
            Map.entry("indoor_cardio", "Indoor cardio"), Map.entry("lap_swimming", "Baanzwemmen"), Map.entry("pool_swimming", "Baanzwemmen"),
            Map.entry("open_water_swimming", "Openwaterzwemmen"), Map.entry("strength_training", "Krachttraining"), Map.entry("yoga", "Yoga"),
            Map.entry("overland", "Over land"), Map.entry("tennis", "Tennis"), Map.entry("padel", "Padel"), Map.entry("squash", "Squash"));

    /** A Garmin sport key or overview group in Dutch (falls back to the English name). */
    static String sportNameNl(String sport) {
        String n = SPORT_NL.get(sport);
        return n != null ? n : Overview.sportName(sport);
    }

    /** A sport's English name in a span that turns Dutch with the page. */
    static String sportSpan(String sport) {
        String en = Overview.sportName(sport), n = sportNameNl(sport);
        return n.equals(en) ? esc(en) : t(esc(en), esc(n));
    }

    private static final String[] MONTHS_NL = {"januari", "februari", "maart", "april", "mei", "juni", "juli", "augustus",
            "september", "oktober", "november", "december"};
    private static final String[] DAYS_NL = {"maandag", "dinsdag", "woensdag", "donderdag", "vrijdag", "zaterdag", "zondag"};

    static String monthNl(LocalDate d) {
        return MONTHS_NL[d.getMonthValue() - 1];
    }

    static String weekdayNl(LocalDate d) {
        return DAYS_NL[d.getDayOfWeek().getValue() - 1];
    }

    static String sportIcon(String sport) {
        String s = sport.toLowerCase(Locale.ROOT);
        if (s.contains("swim")) return "🏊";
        if (s.contains("cycl") || s.contains("bik") || s.contains("ride")) return "🚴";
        if (s.contains("run")) return "🏃";
        if (s.contains("walk")) return "🚶";
        if (s.contains("hik")) return "🥾";
        if (s.contains("strength") || s.contains("training")) return "🏋";
        if (s.contains("yoga")) return "🧘";
        if (s.contains("table_tennis")) return "🏓";
        if (s.contains("badminton") || s.contains("racket")) return "🏸";
        if (s.contains("row") || s.contains("kayak") || s.contains("paddl") || s.contains("raft")) return "🚣";
        return "⏱";
    }

    static String fmtDur(double secs) {
        if (Double.isNaN(secs)) return "";
        long t = Math.round(secs);
        long h = t / 3600, m = (t % 3600) / 60, s = t % 60;
        return h > 0 ? String.format("%d:%02d:%02d", h, m, s) : String.format("%d:%02d", m, s);
    }

    static String fmtDist(double m) {
        return m >= 1000 ? fmtNum(m / 1000, 2) + " km" : fmtNum(m, 0) + " m";
    }

    static String fmtPace(double mps, boolean swim) {
        if (mps <= 0) return "";
        double secs = swim ? 100 / mps : 1000 / mps;
        return fmtDur(secs) + (swim ? " /100 m" : " /km");
    }

    static String fmtPaceMin(double minPerKm) {
        return fmtDur(minPerKm * 60);
    }

    /** A JavaScript string literal (also safe inside a <script> element). */
    /** The pages' tab icon: a white pulse line on a rounded square (inline, so it needs no file). */
    static String favicon(String color) {
        String svg = "<svg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 64 64'><rect width='64' height='64' rx='15' fill='" + color + "'/>"
                + "<path d='M9 35h11l6-15 11 27 7-19 4 7h7' fill='none' stroke='white' stroke-width='6' stroke-linecap='round' stroke-linejoin='round'/></svg>";
        return "<link rel=\"icon\" type=\"image/svg+xml\" href=\"data:image/svg+xml," + svg.replace("#", "%23").replace("<", "%3C").replace(">", "%3E") + "\">";
    }

    static String jsStr(String v) {
        return "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"").replace("<", "\\u003c")
                .replace("\n", "\\n").replace("\r", "\\r").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029") + "\"";
    }

    static String fmtNum(double v, int decimals) {
        return String.format(Locale.ROOT, "%,." + decimals + "f", v).replace(",", " ");
    }

    static String trimNum(double v) {
        if (Double.isNaN(v)) return "";
        if (v == Math.rint(v) && Math.abs(v) < 1e15) return String.valueOf((long) v);
        String s = String.format(Locale.ROOT, "%.4f", v);
        return s.replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    private static String fmtTick(double v) {
        return Math.abs(v - Math.rint(v)) < 1e-9 ? String.valueOf((long) Math.rint(v)) : String.format(Locale.ROOT, "%.1f", v);
    }

    private static String fmt1(double v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }

    private static String fmt6(double v) {
        return String.format(Locale.ROOT, "%.6f", v);
    }

    private static String pct(double v, double max) {
        return String.format(Locale.ROOT, "%.1f", max <= 0 ? 0 : Math.max(0, Math.min(100, v * 100 / max)));
    }

    private static String fmtBytes(long b) {
        if (b >= 1 << 20) return String.format(Locale.ROOT, "%.1f MB", b / 1048576.0);
        if (b >= 1 << 10) return String.format(Locale.ROOT, "%.0f KB", b / 1024.0);
        return b + " B";
    }

    private static Double parseD(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String goal(Map<String, Object> m, String key) {
        Double g = num(m == null ? null : m.get(key));
        return g == null ? "" : " / " + fmtNum(g, 0);
    }

    private static String sub(Map<String, Object> m, String key, String prefix) {
        Double g = num(m.get(key));
        return g == null ? "" : " (" + prefix + fmtNum(g, 0) + ")";
    }

    private static String pctOf(double v, Map<String, Object> sleep) {
        double total = numOr(sleep.get("sleepTimeSeconds"), 0);
        return total <= 0 ? "" : " (" + fmtNum(v * 100 / total, 0) + "%)";
    }

    private static double[] niceTicks(double lo, double hi, int n) {
        double range = hi - lo;
        double rough = range / n;
        double mag = Math.pow(10, Math.floor(Math.log10(rough)));
        double norm = rough / mag;
        double step = (norm < 1.5 ? 1 : norm < 3 ? 2 : norm < 7 ? 5 : 10) * mag;
        double start = Math.floor(lo / step) * step;
        double end = Math.ceil(hi / step) * step;
        int count = (int) Math.round((end - start) / step) + 1;
        double[] t = new double[count];
        for (int i = 0; i < count; i++) t[i] = start + i * step;
        return t;
    }

    static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            switch (c) {
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '&' -> b.append("&amp;");
                case '"' -> b.append("&quot;");
                case '\'' -> b.append("&#39;");
                default -> b.append(c);
            }
        }
        return b.toString();
    }

    private static String chip(String src) {
        return "<span class=\"src src-" + src.toLowerCase(Locale.ROOT) + "\">" + esc(src) + "</span>";
    }

    private static String srcLine(String src, String file, String what) {
        return "<p class=\"from\">" + chip(src) + " " + t("from", "uit") + " <code>" + esc(file) + "</code> · " + esc(what) + "</p>";
    }

    static final String CSS = """
            :root{--bg:#f6f7f9;--card:#fff;--fg:#1d2329;--muted:#6b7682;--line:#e3e7ec;--accent:#2563eb;
              --c-hr:#e5484d;--c-speed:#2563eb;--c-alt:#16a34a;--c-cad:#d97706;--c-pow:#9333ea;--c-temp:#0891b2;--c-resp:#0d9488;
              --c-stress:#ea580c;--c-bb:#2563eb;--c-deep:#1e3a8a;--c-light:#60a5fa;--c-rem:#c084fc;--c-awake:#f472b6;
              --fit:#7c3aed;--tcx:#0891b2;--gpx:#16a34a;--json:#d97706;--wellness:#e11d48;
              --s1:#2a78d6;--s2:#eb6834;--s3:#1baf7a;--s4:#eda100;--s5:#e87ba4;--s6:#008300}
            :root[data-theme=dark]{--bg:#0f1317;--card:#171c21;--fg:#e6e9ec;--muted:#8d98a3;--line:#2a3138;
              --c-deep:#3b5bdb;--c-light:#74a9f7;--s1:#3987e5;--s2:#d95926;--s3:#199e70;--s4:#c98500;--s5:#d55181;--s6:#008300}
            *{box-sizing:border-box}
            section.activity,.anchor{scroll-margin-top:108px}.anchor{display:block}
            body{margin:0;background:var(--bg);color:var(--fg);font:15px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI",Inter,Roboto,sans-serif}
            main{max-width:1100px;margin:0 auto;padding:24px 16px 60px}
            header{margin:8px 0 18px}.eyebrow{text-transform:uppercase;letter-spacing:.08em;font-size:12px;color:var(--muted);font-weight:600}
            h1{font-size:30px;margin:2px 0 4px;letter-spacing:-.01em}h2{font-size:21px;margin:0 0 4px}
            h3{font-size:15px;margin:26px 0 8px;text-transform:uppercase;letter-spacing:.05em;color:var(--muted)}
            .sub{color:var(--muted);margin:0 0 12px}.muted{color:var(--muted)}
            .card{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:20px 22px;margin:18px 0;box-shadow:0 1px 2px rgba(0,0,0,.04)}
            nav:not(.site-nav){display:flex;flex-wrap:wrap;gap:8px;margin:12px 0;position:sticky;top:var(--site-h,44px);z-index:1000;padding:8px 0;background:var(--bg)}
            @media (max-width:760px){nav:not(.site-nav){flex-wrap:nowrap;overflow-x:auto;scrollbar-width:none;margin-top:0}nav:not(.site-nav) a{flex:none}}
            nav:not(.site-nav) a{background:var(--card);border:1px solid var(--line);border-radius:999px;padding:5px 12px;color:var(--fg);text-decoration:none;font-size:14px}
            nav:not(.site-nav) a:hover{border-color:var(--accent)}nav:not(.site-nav) a.home{font-weight:600;color:var(--accent)}
            nav button.refresh{margin-left:auto;flex:none;font:inherit;font-size:14px;background:var(--card);border:1px solid var(--line);border-radius:999px;padding:5px 12px;color:var(--muted);cursor:pointer}
            nav button.refresh:hover{border-color:var(--accent);color:var(--fg)}nav button.refresh:disabled{opacity:.6;cursor:progress}
            .refresh-msg{margin:0 0 12px}.refresh-msg code{font-size:12px;user-select:all}.refresh-msg pre{margin:6px 0 0;font-size:12px;white-space:pre-wrap;max-height:9em;overflow:auto;opacity:.8}
            .site-nav{margin:0 0 14px;padding-bottom:10px;border-bottom:1px solid var(--line);--site-active-fg:var(--accent)}
            .tiles{display:grid;grid-template-columns:repeat(auto-fill,minmax(150px,1fr));gap:10px;margin:8px 0 6px}
            .grps{display:grid;grid-template-columns:repeat(auto-fill,minmax(min(230px,100%),1fr));gap:12px;margin:8px 0 14px;align-items:start}
            .grp{border:1px solid var(--line);border-radius:12px;padding:11px 14px 9px;background:var(--card)}
            .grp h4{margin:0 0 4px;font-size:12.5px;font-weight:600;color:var(--muted)}
            .grp .big{font-size:23px;font-weight:650;line-height:1.15;font-variant-numeric:tabular-nums;cursor:help}
            .grp .big small{font-size:12.5px;font-weight:500;color:var(--muted)}
            .grp .cap{font-size:12.5px;color:var(--muted);margin:2px 0 0}
            .grp dl{margin:8px 0 0;padding-top:6px;border-top:1px solid var(--line)}
            .grp dl>div{display:grid;grid-template-columns:1fr auto;column-gap:10px;padding:2px 0;font-size:14px;cursor:help}
            .grp dt{color:var(--muted);white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
            .grp dd{margin:0;text-align:right;font-variant-numeric:tabular-nums;font-weight:550;white-space:nowrap}
            .grp dd small{font-weight:400;color:var(--muted);margin-left:4px;font-size:12px}
            .grp h4 .srcs{float:right;display:none}.grp h4 .srcs .src{font-size:9px;padding:0 4px;margin-left:3px}
            body.report.show-src .grp h4 .srcs{display:inline}
            header.dayhead{display:flex;flex-wrap:wrap;justify-content:space-between;align-items:flex-start;gap:12px 24px}
            header.dayhead .grps{display:flex;flex-wrap:wrap;gap:12px;margin:0}header.dayhead .grp{width:270px}
            .pair{display:grid;grid-template-columns:minmax(230px,300px) 1fr;gap:12px;align-items:stretch;margin:8px 0 14px}
            .pair>.grps{display:block;margin:0}.pair>.grps>.grp{height:100%;box-sizing:border-box}.pair>.charts{display:block;margin:0}
            @media (max-width:760px){.pair{grid-template-columns:1fr}header.dayhead .grp{width:100%}header.dayhead .grps{width:100%}}
            details.tech{margin:18px 0 4px;border-top:1px solid var(--line);padding-top:10px}
            details.tech>summary{cursor:pointer;color:var(--muted);font-size:14px;font-weight:600}
            details.tech[open]>summary{margin-bottom:6px}
            .grp dl.only{border-top:0;padding-top:0;margin-top:2px}
            .grp small.msg{grid-column:1/-1;font-size:12px;color:var(--muted);margin:-1px 0 2px}
            .grp i.fit{font-style:normal;font-size:9px;font-weight:600;color:#7c3aed;border:1px solid #c4b5fd;border-radius:3px;padding:0 3px;margin-left:5px;vertical-align:1px}
            body.report:not(.show-src) .grp i.fit{display:none}
            .day-foot{display:flex;justify-content:space-between;align-items:baseline;gap:12px;margin:2px 0 10px;font-size:14px}
            .day-big{color:var(--accent);text-decoration:none;padding:2px 0}.day-big[hidden]{display:none}
            .day-big:hover{text-decoration:underline}.day-big.next{margin-left:auto;text-align:right}
            .day-big small{color:var(--muted);margin-left:6px}.day-big.next small{margin:0 6px 0 0}
            .grp i.fit{font-style:normal;font-size:9.5px;font-weight:700;color:#fff;background:#7c3aed;border-radius:4px;padding:1px 4px;margin-left:5px;vertical-align:1px}
            .tiles.sports small.subs{display:none}.tiles.sports.open small.subs{display:block}
            .subtoggle{display:inline-block;margin:0 0 10px;font-size:13px;color:var(--muted);text-decoration:none}.subtoggle:hover{color:var(--accent)}
            .tile{border:1px solid var(--line);border-radius:10px;padding:10px 12px;cursor:help}
            .tile .v{font-size:19px;font-weight:650;font-variant-numeric:tabular-nums;line-height:1.25}
            .tile .v small,.tile .l small{font-weight:400;color:var(--muted);font-size:12px}
            .tile .l{font-size:12.5px;color:var(--muted);margin-top:2px}
            a.tile.link{display:block;color:inherit;text-decoration:none;cursor:pointer}
            a.tile.link:hover{border-color:var(--accent)}
            a.tile.link.on{border-color:var(--accent);box-shadow:0 0 0 1px var(--accent) inset}
            .acts .dim,.dists .dim{opacity:.35}
            div.stack{display:flex;flex-direction:column;gap:2px}.stack>*{white-space:nowrap;line-height:22px}
            .filters{display:flex;flex-wrap:wrap;align-items:center;gap:8px 12px;margin:4px 0 8px}
            .filters .filter{margin:0}
            .filters select,.filters label input{padding:8px 10px;border:1px solid var(--line);border-radius:8px;background:var(--card);color:var(--fg);font:inherit}
            .filters label{color:var(--muted);font-size:14px}
            .filters label input{width:72px}
            .filters label input[type=date]{width:auto}.filters label select{padding:8px 6px}
            /* the overview's filters: three rows (what, how much, when) */
            .filters.rows{flex-direction:column;align-items:stretch;flex-wrap:nowrap;gap:8px}
            .frow{display:flex;flex-wrap:wrap;align-items:center;gap:8px}
            .filters.rows .filter{flex:1 1 260px;max-width:none}
            .frow>select{flex:0 1 260px;min-width:0}
            /* a range: one bordered box holding the label, min – max and the unit */
            .filters label.rng{display:inline-flex;align-items:center;border:1px solid var(--line);border-radius:8px;background:var(--card);
              color:var(--muted);font-size:14px;padding:0 4px 0 10px;min-height:38px}
            .filters label.rng:focus-within{border-color:var(--accent)}
            .filters label.rng span{margin-right:4px;white-space:nowrap}
            .filters label.rng input{width:54px;padding:8px 4px;border:0;border-radius:0;background:transparent;color:var(--fg);font:inherit;text-align:center;outline:0}
            .filters label.rng input::placeholder{color:var(--muted);opacity:.7}
            .filters label.rng i{font-style:normal;padding:0 2px}
            .filters label.rng b{font-weight:400;padding:0 6px 0 2px}
            .filters label.rng select{border:0;background:transparent;padding:6px 4px;color:var(--muted)}
            .filters label.rng.dates input{width:auto;text-align:left;padding:7px 4px}.filters label.rng.dates i{padding:0 4px}
            .frow .ranges{align-items:center}
            #filterStatus{color:var(--muted);font-size:14px}
            .ranges{display:flex;flex-wrap:wrap;gap:6px}
            .ranges a{border:1px solid var(--line);border-radius:999px;padding:4px 10px;font-size:13px;color:var(--fg);text-decoration:none;background:var(--card)}
            .ranges a:hover{border-color:var(--accent)}.ranges a.on{border-color:var(--accent);color:var(--accent);font-weight:600}
            #totals.filtered .tile .v{color:var(--accent)}#totals.filtered .tile .l::after{content:" · selection"}
            a.tile.link.zero{opacity:.4}
            .trend-head{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:8px}
            #trendChart svg{width:100%;height:auto;display:block}#trendChart rect.hit:hover{fill:color-mix(in srgb,var(--fg) 6%,transparent)}
            #tip b{font-weight:650}
            .accounts{float:right;margin-top:-2px}
            section.panel.folded{display:none}.panels{margin:4px 0 8px}
            #calChart svg{height:auto;display:block;max-width:100%}#calChart text.dn{font-size:12px;text-anchor:middle;fill:var(--muted);pointer-events:none}#calChart text.dn.on{fill:#fff;font-weight:600}#calChart rect.day:hover{stroke:var(--fg);stroke-width:1.5}
            #calendar .ranges{align-items:center}#calendar .ranges a{min-width:34px;text-align:center}
            #calYear{padding:3px 8px;border:1px solid var(--line);border-radius:999px;background:var(--card);color:var(--fg);font:inherit;font-size:13px}
            html[lang=nl] #totals.filtered .tile .l::after{content:" · selectie"}
            .acts .dim,.dists .dim,.paces .dim,.elevs .dim,.starts .dim,.durs .dim{opacity:.35}
            .src{display:inline-block;font-size:10.5px;font-weight:700;letter-spacing:.03em;padding:0 6px;border-radius:5px;color:#fff;vertical-align:1px;line-height:17px}
            .src-fit{background:var(--fit)}.src-tcx{background:var(--tcx)}.src-gpx{background:var(--gpx)}.src-json{background:var(--json)}.src-wellness{background:var(--wellness)}
            .from{font-size:13px;color:var(--muted);margin:14px 0 6px}
            /* the file labels on tiles and charts only while "Source files" is open */
            body.report:not(.show-src) .src:not(.sources .src),body.report:not(.show-src) p.from{display:none}
            details.sources>summary{cursor:pointer;list-style:none;display:flex;flex-wrap:wrap;align-items:baseline;gap:4px 12px}
            details.sources>summary::-webkit-details-marker{display:none}
            details.sources>summary h2{margin:0}details.sources>summary h2::before{content:"▸ ";color:var(--muted)}
            details.sources[open]>summary h2::before{content:"▾ "}
            code{font:12.5px ui-monospace,SFMono-Regular,Menlo,monospace}
            .scroll{overflow-x:auto}
            table{border-collapse:collapse;width:100%;font-size:13.5px;font-variant-numeric:tabular-nums}
            th,td{text-align:left;padding:6px 8px;border-bottom:1px solid var(--line);vertical-align:top}
            th{font-weight:600;color:var(--muted);white-space:nowrap}
            /* The overview's month tables have 14 columns: a wider page and headings on two lines, so they fit without scrolling. */
            body.overview main{max-width:1440px}body.overview th{white-space:normal;vertical-align:bottom}body.overview th,body.overview td{padding:6px 6px}
            body.overview div.stack>a.act{max-width:19em;overflow:hidden;text-overflow:ellipsis}
            th.sortable{cursor:pointer;user-select:none}th.sortable:hover{color:var(--fg)}
            th[data-sort]{color:var(--fg)}th[data-sort=asc]::after{content:" ▲";font-size:10px}th[data-sort=desc]::after{content:" ▼";font-size:10px}td.num{text-align:right;white-space:nowrap}
            table.dense{font-size:12px}table.dense td,table.dense th{padding:3px 6px;white-space:nowrap}
            table.kv th{width:38%;white-space:normal;color:var(--fg);font-weight:500}table.kv{margin-bottom:6px}
            tr.rest td{color:var(--muted);font-style:italic}
            tr.has-sub{cursor:pointer}tr.has-sub:hover td{background:var(--bg)}
            tr.has-sub .caret{display:inline-block;color:var(--muted);transition:transform .15s}tr.has-sub.open .caret{transform:rotate(90deg)}
            tr.sub>td{padding:4px 0 12px 24px;background:var(--bg)}
            td.neg{color:#e5484d}td.pos{color:#16a34a}
            details{border:1px solid var(--line);border-radius:10px;margin:8px 0;padding:0 12px}
            details>summary{cursor:pointer;padding:9px 0;font-weight:550}
            details.inner{border-radius:8px;margin:6px 0}details.inner>summary{font-weight:500;padding:6px 0}
            .det{padding:0 0 10px}
            .charts{display:grid;grid-template-columns:repeat(auto-fill,minmax(440px,1fr));gap:12px}
            @media (max-width:560px){.charts{grid-template-columns:1fr}}
            @media (min-width:900px){.charts.c3{grid-template-columns:repeat(3,minmax(0,1fr))}.grps.n2{grid-template-columns:repeat(2,minmax(0,1fr))}.grps.n3{grid-template-columns:repeat(3,minmax(0,1fr))}.grps.n2,.grps.n3{align-items:stretch}}
            .chart{margin:0;border:1px solid var(--line);border-radius:10px;padding:8px 10px 4px;position:relative}
            .chart.wide{grid-column:1/-1;margin-top:10px}
            figcaption{font-size:13.5px;font-weight:600;display:flex;flex-wrap:wrap;gap:6px;align-items:baseline}
            figcaption .muted{font-weight:400;font-size:12px}figcaption .stats{margin-left:auto;font-weight:400;font-size:12px;color:var(--muted)}
            .chart svg{width:100%;height:auto;display:block}
            .grid{stroke:var(--line);stroke-width:1}.ax{fill:var(--muted);font-size:11px}
            .cursor{stroke:var(--muted);stroke-dasharray:3 3}
            #tip{position:fixed;pointer-events:none;background:var(--fg);color:var(--bg);font-size:12px;padding:3px 8px;border-radius:6px;display:none;z-index:2000;white-space:nowrap}
            .legend{display:flex;gap:14px;flex-wrap:wrap;font-size:12.5px;color:var(--muted);padding:4px 0 6px}
            .trendnav{margin:2px 0 8px}.trendnav[hidden]{display:none}
            .legend i{display:inline-block;width:10px;height:10px;border-radius:2px;margin-right:5px;vertical-align:-1px}
            .map{height:380px;border-radius:10px;border:1px solid var(--line);margin:6px 0;z-index:0}
            .map.big{position:fixed!important;inset:12px;height:auto;margin:0;z-index:10002;box-shadow:0 10px 40px rgba(0,0,0,.45)}
            body.map-open{overflow:hidden}body.map-open::after{content:"";position:fixed;inset:0;background:rgba(0,0,0,.55);z-index:10001}
            a.map-big{display:block;width:34px;height:34px;line-height:34px;text-align:center;font-size:18px;background:#fff;color:#1d2329;
              border:2px solid rgba(0,0,0,.2);border-radius:4px;text-decoration:none;background-clip:padding-box}a.map-big:hover{background:#f4f4f4}
            .zones{display:flex;flex-direction:column;gap:6px;margin:6px 0}
            .zone{display:grid;grid-template-columns:150px 1fr 150px;gap:10px;align-items:center;font-size:13.5px}
            .zone small{color:var(--muted)}
            .bar{height:14px;background:var(--line);border-radius:7px;overflow:hidden;position:relative}
            .bar>span{display:block;height:100%;border-radius:7px;position:relative}
            .bar>span.band{position:absolute;top:0;background:rgba(127,127,127,.28);border-radius:0}
            .zv{font-variant-numeric:tabular-nums;text-align:right}
            .chips{display:flex;flex-wrap:wrap;gap:6px;margin:8px 0}
            .q{font-size:12.5px;border:1px solid var(--line);border-radius:999px;padding:2px 10px}
            .q-excellent b{color:#16a34a}.q-good b{color:#22c55e}.q-fair b{color:#d97706}.q-poor b{color:#e5484d}
            tr.back-here td{background:color-mix(in srgb,var(--accent) 14%,transparent);transition:background .6s}
            td.fixed{color:var(--accent);font-weight:600}td.corr{color:var(--accent)}.dists .corr{color:var(--accent)}
            .note{background:color-mix(in srgb,var(--accent) 8%,transparent);border-radius:8px;padding:8px 12px;font-size:14px}
            .warn{color:#b45309}
            footer{color:var(--muted);font-size:12.5px;margin-top:30px}
            a.back{display:inline-block;color:var(--accent);text-decoration:none;font-size:14px;margin-bottom:4px}a.back:hover{text-decoration:underline}
            a{color:var(--accent)}
            .filter{width:100%;max-width:360px;padding:8px 12px;border:1px solid var(--line);border-radius:8px;background:var(--card);color:var(--fg);font:inherit;margin:4px 0 8px}
            .month td:first-child{white-space:nowrap}
            .acts{display:flex;flex-wrap:wrap;gap:4px 10px}.acts>*{white-space:nowrap}
            a.act{color:inherit;text-decoration:none}a.act:hover{color:var(--accent);text-decoration:underline}
            @media (max-width:560px){.zone{grid-template-columns:90px 1fr 110px}h1{font-size:24px}.card{padding:16px}}
            """;

    /** Overview filters: text, date range, activity type, distance and speed/pace, combined per activity; the tiles show the selection's totals; state is kept in the URL hash. */
    private static final String OVERVIEW_JS = """
            var F={q:document.getElementById('q'),sport:document.getElementById('sport'),
              min:document.getElementById('dmin'),max:document.getElementById('dmax'),
              smin:document.getElementById('smin'),smax:document.getElementById('smax'),su:document.getElementById('sunit'),
              emin:document.getElementById('emin'),emax:document.getElementById('emax'),
              from:document.getElementById('dfrom'),to:document.getElementById('dto')};
            var KEYS=['q','sport','min','max','smin','smax','su','emin','emax','from','to'];
            function val(el){var v=parseFloat(el.value.replace(',','.'));return isNaN(v)?null:v;}
            function km(el){var v=val(el);return v===null?null:v*1000;}
            // A pace as minutes: "5:30" or "5.5".
            function paceVal(el){var t=el.value.trim(),m=t.match(/^(\\d+):(\\d{1,2})$/);if(m)return +m[1]+m[2]/60;
              var v=parseFloat(t.replace(',','.'));return isNaN(v)||v<=0?null:v;}
            // The speed range in km/h; for a pace the faster (lower) pace is the higher speed.
            function speedRange(){var u=F.su.value;if(u!=='km'&&u!=='100')return [val(F.smin),val(F.smax)];
              var k=u==='km'?60:6,a=paceVal(F.smin),b=paceVal(F.smax);return [b===null?null:k/b,a===null?null:k/a];}
            function groupOf(sp){if(sp.indexOf('t:')!==0)return sp;var t=sp.slice(2),g=t;
              document.querySelectorAll('.tile.link').forEach(function(x){if((x.dataset.types||'').split(' ').indexOf(t)>=0)g=x.dataset.sport;});return g;}
            function updUnit(){var p=F.su.value==='kmh'?['min','max']:['m:ss','m:ss'];F.smin.placeholder=p[0];F.smax.placeholder=p[1];}
            // Picking a sport switches the speed unit to how that sport is measured, unless a speed is already typed.
            function autoUnit(){if(F.smin.value||F.smax.value)return;var g=groupOf(F.sport.value);
              F.su.value=g==='running'||g==='walking'?'km':g==='swimming'?'100':'kmh';updUnit();}
            function ymd(d){return d.getFullYear()+'-'+String(d.getMonth()+1).padStart(2,'0')+'-'+String(d.getDate()).padStart(2,'0');}
            function rangeOf(k){var t=new Date(),y=t.getFullYear();
              if(k==='30')return [ymd(new Date(y,t.getMonth(),t.getDate()-29)),ymd(t)];
              if(k==='month')return [ymd(new Date(y,t.getMonth(),1)),ymd(t)];
              if(k==='year')return [y+'-01-01',ymd(t)];
              return [(y-1)+'-01-01',(y-1)+'-12-31'];}
            function setRange(k){var r=rangeOf(k);if(F.from.value===r[0]&&F.to.value===r[1])r=['',''];
              F.from.value=r[0];F.to.value=r[1];filterRows();return false;}
            function toggleSport(sp){F.sport.value=F.sport.value===sp?'':sp;autoUnit();filterRows();
              var f=document.querySelector('section.month:not([style*=none])');
              if(F.sport.value&&f)f.scrollIntoView({behavior:'smooth'});return false;}
            function clearFilters(){KEYS.forEach(function(k){F[k].value='';});F.su.value='kmh';updUnit();filterRows();return false;}
            function fmtKm(m){return m>=1000?(m/1000).toFixed(2).replace(/\\B(?=(\\d{3})+(?!\\d))/g,' ')+' km':Math.round(m)+' m';}
            function fmtDur(s){s=Math.round(s);var h=Math.floor(s/3600),m=Math.floor(s%3600/60),x=s%60;
              return (h?h+':'+String(m).padStart(2,'0'):m)+':'+String(x).padStart(2,'0');}
            
            var ALL={};['tDays','tActs','tDist','tTime','tSteps'].forEach(function(id){var e=document.getElementById(id);if(e)ALL[id]=e.textContent;});
            function setTile(id,v){var e=document.getElementById(id);if(e)e.textContent=v===null?ALL[id]:v;}
            function filterRows(){
              var q=F.q.value.toLowerCase().trim(),sp=F.sport.value,mn=km(F.min),mx=km(F.max),
                  sr=speedRange(),smn=sr[0],smx=sr[1],emn=val(F.emin),emx=val(F.emax),from=F.from.value,to=F.to.value,
                  act=!!sp||mn!==null||mx!==null||smn!==null||smx!==null||emn!==null||emx!==null,any=act||!!q||!!from||!!to,
                  n=0,tot=0,dur=0,steps=0,days=0,gc={},tc={},recs=[],
      // A pace only makes sense for the sports measured in it; other sports never match a pace filter.
      pg=smn===null&&smx===null?null:F.su.value==='km'?['running','walking']:F.su.value==='100'?['swimming']:null;
              var typ=sp.indexOf('t:')===0?sp.slice(2):null;
              document.querySelectorAll('section.month').forEach(function(s){var shown=false;
                s.querySelectorAll('tbody tr').forEach(function(r){
                  var rowActs=[];
      var dt=r.dataset.date||'',ok=(!from||dt>=from)&&(!to||dt<=to)&&(!q||r.textContent.toLowerCase().indexOf(q)>=0),hit=0,d=0,t=0;
                  var dl=r.querySelectorAll('.dists > span'),pl=r.querySelectorAll('.paces > span'),el2=r.querySelectorAll('.elevs > span'),st2=r.querySelectorAll('.starts > span'),du2=r.querySelectorAll('.durs > span');
                  r.querySelectorAll('a.act').forEach(function(a,i){
                    var dist=parseFloat(a.dataset.dist||'0'),v=parseFloat(a.dataset.kmh||'0'),el=parseFloat(a.dataset.elev||'0'),
                        other=(mn===null||dist>=mn)&&(mx===null||dist<=mx)&&(smn===null||(v>0&&v>=smn))&&(smx===null||(v>0&&v<=smx))&&(emn===null||el>=emn)&&(emx===null||el<=emx)
              &&(!pg||pg.indexOf(a.dataset.group)>=0),
                        m=other&&(!sp||(typ!==null?a.dataset.sport===typ:a.dataset.group===sp));
                    [a,dl[i],pl[i],el2[i],st2[i],du2[i]].forEach(function(x){if(x)x.classList.toggle('dim',act&&!m);});
                    // The activity tiles count everything that passes the other filters, so they show what each sport adds.
                    if(ok&&other){gc[a.dataset.group]=(gc[a.dataset.group]||0)+1;tc[a.dataset.sport]=(tc[a.dataset.sport]||0)+1;}
                    if(m){hit++;d+=dist;t+=parseFloat(a.dataset.dur||'0');
          rowActs.push({a:a,date:dt,group:a.dataset.group,dist:dist,kmh:v,dur:parseFloat(a.dataset.dur||'0')});}});
                  if(act&&!hit)ok=false;
                  if(ok){days++;n+=hit;tot+=d;dur+=t;steps+=parseFloat(r.dataset.steps||'0');recs.push.apply(recs,rowActs);}
                  r.style.display=ok?'':'none';shown=shown||ok;});
                s.style.display=shown?'':'none';});
              renderTrend(recs,from,to);CAL.year=null;renderCalendar(recs,from,to);
  document.getElementById('totals').classList.toggle('filtered',any);
              // Large totals rounded, like the page shows them (Overview.Totals.bigDist / bigDur).
              setTile('tDays',any?fmtInt(days):null);setTile('tActs',any?fmtInt(n):null);
              setTile('tDist',any?(tot>=1e6?fmtInt(tot/1000)+' km':fmtKm(tot)):null);setTile('tTime',any?(dur>=360000?fmtInt(dur/3600)+' h':fmtDur(dur)):null);setTile('tSteps',any?fmtInt(steps):null);
              document.querySelectorAll('.tiles.sports .tile.link').forEach(function(t){
                t.classList.toggle('on',!!sp&&(t.dataset.sport===sp||(typ!==null&&(t.dataset.types||'').split(' ').indexOf(typ)>=0)));
                var c=gc[t.dataset.sport]||0;t.querySelector('.n').textContent=c;t.classList.toggle('zero',c===0);
                t.querySelectorAll('[data-type]').forEach(function(x){x.textContent=tc[x.dataset.type]||0;});});
              document.querySelectorAll('a[data-range]').forEach(function(a){var r=rangeOf(a.dataset.range);
                a.classList.toggle('on',F.from.value===r[0]&&F.to.value===r[1]);});
              var st=document.getElementById('filterStatus');st.innerHTML='';
              if(any){
                st.textContent=n+(n===1?L(' activity on ',' activiteit op '):L(' activities on ',' activiteiten op '))+days+(days===1?L(' day',' dag'):L(' days',' dagen'))+(tot>0?' · '+fmtKm(tot):'')+(dur>0?' · '+fmtDur(dur):'')+' ';
                // The same activities on the heatmap (it shows only those until that selection is cleared there).
                if(n>0&&window.MAP_SEL){var mp=document.createElement('a');mp.href=MAP_PAGE+'#selection';mp.textContent=L('🗺 on the map','🗺 op de kaart');
                  mp.onclick=function(){try{localStorage.setItem(MAP_SEL,JSON.stringify({t:Date.now(),label:st.firstChild.textContent.trim(),
                    keys:recs.map(function(r){return r.date+' '+(r.a.dataset.start||'');})}));}catch(e){}};
                  st.appendChild(mp);st.appendChild(document.createTextNode(' '));}
                var x=document.createElement('a');x.href='#';x.textContent=L('✕ clear','✕ wissen');x.onclick=clearFilters;st.appendChild(x);}
              else if(window.MAP_SEL){var all=document.createElement('a');all.href=MAP_PAGE+'#all';
                all.textContent=L('🗺 all activities on the map','🗺 alle activiteiten op de kaart');st.appendChild(all);
                var hint=document.createElement('span');hint.className='muted';hint.textContent=L(' · filter first to see only those',' · filter eerst om alleen die te zien');st.appendChild(hint);}
              var p=new URLSearchParams();
              if(sp)p.set('sport',sp);['min','max','smin','smax','emin','emax','from','to'].forEach(function(k){if(F[k].value)p.set(k,F[k].value);});
              if((F.smin.value||F.smax.value)&&F.su.value!=='kmh')p.set('su',F.su.value);
              if(q)p.set('q',F.q.value);
              var h=p.toString();history.replaceState(null,'',h?'#'+h:location.pathname+location.search);
              // Remembered so a day report's "← Overview" link can come back to the same filtered view.
              try{localStorage.setItem(window.FILTER_KEY||'garmin-overview-filter',h);}catch(e){}}
            // ---- per period chart (distance, time or count), stacked by sport; also follows the filters
            var SERIES=[['running',L('Running','Hardlopen')],['cycling',L('Cycling','Fietsen')],['indoor_cycling',L('Indoor cycling','Indoor fietsen')],['walking',L('Walking','Wandelen')],['swimming',L('Swimming','Zwemmen')],['other',L('Other','Overige')]];
            var METRIC='dist';try{METRIC=localStorage.getItem('garmin-overview-metric')||'dist';}catch(e){}
            var LAST={recs:[],from:'',to:''};
            function setMetric(m){METRIC=m;try{localStorage.setItem('garmin-overview-metric',m);}catch(e){}renderTrend(LAST.recs,LAST.from,LAST.to);return false;}
            var MONTHS=LANG==='nl'?['jan','feb','mrt','apr','mei','jun','jul','aug','sep','okt','nov','dec']:['Jan','Feb','Mar','Apr','May','Jun','Jul','Aug','Sep','Oct','Nov','Dec'];
            var MONTHS_FULL=LANG==='nl'?['januari','februari','maart','april','mei','juni','juli','augustus','september','oktober','november','december']
              :['January','February','March','April','May','June','July','August','September','October','November','December'];
            var WDAYS=LANG==='nl'?['zo','ma','di','wo','do','vr','za']:['Sun','Mon','Tue','Wed','Thu','Fri','Sat'];
            function seriesOf(g){for(var i=0;i<5;i++)if(SERIES[i][0]===g)return i;return 5;}
            function utc(s){return new Date(Date.UTC(+s.slice(0,4),+s.slice(5,7)-1,+s.slice(8,10)));}
            function iso(d){return d.toISOString().slice(0,10);}
            // Hours as h:mm, rounded to the minute first so 1.995 h is 2:00 and never 1:60.
            function hm(v){var m=Math.round(v*60);return Math.floor(m/60)+':'+String(m%60).padStart(2,'0');}
            function metricStr(v){return METRIC==='dist'?(v>=100?fmtInt(v):v.toFixed(1))+' km':METRIC==='dur'?(v>=10?fmtInt(v):hm(v))+' h':fmtInt(v);}
            function renderTrend(recs,from,to){LAST={recs:recs,from:from,to:to};
              var box=document.getElementById('trend');if(!recs.length){box.hidden=true;return;}box.hidden=false;
              var lo=from,hi=to;recs.forEach(function(r){if(!from&&(!lo||r.date<lo))lo=r.date;if(!to&&(!hi||r.date>hi))hi=r.date;});
              var a=utc(lo),b=utc(hi),months=(b.getUTCFullYear()-a.getUTCFullYear())*12+b.getUTCMonth()-a.getUTCMonth()+1;
              var unit=(b-a)/864e5<=62?'day':months<=36?'month':'year',keys=[],idx={};
              if(unit==='day')for(var d=new Date(a);d<=b;d.setUTCDate(d.getUTCDate()+1))keys.push(iso(d));
              else if(unit==='month')for(var y=a.getUTCFullYear(),m=a.getUTCMonth();y*12+m<=b.getUTCFullYear()*12+b.getUTCMonth();m++){if(m===12){m=0;y++;}keys.push(y+'-'+String(m+1).padStart(2,'0'));}
              else for(var y2=a.getUTCFullYear();y2<=b.getUTCFullYear();y2++)keys.push(String(y2));
              var cut=unit==='day'?10:unit==='month'?7:4;keys.forEach(function(k,i){idx[k]=i;});
              var vals=keys.map(function(){return [0,0,0,0,0,0];}),used=[0,0,0,0,0,0];
              recs.forEach(function(r){var i=idx[r.date.slice(0,cut)];if(i===undefined)return;
                var v=METRIC==='dist'?r.dist/1000:METRIC==='dur'?r.dur/3600:1;var s=seriesOf(r.group);vals[i][s]+=v;used[s]+=v;});
              var totals=vals.map(function(v){return v.reduce(function(x,y){return x+y;},0);}),max=Math.max.apply(null,totals.concat([0]));
              var what=METRIC==='dist'?L('Distance','Afstand'):METRIC==='dur'?L('Time','Tijd'):L('Activities','Activiteiten');
              var unitN=L(unit,{day:'dag',month:'maand',year:'jaar'}[unit]);
              document.getElementById('trendTitle').textContent=what+' per '+unitN;
              document.getElementById('trendSub').textContent=(unit==='day'?'':L('Click a bar to zoom in to that '+unit+'. ','Klik op een balk om in te zoomen op die '+unitN+'. '))+L('Follows the filters above.','Volgt de filters hierboven.');
              document.querySelectorAll('#trendMetric a').forEach(function(x){x.classList.toggle('on',x.dataset.m===METRIC);});
              // Zoomed in on one year or one month (by clicking a bar): step to the one before or after, or back out.
              var nav=document.getElementById('trendNav'),f=from||'',zy=null,zm=null;
              if(/^\\d{4}-01-01$/.test(f)&&to===f.slice(0,4)+'-12-31')zy=+f.slice(0,4);
              else if(/^\\d{4}-\\d{2}-01$/.test(f)&&to===iso(new Date(Date.UTC(+f.slice(0,4),+f.slice(5,7),0))))zm=[+f.slice(0,4),+f.slice(5,7)-1];
              // The first and last day with data (all rows, not only the filtered ones) bound the ‹ and › steps.
              var allDates=[].map.call(document.querySelectorAll('tr[data-date]'),function(r){return r.dataset.date||'';}).filter(Boolean).sort();
              var firstD=allDates[0]||'0000',lastD=allDates[allDates.length-1]||'9999';
              var nowY=+lastD.slice(0,4),nowM=+lastD.slice(5,7)-1,firstY=+firstD.slice(0,4),firstM=+firstD.slice(5,7)-1;
              function mName(y,m){return MONTHS[m]+' '+y;}
              if(zy){nav.innerHTML=(zy>firstY?'<a href="#" data-go="prev">‹ '+(zy-1)+'</a>':'')+'<a href="#" data-go="up">'+L('All years','Alle jaren')+'</a>'
                  +(zy<nowY?'<a href="#" data-go="next">'+(zy+1)+' ›</a>':'');}
              else if(zm){var pm=zm[1]?[zm[0],zm[1]-1]:[zm[0]-1,11],nm=zm[1]<11?[zm[0],zm[1]+1]:[zm[0]+1,0];
                nav.innerHTML=(pm[0]*12+pm[1]>=firstY*12+firstM?'<a href="#" data-go="prev">‹ '+mName(pm[0],pm[1])+'</a>':'')+'<a href="#" data-go="up">'+L('All of ','Heel ')+zm[0]+'</a>'
                  +(nm[0]*12+nm[1]<=nowY*12+nowM?'<a href="#" data-go="next">'+mName(nm[0],nm[1])+' ›</a>':'');}
              else nav.innerHTML='';
              nav.hidden=!(zy||zm);
              nav.querySelectorAll('a').forEach(function(x){x.onclick=function(){var g=x.dataset.go;
                if(zy){if(g==='up'){F.from.value='';F.to.value='';}else{var y=zy+(g==='next'?1:-1);F.from.value=y+'-01-01';F.to.value=y+'-12-31';}}
                else{if(g==='up'){F.from.value=zm[0]+'-01-01';F.to.value=zm[0]+'-12-31';}
                  else{var t=g==='next'?nm:pm,e=new Date(Date.UTC(t[0],t[1]+1,0));F.from.value=t[0]+'-'+String(t[1]+1).padStart(2,'0')+'-01';F.to.value=iso(e);}}
                filterRows();return false;};});
              var lg=document.getElementById('trendLegend');lg.innerHTML='';
              SERIES.forEach(function(s,i){if(!used[i])return;var e=document.createElement('span');var sw=document.createElement('i');sw.style.background='var(--s'+(i+1)+')';
                e.appendChild(sw);e.appendChild(document.createTextNode(s[1]+' '+metricStr(used[i])));lg.appendChild(e);});
              // Axis: a round step so there are 3-5 grid lines.
              var step=1;if(max>0){var raw=max/4,p=Math.pow(10,Math.floor(Math.log10(raw)));step=[1,2,2.5,5,10].map(function(f){return f*p;}).find(function(x){return x>=raw;});}
              var top=max>0?Math.ceil(max/step)*step:1,W=1000,H=240,PL=56,R=8,T=10,B=26,pw=W-PL-R,ph=H-T-B,bw=pw/keys.length,w=Math.max(1,Math.min(bw*0.72,48));
              var o=['<svg viewBox="0 0 '+W+' '+H+'" role="img" aria-label="'+what+' per '+unitN+'">'];
              // As many decimals as the step has (0.25 → 2), counting in whole steps so no rounding error adds up.
              var dec=0;while(dec<4&&Math.abs(step*Math.pow(10,dec)-Math.round(step*Math.pow(10,dec)))>1e-9)dec++;
              for(var gi=0;gi*step<=top+1e-9;gi++){var g=gi*step,gy=T+ph-g/top*ph;o.push('<line class="grid" x1="'+PL+'" x2="'+(W-R)+'" y1="'+gy+'" y2="'+gy+'"/><text class="ax" x="'+(PL-6)+'" y="'+(gy+4)+'" text-anchor="end">'+(dec?String(parseFloat(g.toFixed(dec))):fmtInt(g))+'</text>');}
              var every=Math.ceil(keys.length/(unit==='year'?20:12));
              keys.forEach(function(k,i){var x=PL+i*bw+(bw-w)/2,y=T+ph,segs=[];
                for(var s=0;s<6;s++){var v=vals[i][s];if(!v)continue;var hgt=v/top*ph;segs.push([s,y-hgt,hgt]);y-=hgt;}
                segs.forEach(function(sg,j){var gap=j<segs.length-1&&sg[2]>3?2:0,yy=sg[1]+gap,hh=Math.max(sg[2]-gap,0.5);
                  if(j===segs.length-1&&w>=6&&hh>4){var r=Math.min(4,w/2);
                    o.push('<path fill="var(--s'+(sg[0]+1)+')" d="M'+x+' '+(yy+hh)+'V'+(yy+r)+'Q'+x+' '+yy+' '+(x+r)+' '+yy+'H'+(x+w-r)+'Q'+(x+w)+' '+yy+' '+(x+w)+' '+(yy+r)+'V'+(yy+hh)+'Z"/>');}
                  else o.push('<rect fill="var(--s'+(sg[0]+1)+')" x="'+x+'" y="'+yy+'" width="'+w+'" height="'+hh+'"/>');});
                if(i%every===0){var lab=unit==='year'?k:unit==='month'?MONTHS[+k.slice(5)-1]+(k.slice(5)==='01'||i===0?' '+k.slice(0,4):''):(+k.slice(8))+(k.slice(8)==='01'||i===0?' '+MONTHS[+k.slice(5,7)-1]:'');
                  o.push('<text class="ax" x="'+(PL+i*bw+bw/2)+'" y="'+(H-8)+'" text-anchor="middle">'+lab+'</text>');}
                o.push('<rect class="hit" data-i="'+i+'" x="'+(PL+i*bw)+'" y="'+T+'" width="'+bw+'" height="'+ph+'" fill="transparent"/>');});
              o.push('</svg>');
              var c=document.getElementById('trendChart');c.innerHTML=o.join('');
              var tip=document.getElementById('tip');
              function name(k){return unit==='year'?k:unit==='month'?MONTHS_FULL[+k.slice(5)-1]+' '+k.slice(0,4):k+' '+WDAYS[utc(k).getUTCDay()];}
              c.querySelectorAll('rect.hit').forEach(function(h){var i=+h.dataset.i,k=keys[i];
                if(unit!=='day')h.style.cursor='pointer';
                h.addEventListener('mousemove',function(ev){var t='<b>'+name(k)+' · '+metricStr(totals[i])+'</b>';
                  for(var s=0;s<6;s++)if(vals[i][s])t+='<br>'+SERIES[s][1]+': '+metricStr(vals[i][s]);
                  tip.innerHTML=t;tip.style.display='block';tip.style.left=Math.min(ev.clientX+12,window.innerWidth-tip.offsetWidth-8)+'px';tip.style.top=(ev.clientY-tip.offsetHeight-10)+'px';});
                h.addEventListener('mouseleave',function(){tip.style.display='none';});
                h.addEventListener('click',function(){if(unit==='day'){var row=document.querySelector('tr[data-date="'+k+'"]');if(row)row.scrollIntoView({block:'center'});return;}
                  tip.style.display='none';
                  if(unit==='year'){F.from.value=k+'-01-01';F.to.value=k+'-12-31';}
                  else{var e=new Date(Date.UTC(+k.slice(0,4),+k.slice(5,7),0));F.from.value=k+'-01';F.to.value=iso(e);}
                  filterRows();});});}
            // ---- calendar: one square per day of a year, coloured by the day's main sport (most time)
            var CAL={year:null,recs:[],from:'',to:''},DAY_HREF=null;
            function stepCal(d){CAL.year+=d;renderCalendar(CAL.recs,CAL.from,CAL.to);return false;}
            function pickCal(y){CAL.year=+y;renderCalendar(CAL.recs,CAL.from,CAL.to);return false;}
            function renderCalendar(recs,from,to){CAL.recs=recs;CAL.from=from;CAL.to=to;
              var box=document.getElementById('calendar');if(!recs.length){box.hidden=true;return;}box.hidden=false;
              if(!DAY_HREF){DAY_HREF={};document.querySelectorAll('tr[data-date]').forEach(function(r){var a=r.querySelector('td a');if(a)DAY_HREF[r.dataset.date]=a.getAttribute('href');});}
              var minY=+recs.reduce(function(m,r){return r.date<m?r.date:m;},'9999').slice(0,4),maxY=+recs.reduce(function(m,r){return r.date>m?r.date:m;},'0000').slice(0,4);
              // A chosen period of up to a year is shown as it is (last 30 days, this month); otherwise a year at a time.
              var span=from&&to?Math.round((utc(to)-utc(from))/864e5)+1:0,part=span>0&&span<=366,start,end,Y=null;
              document.querySelector('#calendar .ranges').style.display=part?'none':'';
              if(part){start=utc(from);end=utc(to);}
              else{if(CAL.year===null)CAL.year=to?Math.min(+to.slice(0,4),maxY):maxY;
                CAL.year=Math.max(minY,Math.min(maxY,CAL.year));Y=CAL.year;start=new Date(Date.UTC(Y,0,1));end=new Date(Date.UTC(Y,11,31));
                var pv=document.getElementById('calPrev'),nx=document.getElementById('calNext'),sel=document.getElementById('calYear');
                pv.style.visibility=Y>minY?'':'hidden';nx.style.visibility=Y<maxY?'':'hidden';
                pv.textContent='‹ '+(Y-1);nx.textContent=(Y+1)+' ›';
                pv.title=L('Previous year','Vorig jaar');nx.title=L('Next year','Volgend jaar');
                // The menu lists the years the selection covers (newest first); years without a match are still there, greyed.
                var has={};recs.forEach(function(r){has[r.date.slice(0,4)]=1;});
                var opts=[];for(var yy=maxY;yy>=minY;yy--)opts.push('<option value="'+yy+'"'+(has[yy]?'':' style="color:var(--muted)"')+'>'+yy+'</option>');
                sel.innerHTML=opts.join('');sel.value=String(Y);sel.style.display=maxY>minY?'':'none';}
              var k0=iso(start),k1=iso(end),byDay={};recs.forEach(function(r){if(r.date<k0||r.date>k1)return;(byDay[r.date]=byDay[r.date]||[]).push(r);});
              // Up to three months get bigger squares with the day of the month in them.
              var days=Math.round((end-start)/864e5)+1,big=days<=93,C=big?34:14,G=big?5:3,PL=30,T=18,off=(start.getUTCDay()+6)%7,o=[],used=[0,0,0,0,0,0];
              var weeks=Math.ceil((days+off)/7),W=PL+weeks*(C+G),H=T+7*(C+G);
              o.push('<svg width="'+W+'" viewBox="0 0 '+W+' '+H+'" role="img" aria-label="'+L('Activity calendar','Activiteitenkalender')+'">');
              [WDAYS[1],'',WDAYS[3],'',WDAYS[5],'',''].forEach(function(n,i){if(n)o.push('<text class="ax" x="0" y="'+(T+i*(C+G)+C/2+4)+'">'+n+'</text>');});
              var active=0,best=0,run=0;
              for(var i=0;i<days;i++){var d=new Date(start.getTime()+i*864e5),k=iso(d),wk=Math.floor((i+off)/7),wd=(i+off)%7,x=PL+wk*(C+G),y=T+wd*(C+G);
                if(d.getUTCDate()===1||(i===0&&d.getUTCDate()<=21))o.push('<text class="ax" x="'+x+'" y="'+(T-6)+'">'+MONTHS[d.getUTCMonth()]+'</text>');
                var list=byDay[k],fill;
                if(list){var t=[0,0,0,0,0,0];list.forEach(function(r){t[seriesOf(r.group)]+=r.dur||1;});var s=t.indexOf(Math.max.apply(null,t));used[s]++;
                  fill='var(--s'+(s+1)+')';active++;run++;best=Math.max(best,run);}
                else{run=0;fill=DAY_HREF[k]?'var(--line)':'transparent';}
                o.push('<rect class="day" data-d="'+k+'" x="'+x+'" y="'+y+'" width="'+C+'" height="'+C+'" rx="'+(big?5:3)+'" fill="'+fill+'"'+(fill==='transparent'?' stroke="var(--line)"':'')+'/>');
                if(big)o.push('<text class="dn'+(list?' on':'')+'" x="'+(x+C/2)+'" y="'+(y+C/2+4)+'">'+d.getUTCDate()+'</text>');}
              o.push('</svg>');
              var c=document.getElementById('calChart');c.innerHTML=o.join('');
              function day(dd){return dd.getUTCDate()+' '+MONTHS[dd.getUTCMonth()]+' '+dd.getUTCFullYear();}
              document.getElementById('calTitle').textContent=L('Calendar ','Kalender ')+(part?day(start)+' – '+day(end):Y);
              document.getElementById('calSub').textContent=L(active+' active days · longest streak '+best+(best===1?' day':' days')+'. Coloured by the sport with the most time that day; click a day to open it.',
                active+' actieve dagen · langste reeks '+best+(best===1?' dag':' dagen')+'. Gekleurd volgens de sport met de meeste tijd die dag; klik op een dag om hem te openen.');
              var lg=document.getElementById('calLegend');lg.innerHTML='';
              SERIES.forEach(function(s,i){if(!used[i])return;var e=document.createElement('span'),sw=document.createElement('i');sw.style.background='var(--s'+(i+1)+')';
                e.appendChild(sw);e.appendChild(document.createTextNode(s[1]+' '+used[i]+(used[i]===1?L(' day',' dag'):L(' days',' dagen'))));lg.appendChild(e);});
              var e=document.createElement('span'),sw=document.createElement('i');sw.style.background='var(--line)';e.appendChild(sw);e.appendChild(document.createTextNode(L('nothing that matches','niets dat overeenkomt')));lg.appendChild(e);
              var tip=document.getElementById('tip');
              c.querySelectorAll('rect.day').forEach(function(r){var k=r.dataset.d;if(DAY_HREF[k])r.style.cursor='pointer';
                r.addEventListener('mousemove',function(ev){var list=byDay[k],t='<b>'+k+' '+WDAYS[utc(k).getUTCDay()]+'</b>';
                  if(list)list.forEach(function(x){t+='<br>';var sp=document.createElement('span');sp.textContent=x.a.textContent.trim()+(x.dist>0?' · '+fmtKm(x.dist):'')+(x.dur>0?' · '+fmtDur(x.dur):'');t+=sp.innerHTML;});
                  else t+='<br>'+(DAY_HREF[k]?L('nothing that matches','niets dat overeenkomt'):L('no data','geen gegevens'));
                  tip.innerHTML=t;tip.style.display='block';tip.style.left=Math.min(ev.clientX+12,window.innerWidth-tip.offsetWidth-8)+'px';tip.style.top=(ev.clientY-tip.offsetHeight-10)+'px';});
                r.addEventListener('mouseleave',function(){tip.style.display='none';});
                r.addEventListener('click',function(){if(DAY_HREF[k])location.href=DAY_HREF[k];});});}
            // ---- folding panels (chart, calendar); which ones are open is remembered
            var OPEN={};try{OPEN=JSON.parse(localStorage.getItem('garmin-overview-panels')||'{}')||{};}catch(e){}
            function showPanels(){document.querySelectorAll('[data-panel]').forEach(function(b){var id=b.dataset.panel,on=!!OPEN[id];
              b.classList.toggle('on',on);document.getElementById(id).classList.toggle('folded',!on);});}
            function togglePanel(id){OPEN[id]=!OPEN[id];try{localStorage.setItem('garmin-overview-panels',JSON.stringify(OPEN));}catch(e){}showPanels();return false;}
            showPanels();
            // The day rows are written in English; in Dutch the weekday, "rest day" and the activity tooltips are swapped here.
            if(LANG==='nl'){var WD={Mon:'ma',Tue:'di',Wed:'wo',Thu:'do',Fri:'vr',Sat:'za',Sun:'zo'};
              document.querySelectorAll('section.month tbody tr').forEach(function(r){var c=r.cells[1];if(c&&WD[c.textContent])c.textContent=WD[c.textContent];
                var rd=r.cells[2]&&r.cells[2].querySelector('span.muted');if(rd&&rd.textContent==='rest day')rd.textContent='rustdag';});
              document.querySelectorAll('a.act[title]').forEach(function(a){var t=a.title,i=t.indexOf(' · '),n=i<0?t:t.slice(0,i);
                if(SPORT_NL[n])a.title=SPORT_NL[n]+(i<0?'':t.slice(i));});
              document.querySelectorAll('.dists .corr[title]').forEach(function(x){x.title=x.title.replace('Corrected from the stroke count; Garmin:','Gecorrigeerd uit het aantal slagen; Garmin:').replace('Estimated from swim time and pool pace; Garmin:','Geschat uit zwemtijd en zwembadtempo; Garmin:');});
              document.querySelectorAll('.elevs .corr[title]').forEach(function(x){x.title=x.title.replace('Estimated: the altimeter went wrong; Garmin:','Geschat: de hoogtemeter liep fout; Garmin:');});}
            // Without a filter in the address the page opens on the last 30 days ("✕ clear" shows everything).
            (function(){if(location.hash.length<2){var r=rangeOf('30');F.from.value=r[0];F.to.value=r[1];filterRows();return;}
              var p=new URLSearchParams(location.hash.slice(1));
              KEYS.forEach(function(k){F[k].value=p.get(k)||'';});
              // An older link may name a single Garmin type that is now part of a group.
              var want=p.get('sport');if(want&&F.sport.value!==want){F.sport.value='t:'+want;if(F.sport.value!=='t:'+want)F.sport.value='';}
              if(p.get('su'))F.su.value=p.get('su');else{F.su.value='kmh';autoUnit();}updUnit();
              filterRows();
              // Coming back from a day report: scroll to that day and mark it briefly ('at' is dropped from the URL).
              var at=p.get('at');if(!at)return;
              var a=Array.prototype.find.call(document.querySelectorAll('tbody tr td:first-child a'),function(x){return x.textContent===at;});
              if(a){var tr=a.closest('tr');tr.scrollIntoView({block:'center'});tr.classList.add('back-here');
                setTimeout(function(){tr.classList.remove('back-here');},2500);}})();
            """;

    /** Next to the overview; lists every report so a report can link to the previous and next day. */
    static final String DAYS_FILE = "days.js";

    /** Previous/next day links in a report's top bar, from days.js; the ← and → keys follow them too. */
    private static final String DAY_STEP_JS = """
            (function(){var d=document.getElementById('sources'),K='garmin-src';if(!d)return;
              try{if(localStorage.getItem(K)=='1')d.open=true}catch(e){}
              function sync(){document.body.classList.toggle('show-src',d.open)}sync();
              d.addEventListener('toggle',function(){sync();try{localStorage.setItem(K,d.open?'1':'0')}catch(e){}})})();
            (function(){var d=window.GARMIN_DAYS;if(!d)return;
              var i=d.findIndex(function(h){return h.slice(-22,-12)===THIS_DAY;});if(i<0)return;
              var nl=document.documentElement.lang==='nl';
              // "di 23 dec", "Tue 23 Dec": the weekday helps more than the bare date.
              function nice(x,long){var t=new Date(x+'T12:00:00');try{return t.toLocaleDateString(nl?'nl-BE':'en-GB',long?{weekday:'long',day:'numeric',month:'long',year:'numeric'}:{weekday:'short',day:'numeric',month:'short'}).replace(/\\./g,'');}catch(e){return x}}
              function set(id,j,label){var a=document.getElementById(id);if(!a||j<0||j>=d.length)return null;
                a.href=DAY_BASE+d[j];a.innerHTML=label(d[j].slice(-22,-12));a.hidden=false;return a;}
              var p=set('prevDay',i-1,function(x){return '‹ '+nice(x);}),n=set('nextDay',i+1,function(x){return nice(x)+' ›';});
              set('prevDay2',i-1,function(x){return '‹ '+nice(x,true)+'<small>'+(nl?'vorige dag':'previous day')+'</small>';});
              set('nextDay2',i+1,function(x){return '<small>'+(nl?'volgende dag':'next day')+'</small>'+nice(x,true)+' ›';});
              document.addEventListener('keydown',function(e){
                if(e.altKey||e.ctrlKey||e.metaKey||e.shiftKey||/INPUT|SELECT|TEXTAREA/.test(e.target.tagName))return;
                if(e.key==='ArrowLeft'&&p)location.href=p.href;else if(e.key==='ArrowRight'&&n)location.href=n.href;});})();
            // "← Heatmap" (or another page) next to "← Overview" when the reports were opened from that page; it stays
            // while stepping through the days, in this tab. Coming from the overview (or another account) drops it.
            (function(){var a=document.getElementById('backTo'),P=window.SITE_PAGES,KEY='garmin-back';if(!a||!P)return;
              var root=location.pathname.replace(/\\d{4}\\/\\d{2}\\/[^\\/]*$/,''),b=null;
              try{b=JSON.parse(sessionStorage.getItem(KEY)||'null');}catch(e){}
              try{var u=document.referrer?new URL(document.referrer):null;
                if(u&&u.origin===location.origin){
                  var f=u.pathname.slice(0,root.length)===root?u.pathname.slice(root.length).replace(/\\.html$/,''):null;
                  if(f!==null&&P[f])b={root:root,f:f,href:u.href};else if(f===null||f===''||f==='index')b=null;
                  sessionStorage.setItem(KEY,JSON.stringify(b));}}catch(e){}
              if(!b||b.root!==root||!P[b.f])return;
              a.href=b.href;a.textContent='← '+L(P[b.f][0],P[b.f][1]);a.hidden=false;})();
            // "⟳ Refresh from Garmin": the site is static, so the helper on this Mac (RefreshServer) downloads the day
            // again, rewrites the pages and publishes them; this page follows its progress and reloads when it is done.
            (function(){var b=document.getElementById('refreshDay'),m=document.getElementById('refreshMsg');if(!b||!m)return;
              var H='http://127.0.0.1:8765',seg=location.pathname.split('/'),dir=null;
              for(var i=seg.length-1;i>=0;i--)if(/^garmin(-[a-z0-9_-]+)?$/.test(seg[i])){dir=seg[i];break;}
              if(!dir){b.hidden=true;return;}
              var CMD='java --enable-preview -cp target/classes net.lckx.garmin.RefreshServer';
              function say(html,log){m.innerHTML=html+(log&&log.length?'<pre></pre>':'');if(log&&log.length)m.querySelector('pre').textContent=log.join('\\n');m.hidden=false;}
              function poll(){fetch(H+'/status',{cache:'no-store'}).then(function(r){return r.json();}).then(function(s){
                if(s.state==='running'){say(s.step==='publish'?L('⏳ Downloaded; publishing the site…','⏳ Opgehaald; de site wordt gepubliceerd…'):L('⏳ Downloading '+s.day+' from Garmin…','⏳ '+s.day+' wordt opgehaald uit Garmin…'),s.log);setTimeout(poll,2000);return;}
                b.disabled=false;
                if(s.state==='done'){if(!s.deploy){say(L('✓ Done. The local pages are up to date; the site was not published (--no-deploy).','✓ Klaar. De lokale pagina\\'s zijn bijgewerkt; de site is niet gepubliceerd (--no-deploy).'));return;}
                  say(L('✓ Done. Reloading…','✓ Klaar. De pagina wordt herladen…'));setTimeout(function(){location.reload();},1500);return;}
                say(L('⚠ The refresh did not work. If Garmin asks to log in again, run DownloadGarminFiles once in a terminal.','⚠ Vernieuwen is mislukt. Vraagt Garmin om opnieuw in te loggen, start DownloadGarminFiles dan één keer in een terminal.'),s.log);
              }).catch(function(){b.disabled=false;offline();});}
              function offline(){say(L('The refresh helper is not running on this computer. Start it in the project folder with','Het vernieuw-hulpprogramma draait niet op deze computer. Start het in de projectmap met')+' <code>'+CMD+'</code>'+L(' and click again.',' en klik opnieuw.'));}
              b.addEventListener('click',function(){b.disabled=true;say(L('⏳ Asking the helper…','⏳ Even vragen aan het hulpprogramma…'));
                fetch(H+'/refresh?dir='+encodeURIComponent(dir)+'&day='+THIS_DAY,{method:'POST'}).then(function(r){return r.json();}).then(function(s){
                  if(s.error){b.disabled=false;say('⚠ '+s.error);return;}poll();}).catch(function(){b.disabled=false;offline();});});})();
            // The menu's Overview link goes back to the overview's last filter too, like "← Overview".
            (function(){var a=document.querySelector('.site-nav .site-pages a');if(!a)return;a.dataset.day=THIS_DAY;
              a.addEventListener('click',function(){window.toOverview(a);});})();
            """;

    private static final String JS = """
            (function(){
              var tip=document.getElementById('tip');
              document.querySelectorAll('svg[data-pts]').forEach(function(svg){
                var pts; try{pts=JSON.parse(svg.getAttribute('data-pts'));}catch(e){return;}
                if(!pts.length) return;
                var cur=svg.querySelector('.cursor'), dot=svg.querySelector('.dot');
                svg.addEventListener('mousemove',function(ev){
                  var r=svg.getBoundingClientRect(), vb=svg.viewBox.baseVal;
                  var x=(ev.clientX-r.left)*vb.width/r.width, lo=0, hi=pts.length-1;
                  while(hi-lo>1){var m=(lo+hi)>>1; if(pts[m][0]<x) lo=m; else hi=m;}
                  var p=Math.abs(pts[lo][0]-x)<Math.abs(pts[hi][0]-x)?pts[lo]:pts[hi];
                  cur.setAttribute('x1',p[0]);cur.setAttribute('x2',p[0]);dot.setAttribute('cx',p[0]);dot.setAttribute('cy',p[1]);
                  tip.textContent=p[2];tip.style.display='block';
                  tip.style.left=Math.min(ev.clientX+12,window.innerWidth-tip.offsetWidth-8)+'px';tip.style.top=(ev.clientY-30)+'px';
                });
                svg.addEventListener('mouseleave',function(){tip.style.display='none';cur.setAttribute('x1',-10);cur.setAttribute('x2',-10);dot.setAttribute('cx',-10);});
              });
              // Click a column header to sort; click again to reverse. Durations (m:ss, h:mm:ss) sort as seconds,
              // numbers ignore units and thousands spaces, empty cells always go last.
              // Back to the overview with the filter it last had, scrolled to this day.
              window.toOverview=function(link){var f='';try{f=localStorage.getItem(window.FILTER_KEY||'garmin-overview-filter')||'';}catch(e){}
                var p=new URLSearchParams(f);if(link.dataset.day)p.set('at',link.dataset.day);
                link.href=link.href.split('#')[0]+'#'+p.toString();return true;};
              window.toggleSub=function(tr){var s=tr.nextElementSibling;if(!s||!s.classList.contains('sub'))return;
                s.hidden=!s.hidden;tr.classList.toggle('open',!s.hidden);};
              function key(td){
                if(td&&td.hasAttribute('data-value')) return parseFloat(td.getAttribute('data-value'));
                var t=(td?td.textContent:'').trim();
                if(!t||t==='–'||t==='—') return null;
                var d=t.match(/^-?\\d+(:\\d\\d)+/);
                if(d){var p=d[0].replace('-','').split(':'),v=0;p.forEach(function(x){v=v*60+ +x;});return t[0]==='-'?-v:v;}
                var n=t.replace(/(\\d) (?=\\d{3}\\b)/g,'$1').match(/^[-+−]?\\d+(\\.\\d+)?/);
                if(n) return parseFloat(n[0].replace('−','-'));
                return t.toLowerCase();
              }
              document.querySelectorAll('table').forEach(function(table){
                var head=table.tHead, body=table.tBodies[0];
                if(!head||!body) return;
                Array.prototype.forEach.call(head.rows[0].cells,function(th,col){
                  th.classList.add('sortable');
                  th.addEventListener('click',function(){
                    var asc=th.getAttribute('data-sort')!=='asc';
                    Array.prototype.forEach.call(head.rows[0].cells,function(o){o.removeAttribute('data-sort');});
                    th.setAttribute('data-sort',asc?'asc':'desc');
                    // Expandable detail rows (tr.sub) travel with the row above them.
                    var rows=Array.prototype.filter.call(body.rows,function(r){
                      if(r.classList.contains('sub')){var p=r.previousElementSibling;if(p)p._sub=r;return false;}return true;});
                    rows.sort(function(a,b){
                      var x=key(a.cells[col]),y=key(b.cells[col]);
                      if(x===null) return y===null?0:1;
                      if(y===null) return -1;
                      var r=(typeof x===typeof y)?(x<y?-1:x>y?1:0):(typeof x==='number'?-1:1);
                      return asc?r:-r;
                    });
                    rows.forEach(function(r){body.appendChild(r);if(r._sub)body.appendChild(r._sub);});
                  });
                });
              });
              var LF=window.LEAF;
              if(LF){
                document.querySelectorAll('.map[data-track]').forEach(function(el){
                  var t=JSON.parse(el.getAttribute('data-track')); if(!t.length) return;
                  var map=LF.map(el,{scrollWheelZoom:false,zoomAnimation:false});
                  var line=LF.polyline(t,{color:'#e5484d',weight:4,opacity:.85}).addTo(map);
                  map.fitBounds(line.getBounds(),{padding:[20,20],animate:false});
                  LF.tileLayer('https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png',{maxZoom:19,attribution:'&copy; OpenStreetMap'}).addTo(map);
                  LF.circleMarker(t[0],{radius:6,color:'#16a34a',fillOpacity:1}).addTo(map).bindTooltip('Start');
                  LF.circleMarker(t[t.length-1],{radius:6,color:'#1d2329',fillOpacity:1}).addTo(map).bindTooltip(window.LANG==='nl'?'Einde':'Finish');
                  // ⤢ enlarges the map to the whole window (scroll to zoom there); ✕ or Escape makes it small again.
                  var NL=window.LANG==='nl',Big=LF.Control.extend({options:{position:'topright'},onAdd:function(){
                    var b=LF.DomUtil.create('a','map-big');b.href='#';b.setAttribute('role','button');
                    function set(on){el.classList.toggle('big',on);document.body.classList.toggle('map-open',on);b.textContent=on?'✕':'⤢';
                      b.title=on?(NL?'Kaart verkleinen (Esc)':'Make the map small again (Esc)'):(NL?'Kaart vergroten':'Enlarge the map');
                      if(on)map.scrollWheelZoom.enable();else map.scrollWheelZoom.disable();
                      map.invalidateSize({pan:false});map.fitBounds(line.getBounds(),{padding:[30,30],animate:false});}
                    set(false);
                    LF.DomEvent.on(b,'click',function(e){LF.DomEvent.stop(e);set(!el.classList.contains('big'));});
                    document.addEventListener('keydown',function(e){if(e.key==='Escape'&&el.classList.contains('big'))set(false);});
                    return b;}});
                  map.addControl(new Big());
                });
              } else {
                document.querySelectorAll('.map').forEach(function(el){el.innerHTML='<p style="padding:12px">'+(window.LANG==='nl'?'De kaart heeft een internetverbinding nodig (Leaflet + OpenStreetMap).':'Map needs an internet connection (Leaflet + OpenStreetMap).')+'</p>';});
              }
            })();
            """;
}
