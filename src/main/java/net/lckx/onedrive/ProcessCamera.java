package net.lckx.onedrive;

import java.io.IOException;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Scanner;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import net.lckx.describe.AddFilenamesWithLocation;
import net.lckx.describe.ResizeImages;
import net.lckx.describe.ResizeVideos;

/**
 * One-stop pipeline for the dated folders in ~/Downloads/Camera:
 * resize photos → resize videos → add location to filenames → upload to OneDrive → archive.
 * <p>
 * Every step skips work that is already done, so a half-processed folder is simply finished.
 * A folder whose step fails is left in place (not uploaded / not archived) and the run continues.
 * <p>
 * Each folder gets a quality profile: MEMORY (smaller, the default) or SHOW (for presentations
 * or a movie on a big screen).
 */
public class ProcessCamera {

    enum Profile {
        MEMORY(2500, 1280, 26, 6000, "photos 2500 px (A5), videos 720p, compact (CRF 26, max 6 Mbit/s)"),
        SHOW(3840, 1920, 23, 0, "photos 3840 px (4K screen), videos 1080p (CRF 23)");

        final int photoLongSide;
        final int videoLongSide;
        final int videoCrf;
        /** 0 = no cap. A cap makes every high-bitrate clip shrink; busy scenes may look softer. */
        final int videoMaxBitrateKbps;
        final String description;

        Profile(int photoLongSide, int videoLongSide, int videoCrf, int videoMaxBitrateKbps, String description) {
            this.photoLongSide = photoLongSide;
            this.videoLongSide = videoLongSide;
            this.videoCrf = videoCrf;
            this.videoMaxBitrateKbps = videoMaxBitrateKbps;
            this.description = description;
        }
    }

    record Folder(Path path, int photos, int videos, long bytes) {
        String name() { return path.getFileName().toString(); }
    }

    record Job(Folder folder, Profile profile) {}

    record Result(Job job, String status, boolean ok) {}

    void main() throws Exception {
        var scanner = new Scanner(System.in);
        var upload = new Upload();
        upload.quiet = true;
        HttpClient client = upload.newHttpClient();
        boolean[] authenticated = {false};

        // Keep going until the user quits: after each batch the folder list is refreshed
        while (round(scanner, upload, client, authenticated)) {
            System.out.println();
        }
    }

    /** One batch: list folders, choose, process. Returns false when the user wants to quit. */
    boolean round(Scanner scanner, Upload upload, HttpClient client, boolean[] authenticated) throws Exception {
        Path cameraDir = Upload.DEFAULT_CAMERA;

        List<Folder> folders = listFolders(cameraDir);
        if (folders.isEmpty()) {
            System.out.println("No dated folders (yyyyMMdd ...) left in " + cameraDir + " — done.");
            return false;
        }

        System.out.println("Folders in " + cameraDir + ":");
        for (int i = 0; i < folders.size(); i++) {
            Folder f = folders.get(i);
            System.out.printf("  %2d) %-60s %4d photos %3d videos  %s%n",
                    i + 1, f.name(), f.photos(), f.videos(), formatSize(f.bytes()));
        }

        System.out.print("\nWhich folders to process? (e.g. all, 3, 1,4-6 — q to quit) [all]: ");
        if (!scanner.hasNextLine()) return false;
        String choice = scanner.nextLine().trim();
        if (choice.equalsIgnoreCase("q") || choice.equalsIgnoreCase("quit")) return false;
        Set<Integer> selected = parseSelection(choice, folders.size(), true);
        if (selected.isEmpty()) {
            System.out.println("Nothing selected.");
            return true;
        }

        System.out.printf("%nQuality profiles:%n  memory — %s [default]%n  show   — %s%n",
                Profile.MEMORY.description, Profile.SHOW.description);
        System.out.print("Which of these are for a presentation / big screen (show)? (numbers, blank = none): ");
        if (!scanner.hasNextLine()) return false;
        Set<Integer> show = parseSelection(scanner.nextLine(), folders.size(), false);

        List<Job> jobs = new ArrayList<>();
        for (int index : selected) {
            jobs.add(new Job(folders.get(index - 1), show.contains(index) ? Profile.SHOW : Profile.MEMORY));
        }

        System.out.println("\nPlan — resize photos, resize videos, add location, upload, archive:");
        int photos = 0, videos = 0;
        long bytes = 0;
        for (Job job : jobs) {
            System.out.printf("  %-6s %-60s → OneDrive: %s%n", job.profile().name().toLowerCase(Locale.ROOT),
                    job.folder().name(), Upload.suggestRemotePath(job.folder().path()));
            photos += job.folder().photos();
            videos += job.folder().videos();
            bytes += job.folder().bytes();
        }
        System.out.printf("  %d folder(s), %d photos, %d videos, %s before resizing%n",
                jobs.size(), photos, videos, formatSize(bytes));
        System.out.print("Proceed? [Y/n]: ");
        if (!scanner.hasNextLine()) return false;
        String confirm = scanner.nextLine().trim();
        if (!confirm.isEmpty() && !confirm.equalsIgnoreCase("y")) return true;

        if (!authenticated[0]) {
            if (upload.authenticate(client) == null) return false;
            authenticated[0] = true;
        }

        List<Result> results = new ArrayList<>();
        for (int i = 0; i < jobs.size(); i++) {
            Job job = jobs.get(i);
            System.out.printf("%n━━━ [%d/%d] %s (%s) ━━━%n", i + 1, jobs.size(), job.folder().name(),
                    job.profile().name().toLowerCase(Locale.ROOT));
            results.add(process(job, upload, client));
        }

        System.out.println("\n━━━ Summary ━━━");
        for (Result r : results) {
            System.out.printf("  %s %-60s %s%n", r.ok() ? "✅" : "❌", r.job().folder().name(), r.status());
        }
        return true;
    }

    Result process(Job job, Upload upload, HttpClient client) {
        Path dir = job.folder().path();
        try {
            String error = prepare(dir, job.profile(), job.folder().videos() > 0);
            if (error != null) return new Result(job, error, false);

            System.out.println("▶ Upload");
            String token = upload.authenticate(client); // refresh before each folder
            if (token == null) return new Result(job, "authentication failed", false);
            boolean uploaded = upload.uploadAndArchive(client, token, dir, Upload.suggestRemotePath(dir));
            return uploaded
                    ? new Result(job, "uploaded and archived", true)
                    : new Result(job, "some uploads failed — folder left in Camera, run again", false);
        } catch (Exception e) {
            return new Result(job, "error: " + e.getMessage(), false);
        }
    }

    /**
     * Resize photos, resize videos and add the location to filenames, in place.
     * Every step skips work that is already done.
     *
     * @return null on success, otherwise what failed
     */
    static String prepare(Path dir, Profile profile, boolean hasVideos) throws IOException {
        String dirArg = dir.toString();
        System.out.println("▶ Photos");
        int code = new ResizeImages().run(new String[]{dirArg, "--quiet",
                "--long-side", String.valueOf(profile.photoLongSide), "--output", "overwrite", "--apply"});
        if (code != 0) return "photo resize failed (exit " + code + ")";

        if (hasVideos) {
            System.out.println("▶ Videos");
            List<String> videoArgs = new ArrayList<>(List.of(dirArg, "--quiet",
                    "--long-side", String.valueOf(profile.videoLongSide),
                    "--crf", String.valueOf(profile.videoCrf), "--output", "overwrite", "--apply"));
            if (profile.videoMaxBitrateKbps > 0) {
                videoArgs.addAll(List.of("--max-bitrate", String.valueOf(profile.videoMaxBitrateKbps)));
            }
            code = new ResizeVideos().run(videoArgs.toArray(String[]::new));
            if (code != 0) return "video resize failed (exit " + code + ")";
        }

        // Rename before uploading: renaming afterwards would leave both names on OneDrive
        System.out.println("▶ Location");
        Path report = Files.createTempFile("rename-plan-", ".txt");
        try {
            code = new AddFilenamesWithLocation().run(new String[]{dirArg, "--quiet", "--apply", "--report", report.toString()});
        } finally {
            Files.deleteIfExists(report);
        }
        if (code != 0) return "location rename failed (exit " + code + ")";
        return null;
    }

    // --- Helpers ---

    /** Dated folders (name starts with yyyyMMdd) directly under the camera directory, sorted by name. */
    static List<Folder> listFolders(Path cameraDir) throws IOException {
        List<Folder> result = new ArrayList<>();
        if (!Files.isDirectory(cameraDir)) return result;
        try (Stream<Path> stream = Files.list(cameraDir)) {
            for (Path dir : stream.filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().matches("\\d{8}\\b.*"))
                    .sorted().toList()) {
                int photos = 0, videos = 0;
                long bytes = 0;
                try (Stream<Path> files = Files.list(dir)) {
                    for (Path file : files.filter(Files::isRegularFile).toList()) {
                        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
                        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) photos++;
                        else if (name.endsWith(".mp4") || name.endsWith(".mov") || name.endsWith(".m4v")) videos++;
                        bytes += Files.size(file);
                    }
                }
                result.add(new Folder(dir, photos, videos, bytes));
            }
        }
        return result;
    }

    /**
     * Parses "all", "3", "1,4-6" into sorted 1-based indexes (folder order = chronological).
     * Blank input means all when blankMeansAll, otherwise none.
     */
    static Set<Integer> parseSelection(String input, int max, boolean blankMeansAll) {
        String trimmed = input == null ? "" : input.trim().toLowerCase(Locale.ROOT);
        Set<Integer> result = new TreeSet<>();
        if (trimmed.equals("all") || (trimmed.isEmpty() && blankMeansAll)) {
            for (int i = 1; i <= max; i++) result.add(i);
            return result;
        }
        if (trimmed.isEmpty() || trimmed.equals("none")) return result;
        for (String part : trimmed.split("[,\\s]+")) {
            if (part.isEmpty()) continue;
            String[] range = part.split("-", 2);
            try {
                int from = Integer.parseInt(range[0].trim());
                int to = range.length == 2 ? Integer.parseInt(range[1].trim()) : from;
                for (int i = Math.min(from, to); i <= Math.max(from, to); i++) {
                    if (i >= 1 && i <= max) result.add(i);
                }
            } catch (NumberFormatException e) {
                System.out.println("  (ignoring '" + part + "')");
            }
        }
        return result;
    }

    static String formatSize(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
        if (bytes >= 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        if (bytes >= 1024) return String.format("%.1f KB", bytes / 1024.0);
        return bytes + " B";
    }
}
