package net.lckx.onedrive;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Scanner;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Compares archived folders in ~/Downloads/OneDrive/yyyy/ with their copy on OneDrive (yyyy/folder):
 * <ul>
 *   <li>files missing on OneDrive or with a different size → upload (the local archive wins)</li>
 *   <li>junk on OneDrive (.DS_Store, rename reports, temp files) → delete</li>
 *   <li>files only on OneDrive → remove, download or leave them (usually old names after renaming)</li>
 * </ul>
 * Optionally compresses and renames the archived folder first (same steps and profiles as ProcessCamera),
 * which is how older folders with 12 Mbit/s videos get smaller on OneDrive too.
 * Deleting on OneDrive moves files to the OneDrive recycle bin.
 */
public class SyncCheck {

    record Diff(List<String> toUpload, List<String> junkRemote, List<String> remoteOnly, int inSync) {}

    void main() throws Exception {
        var scanner = new Scanner(System.in);
        var upload = new Upload();
        upload.quiet = true;
        HttpClient client = upload.newHttpClient();

        while (round(scanner, upload, client)) {
            System.out.println();
        }
    }

    boolean round(Scanner scanner, Upload upload, HttpClient client) throws Exception {
        List<ProcessCamera.Folder> folders = archivedFolders(Upload.ARCHIVE_BASE);
        if (folders.isEmpty()) {
            System.out.println("No archived folders found in " + Upload.ARCHIVE_BASE);
            return false;
        }
        System.out.println("Archived folders in " + Upload.ARCHIVE_BASE + ":");
        for (int i = 0; i < folders.size(); i++) {
            ProcessCamera.Folder f = folders.get(i);
            System.out.printf("  %3d) %-60s %4d photos %3d videos  %s%n",
                    i + 1, f.name(), f.photos(), f.videos(), ProcessCamera.formatSize(f.bytes()));
        }

        System.out.print("\nWhich folders to check? (e.g. all, 3, 1,4-6 — q to quit): ");
        if (!scanner.hasNextLine()) return false;
        String choice = scanner.nextLine().trim();
        if (choice.equalsIgnoreCase("q") || choice.equalsIgnoreCase("quit")) return false;
        Set<Integer> selected = ProcessCamera.parseSelection(choice, folders.size(), false);
        if (selected.isEmpty()) {
            System.out.println("Nothing selected.");
            return true;
        }

        System.out.printf("%nCompress (and add location) before syncing?%n  n — no, only compare [default]%n"
                + "  m — memory: %s%n  s — show:   %s%nChoice [n]: ",
                ProcessCamera.Profile.MEMORY.description, ProcessCamera.Profile.SHOW.description);
        if (!scanner.hasNextLine()) return false;
        ProcessCamera.Profile profile = switch (scanner.nextLine().trim().toLowerCase(Locale.ROOT)) {
            case "m", "memory" -> ProcessCamera.Profile.MEMORY;
            case "s", "show" -> ProcessCamera.Profile.SHOW;
            default -> null;
        };

        String token = upload.authenticate(client);
        if (token == null) return false;

        int n = 0;
        for (int index : selected) {
            ProcessCamera.Folder folder = folders.get(index - 1);
            System.out.printf("%n━━━ [%d/%d] %s ━━━%n", ++n, selected.size(), folder.name());
            token = upload.authenticate(client); // refresh before each folder
            if (token == null) return false;
            syncFolder(scanner, upload, client, token, folder, profile);
        }
        return true;
    }

    void syncFolder(Scanner scanner, Upload upload, HttpClient client, String token,
                    ProcessCamera.Folder folder, ProcessCamera.Profile profile) throws Exception {
        Path dir = folder.path();
        if (profile != null) {
            String error = ProcessCamera.prepare(dir, profile, folder.videos() > 0);
            if (error != null) {
                System.out.println("  ❌ " + error + " — skipping this folder");
                return;
            }
        }

        String remoteBase = Upload.suggestRemotePath(dir);
        Map<String, Long> local = listLocal(dir);
        Map<String, Long> remote = listRemote(upload, client, token, remoteBase, "");
        if (remote == null) {
            System.out.println("  ⚠️  Folder does not exist on OneDrive: " + remoteBase);
            remote = Map.of();
        }
        Diff diff = compare(local, remote);
        long uploadBytes = diff.toUpload().stream().mapToLong(local::get).sum();
        System.out.printf("  ✓ %d in sync   ⬆️ %d missing/changed on OneDrive   🗑 %d junk on OneDrive   ❓ %d only on OneDrive%n",
                diff.inSync(), diff.toUpload().size(), diff.junkRemote().size(), diff.remoteOnly().size());

        if (!diff.toUpload().isEmpty()) {
            printSome(diff.toUpload());
            if (ask(scanner, String.format("  Upload these %d file(s) (%s)? [Y/n]: ",
                    diff.toUpload().size(), ProcessCamera.formatSize(uploadBytes)), true)) {
                List<Upload.UploadTask> tasks = new ArrayList<>();
                Set<String> folders = new TreeSet<>();
                for (String rel : diff.toUpload()) {
                    String remotePath = remoteBase + "/" + rel;
                    folders.add(remotePath.substring(0, remotePath.lastIndexOf('/')));
                    tasks.add(new Upload.UploadTask(dir.resolve(rel), remotePath, local.get(rel)));
                }
                for (String f : folders) upload.ensureFolder(client, token, f);
                Upload.UploadStats stats = upload.uploadTasks(client, token, tasks, System.currentTimeMillis(), false);
                System.out.printf("  %s %d uploaded, %d failed%n", stats.failed() == 0 ? "✅" : "⚠️",
                        stats.done() - stats.failed(), stats.failed());
            }
        }

        if (!diff.junkRemote().isEmpty()) {
            printSome(diff.junkRemote());
            if (ask(scanner, "  Delete these " + diff.junkRemote().size()
                    + " junk file(s) from OneDrive (→ OneDrive recycle bin)? [Y/n]: ", true)) {
                int deleted = 0;
                for (String rel : diff.junkRemote()) {
                    if (deleteRemote(upload, client, token, remoteBase + "/" + rel)) deleted++;
                }
                System.out.printf("  🗑 %d deleted%n", deleted);
            }
        }

        if (!diff.remoteOnly().isEmpty()) {
            System.out.println("  Only on OneDrive — usually old names of files that were renamed or compressed locally:");
            printSome(diff.remoteOnly());
            System.out.print("  [r]emove from OneDrive (→ recycle bin) / [d]ownload to the archive / [s]kip [s]: ");
            String answer = scanner.hasNextLine() ? scanner.nextLine().trim().toLowerCase(Locale.ROOT) : "";
            if (answer.equals("r")) {
                int deleted = 0;
                for (String rel : diff.remoteOnly()) {
                    if (deleteRemote(upload, client, token, remoteBase + "/" + rel)) deleted++;
                }
                System.out.printf("  🗑 %d removed from OneDrive%n", deleted);
            } else if (answer.equals("d")) {
                int downloaded = 0;
                for (String rel : diff.remoteOnly()) {
                    if (download(upload, client, token, remoteBase + "/" + rel, dir.resolve(rel))) downloaded++;
                }
                System.out.printf("  ⬇️ %d downloaded%n", downloaded);
            }
        }
    }

    // --- Comparing ---

    static Diff compare(Map<String, Long> local, Map<String, Long> remote) {
        List<String> toUpload = new ArrayList<>();
        List<String> junkRemote = new ArrayList<>();
        List<String> remoteOnly = new ArrayList<>();
        int inSync = 0;
        for (var e : local.entrySet()) {
            Long remoteSize = remote.get(e.getKey());
            if (remoteSize != null && remoteSize.equals(e.getValue())) inSync++;
            else toUpload.add(e.getKey());
        }
        for (String rel : remote.keySet()) {
            String name = rel.substring(rel.lastIndexOf('/') + 1);
            if (Upload.isJunkName(name)) junkRemote.add(rel);
            else if (!local.containsKey(rel)) remoteOnly.add(rel);
        }
        return new Diff(toUpload, junkRemote, remoteOnly, inSync);
    }

    /** Dated folders in every year folder (yyyy) of the archive, oldest first. */
    static List<ProcessCamera.Folder> archivedFolders(Path archiveBase) throws IOException {
        List<ProcessCamera.Folder> result = new ArrayList<>();
        if (!Files.isDirectory(archiveBase)) return result;
        try (Stream<Path> years = Files.list(archiveBase)) {
            for (Path year : years.filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().matches("\\d{4}")).sorted().toList()) {
                result.addAll(ProcessCamera.listFolders(year));
            }
        }
        return result;
    }

    /** Relative path ("sub/name.jpg") → size of every non-junk file under dir. */
    static Map<String, Long> listLocal(Path dir) throws IOException {
        Map<String, Long> files = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                if (Upload.isJunkName(file.getFileName().toString())) continue;
                files.put(dir.relativize(file).toString().replace('\\', '/'), Files.size(file));
            }
        }
        return files;
    }

    // --- OneDrive ---

    /** Relative path → size of every file under remotePath, or null when the folder does not exist. */
    Map<String, Long> listRemote(Upload upload, HttpClient client, String token, String remotePath, String prefix)
            throws Exception {
        Map<String, Long> files = new TreeMap<>();
        String url = Upload.GRAPH_BASE + "/me/drive/root:/" + upload.encodePath(remotePath)
                + ":/children?$select=name,size,folder&$top=999";
        while (url != null && !url.isEmpty()) {
            String resp = upload.get(client, url, token);
            if (resp.trim().startsWith("{\"error\"")) {
                if (resp.contains("itemNotFound")) return prefix.isEmpty() ? null : files;
                throw new IOException("OneDrive listing failed for " + remotePath + ": " + upload.jsonString(resp, "message"));
            }
            for (String item : upload.jsonArray(resp, "value")) {
                String name = upload.jsonString(item, "name");
                if (item.contains("\"folder\"")) {
                    Map<String, Long> sub = listRemote(upload, client, token, remotePath + "/" + name, prefix + name + "/");
                    if (sub != null) files.putAll(sub);
                } else {
                    files.put(prefix + name, upload.jsonLong(item, "size"));
                }
            }
            url = upload.jsonString(resp, "@odata.nextLink");
        }
        return files;
    }

    /** Deletes a OneDrive item; it goes to the OneDrive recycle bin. */
    boolean deleteRemote(Upload upload, HttpClient client, String token, String remotePath) throws Exception {
        var request = HttpRequest.newBuilder()
                .uri(URI.create(Upload.GRAPH_BASE + "/me/drive/root:/" + upload.encodePath(remotePath)))
                .header("Authorization", "Bearer " + token)
                .DELETE().build();
        int status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        if (status == 204 || status == 200) return true;
        System.out.println("  ❌ could not delete " + remotePath + " (HTTP " + status + ")");
        return false;
    }

    boolean download(Upload upload, HttpClient client, String token, String remotePath, Path target) throws Exception {
        String meta = upload.get(client, Upload.GRAPH_BASE + "/me/drive/root:/" + upload.encodePath(remotePath), token);
        String downloadUrl = upload.jsonString(meta, "@microsoft.graph.downloadUrl");
        if (downloadUrl.isEmpty()) {
            System.out.println("  ❌ no download link for " + remotePath);
            return false;
        }
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".download.tmp");
        var request = HttpRequest.newBuilder().uri(URI.create(downloadUrl)).GET().build();
        int status = client.send(request, HttpResponse.BodyHandlers.ofFile(tmp)).statusCode();
        if (status != 200) {
            Files.deleteIfExists(tmp);
            System.out.println("  ❌ download failed for " + remotePath + " (HTTP " + status + ")");
            return false;
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        return true;
    }

    // --- Console ---

    static void printSome(List<String> names) {
        int shown = Math.min(names.size(), 15);
        for (int i = 0; i < shown; i++) System.out.println("      " + names.get(i));
        if (names.size() > shown) System.out.println("      … and " + (names.size() - shown) + " more");
    }

    static boolean ask(Scanner scanner, String question, boolean defaultYes) {
        System.out.print(question);
        if (!scanner.hasNextLine()) return false;
        String answer = scanner.nextLine().trim().toLowerCase(Locale.ROOT);
        if (answer.isEmpty()) return defaultYes;
        return answer.equals("y") || answer.equals("yes") || answer.equals("j") || answer.equals("ja");
    }
}
