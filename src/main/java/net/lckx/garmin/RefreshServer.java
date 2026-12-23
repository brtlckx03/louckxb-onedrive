package net.lckx.garmin;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A small helper on this Mac behind the "Refresh from Garmin" button of the day reports. The published site is static,
 * so the button asks this program to download that day again from Garmin Connect ({@code DownloadGarminFiles --refresh}),
 * write the reports and pages again, and publish the site ({@code PublishSite --deploy}).
 *
 * <p>It listens on 127.0.0.1 only and accepts requests from the published site (and local copies of it); it uses the
 * saved Garmin logins (~/.garmin-token…) and never asks for a password. When a login has expired, run
 * {@code DownloadGarminFiles} once in a terminal to log in again.
 *
 * <pre>
 *   mvn -q compile
 *   java --enable-preview -cp target/classes net.lckx.garmin.RefreshServer [--no-deploy]
 * </pre>
 * Run it from the project folder; stop it with Ctrl-C.
 */
final class RefreshServer {
    static final int PORT = 8765;
    private static final Pattern SITE = Pattern.compile("https://([a-z0-9-]+\\.)?" + Pattern.quote(PublishSite.DEFAULT_PROJECT) + "\\.pages\\.dev");
    private static final Pattern LOCAL = Pattern.compile("http://(localhost|127\\.0\\.0\\.1)(:\\d+)?");
    private static final Pattern HOST = Pattern.compile("(localhost|127\\.0\\.0\\.1)(:" + PORT + ")?");
    private static final int LOG_LINES = 12;
    /** A step that has not finished by then hangs (Garmin not answering) and is stopped, so the button works again. */
    private static final long STEP_MINUTES = 60;

    private RefreshServer() {}

    private static boolean deploy = true;

    // The one job at a time, and what the button shows while it runs.
    private static String state = "idle", step = "", account = "", day = "";
    private static final Deque<String> log = new ArrayDeque<>();

    static void main(String[] args) throws Exception {
        for (String a : args) {
            if (a.equals("--no-deploy")) deploy = false;
            else {
                System.err.println("Usage: RefreshServer [--no-deploy]");
                System.exit(1);
            }
        }
        if (Together.accounts().isEmpty()) {
            System.err.println("No account folders found; run this from the project folder.");
            System.exit(1);
        }
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), PORT), 0);
        server.createContext("/", RefreshServer::handle);
        server.start();
        System.out.printf("Refresh helper ready on http://127.0.0.1:%d for %s%s. Ctrl-C stops it.%n",
                PORT, String.join(", ", Together.accounts()), deploy ? "" : " (without publishing)");
    }

    private static void handle(HttpExchange ex) throws IOException {
        try (ex) {
            // Only this computer by name: a web site whose name was made to point here (DNS rebinding) is refused.
            String host = ex.getRequestHeaders().getFirst("Host");
            if (host == null || !HOST.matcher(host).matches()) {
                reply(ex, 403, "{\"error\":\"unknown host\"}");
                return;
            }
            String origin = ex.getRequestHeaders().getFirst("Origin");
            // Browsers always send Origin on these requests; other web sites may not use the helper.
            if (origin != null && !SITE.matcher(origin).matches() && !LOCAL.matcher(origin).matches()) {
                reply(ex, 403, "{\"error\":\"not allowed from " + esc(origin) + "\"}");
                return;
            }
            if (origin != null) {
                ex.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
                ex.getResponseHeaders().set("Vary", "Origin");
            }
            String method = ex.getRequestMethod(), path = ex.getRequestURI().getPath();
            if (method.equals("OPTIONS")) {
                // Chrome asks first before an https page may talk to this computer ("private network access").
                ex.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST");
                ex.getResponseHeaders().set("Access-Control-Allow-Private-Network", "true");
                ex.getResponseHeaders().set("Access-Control-Max-Age", "600");
                ex.sendResponseHeaders(204, -1);
                return;
            }
            if (path.equals("/status")) {
                reply(ex, 200, status());
                return;
            }
            if (path.equals("/refresh") && method.equals("POST")) {
                Map<String, String> q = query(ex.getRequestURI());
                String acc = accountOf(q.getOrDefault("dir", ""));
                LocalDate d;
                try {
                    d = LocalDate.parse(q.getOrDefault("day", ""));
                } catch (Exception e) {
                    d = null;
                }
                if (acc == null || d == null) {
                    reply(ex, 400, "{\"error\":\"unknown account or day\"}");
                    return;
                }
                if (!start(acc, d)) {
                    reply(ex, 409, status());
                    return;
                }
                reply(ex, 202, status());
                return;
            }
            reply(ex, 404, "{\"error\":\"not found\"}");
        } catch (Exception e) {
            System.err.println("Request failed: " + e);
        }
    }

    /** The account of a site folder name: "garmin" is the main account, "garmin-NAME" another one. */
    private static String accountOf(String dir) {
        String name = dir.equals("garmin") ? DescribeGarminFile.MAIN_ACCOUNT : dir.startsWith("garmin-") ? dir.substring(7) : null;
        return name != null && Together.accounts().contains(name) ? name : null;
    }

    private static synchronized boolean start(String acc, LocalDate d) {
        if (state.equals("running")) return false;
        state = "running";
        account = acc;
        day = d.toString();
        log.clear();
        Thread.ofPlatform().name("refresh").start(() -> run(acc, d));
        return true;
    }

    private static void run(String acc, LocalDate d) {
        try {
            System.out.printf("Refreshing %s, %s%n", acc, d);
            if (!step("download", javaTool("DownloadGarminFiles", "--account", acc, "--since", d.toString(), "--until", d.toString(), "--refresh"))) return;
            if (deploy && !step("publish", javaTool("PublishSite", "--deploy"))) return;
            finish("done");
        } catch (Exception e) {
            line("Failed: " + e.getMessage());
            finish("failed");
        }
    }

    private static List<String> javaTool(String tool, String... args) {
        List<String> cmd = new ArrayList<>(List.of(
                ProcessHandle.current().info().command().orElse("java"), "--enable-preview",
                "-cp", System.getProperty("java.class.path"), "net.lckx.garmin." + tool));
        cmd.addAll(List.of(args));
        return cmd;
    }

    /** Runs one program, its output into the log; false (and the job failed) when it did not end well. */
    private static boolean step(String name, List<String> cmd) throws Exception {
        synchronized (RefreshServer.class) {
            step = name;
        }
        // No input: a login that needs a password stops with a message instead of waiting for one.
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile())).start();
        Thread watchdog = Thread.ofVirtual().start(() -> {
            try {
                if (!p.waitFor(STEP_MINUTES, java.util.concurrent.TimeUnit.MINUTES)) {
                    line(name + " took over " + STEP_MINUTES + " minutes; stopped");
                    p.descendants().forEach(ProcessHandle::destroy);
                    p.destroy();
                }
            } catch (InterruptedException ignored) {
                // The step ended.
            }
        });
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            for (String l; (l = r.readLine()) != null; ) line(l);
        }
        int code = p.waitFor();
        watchdog.interrupt();
        if (code == 0) return true;
        line(name + " stopped with exit code " + code);
        finish("failed");
        return false;
    }

    private static synchronized void line(String l) {
        System.out.println("  " + l);
        log.addLast(l);
        while (log.size() > LOG_LINES) log.removeFirst();
    }

    private static synchronized void finish(String s) {
        state = s;
        System.out.printf("Refresh of %s, %s: %s%n", account, day, s);
    }

    private static synchronized String status() {
        StringBuilder b = new StringBuilder("{\"state\":\"").append(state).append("\",\"step\":\"").append(step)
                .append("\",\"account\":\"").append(esc(account)).append("\",\"day\":\"").append(day)
                .append("\",\"deploy\":").append(deploy).append(",\"log\":[");
        int i = 0;
        for (String l : log) b.append(i++ > 0 ? "," : "").append('"').append(esc(l)).append('"');
        return b.append("]}").toString();
    }

    private static Map<String, String> query(URI u) {
        Map<String, String> out = new HashMap<>();
        String q = u.getRawQuery();
        if (q == null) return out;
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            if (i > 0) out.put(java.net.URLDecoder.decode(kv.substring(0, i), StandardCharsets.UTF_8),
                    java.net.URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    private static String esc(String s) {
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.toString();
    }

    private static void reply(HttpExchange ex, int code, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(code, body.length);
        ex.getResponseBody().write(body);
    }
}
