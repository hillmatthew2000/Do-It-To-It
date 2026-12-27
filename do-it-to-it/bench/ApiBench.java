import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * Times the packaged application end to end: startup, and the main API calls against a throwaway
 * database seeded with generated tasks. Every run uses a new temporary data directory, so it never
 * touches the tasks in your home directory.
 *
 * <pre>
 *   ./mvnw -DskipTests package
 *   java bench/ApiBench.java [--jar target/do-it-to-it-0.0.1-SNAPSHOT.jar] [--port 18631]
 *        [--tasks 5000] [--iterations 30] [--startups 0] [--console-startups 0] [--jvm-arg -Xmx256m]...
 *        [--app-arg --server.compression.enabled=true]... [--only "list"] [--jfr recording.jfr]
 * </pre>
 *
 * {@code --startups n} and {@code --console-startups n} only measure how long the web app takes to
 * answer its health check, or the console to show its menu and exit, over n fresh starts.
 */
public class ApiBench {

    private static Path jar = Path.of("target/do-it-to-it-0.0.1-SNAPSHOT.jar");
    private static int port = 18631;
    private static int taskCount = 5000;
    private static int iterations = 30;
    private static int startups = 0;
    private static int consoleStartups = 0;
    private static final List<String> jvmArgs = new ArrayList<>();
    private static final List<String> appArgs = new ArrayList<>();
    private static Path jfr;
    private static String only = "";

    private static final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public static void main(String[] args) throws Exception {
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--jar" -> jar = Path.of(args[++i]);
                case "--port" -> port = Integer.parseInt(args[++i]);
                case "--tasks" -> taskCount = Integer.parseInt(args[++i]);
                case "--iterations" -> iterations = Integer.parseInt(args[++i]);
                case "--startups" -> startups = Integer.parseInt(args[++i]);
                case "--console-startups" -> consoleStartups = Integer.parseInt(args[++i]);
                case "--jvm-arg" -> jvmArgs.add(args[++i]);
                case "--app-arg" -> appArgs.add(args[++i]);
                case "--jfr" -> jfr = Path.of(args[++i]).toAbsolutePath();
                case "--only" -> only = args[++i];
                default -> throw new IllegalArgumentException("Unknown option " + args[i]);
            }
        }
        if (jfr != null) {
            jvmArgs.add("-XX:StartFlightRecording=name=bench,settings=profile,filename=" + jfr);
        }
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException("No jar at " + jar + "; build it with ./mvnw -DskipTests package");
        }
        if (startups > 0 || consoleStartups > 0) {
            for (int i = 0; i < startups; i++) {
                try (Server server = Server.start()) {
                    System.out.printf(
                            Locale.ROOT,
                            "web startup %d: %d ms to first API answer, ready.time %s s, rss %s MB%n",
                            i + 1,
                            server.startupMillis,
                            metric("application.ready.time"),
                            server.rssMegabytes());
                }
            }
            for (int i = 0; i < consoleStartups; i++) {
                System.out.printf(Locale.ROOT, "console startup %d: %d ms to menu and exit%n", i + 1, consoleRun());
            }
            return;
        }
        try (Server server = Server.start()) {
            System.out.printf(Locale.ROOT, "startup: %d ms to first API answer%n", server.startupMillis);
            runWorkload(server);
        }
    }

    private static void runWorkload(Server server) throws Exception {
        byte[] seed = exportDocument(taskCount).getBytes(StandardCharsets.UTF_8);
        // The same document with its last task invalid: parsed and validated, but nothing is stored.
        String document = new String(seed, StandardCharsets.UTF_8);
        int last = document.lastIndexOf("{\"description\":\"");
        byte[] invalid = (document.substring(0, last) + "{\"description\":\" \"}]}").getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < 5; i++) {
            send(post("/api/todos/import", invalid), 400); // warm up the import path
        }
        long start = System.nanoTime();
        send(post("/api/todos/import", invalid), 400);
        System.out.printf(Locale.ROOT, "import rejected by validation: %.1f ms%n", millisSince(start));
        start = System.nanoTime();
        HttpResponse<byte[]> imported = send(post("/api/todos/import", seed), 200);
        System.out.printf(
                Locale.ROOT,
                "import %d tasks: %.1f ms (%s)%n",
                taskCount,
                millisSince(start),
                new String(imported.body(), StandardCharsets.UTF_8));

        long id = taskCount / 2;
        List<Scenario> scenarios = List.of(
                new Scenario("list (default sort)", "/api/todos"),
                new Scenario("list sort=PRIORITY", "/api/todos?sort=PRIORITY"),
                new Scenario("list sort=DESCRIPTION", "/api/todos?sort=DESCRIPTION"),
                new Scenario("list status=PENDING", "/api/todos?status=PENDING"),
                new Scenario("list q=report", "/api/todos?q=report"),
                new Scenario("stats", "/api/todos/stats"),
                new Scenario("get one", "/api/todos/" + id),
                new Scenario("export json", "/api/todos/export"),
                new Scenario("export csv", "/api/todos/export?format=csv"),
                new Scenario("index.html", "/"),
                new Scenario("app.js", "/js/app.js"));

        System.out.printf(
                Locale.ROOT,
                "%-24s %10s %10s %10s %12s %12s %10s %8s%n",
                "scenario",
                "median ms",
                "p90 ms",
                "min ms",
                "bytes",
                "gzip bytes",
                "gzip ms",
                "db conns");
        for (Scenario scenario : scenarios) {
            if (!scenario.name().contains(only)) {
                continue;
            }
            for (int i = 0; i < Math.max(5, iterations / 3); i++) {
                send(get(scenario.path(), false), 200); // warm up
            }
            double[] times = new double[iterations];
            int bytes = 0;
            for (int i = 0; i < iterations; i++) {
                long t = System.nanoTime();
                bytes = send(get(scenario.path(), false), 200).body().length;
                times[i] = millisSince(t);
            }
            // The same requests from a client that accepts gzip, as browsers do.
            double[] gzipTimes = new double[iterations];
            for (int i = 0; i < iterations; i++) {
                long t = System.nanoTime();
                send(get(scenario.path(), true), 200);
                gzipTimes[i] = millisSince(t);
            }
            Arrays.sort(gzipTimes);
            double connectionsBefore = connectionCheckouts();
            send(get(scenario.path(), false), 200);
            long connections = Math.round(connectionCheckouts() - connectionsBefore);
            HttpResponse<byte[]> gzipped = send(get(scenario.path(), true), 200);
            String encoding = gzipped.headers().firstValue("Content-Encoding").orElse("");
            byte[] decoded = encoding.equals("gzip") ? gunzip(gzipped.body()) : gzipped.body();
            byte[] plain = send(get(scenario.path(), false), 200).body();
            boolean sameContent = Arrays.equals(decoded, plain) || scenario.path().contains("export");
            Arrays.sort(times);
            System.out.printf(
                    Locale.ROOT,
                    "%-24s %10.2f %10.2f %10.2f %12d %12s %10.2f %8d%s%n",
                    scenario.name(),
                    times[times.length / 2],
                    times[(int) (times.length * 0.9)],
                    times[0],
                    bytes,
                    encoding.equals("gzip") ? String.valueOf(gzipped.body().length) : "-",
                    gzipTimes[gzipTimes.length / 2],
                    connections,
                    sameContent ? "" : "  (decoded content differs!)");
        }

        // Writes: one task at a time, as the web UI does.
        double[] patchTimes = new double[iterations];
        for (int i = 0; i < iterations; i++) {
            long t = System.nanoTime();
            send(
                    HttpRequest.newBuilder(uri("/api/todos/" + (i + 1)))
                            .method(
                                    "PATCH",
                                    HttpRequest.BodyPublishers.ofString("{\"priority\":\"HIGH\"}"))
                            .header("Content-Type", "application/json")
                            .build(),
                    200);
            patchTimes[i] = millisSince(t);
        }
        Arrays.sort(patchTimes);
        System.out.printf(Locale.ROOT, "%-24s %10.2f%n", "patch one", patchTimes[patchTimes.length / 2]);

        start = System.nanoTime();
        HttpResponse<byte[]> deleted = send(
                HttpRequest.newBuilder(uri("/api/todos/completed")).DELETE().build(), 200);
        System.out.printf(
                Locale.ROOT,
                "delete completed: %.1f ms (%s)%n",
                millisSince(start),
                new String(deleted.body(), StandardCharsets.UTF_8));
        System.out.printf(
                Locale.ROOT,
                "after workload: heap used %s MB, rss %s MB%n",
                metricMegabytes("jvm.memory.used", "area:heap"),
                server.rssMegabytes());
    }

    private record Scenario(String name, String path) {}

    /** A JSON export with a realistic mix of statuses, priorities, due dates and description lengths. */
    static String exportDocument(int count) {
        String[] words = {"report", "budget", "call", "dentist", "review", "draft", "plan", "fix", "book", "send"};
        String[] statuses = {"PENDING", "IN_PROGRESS", "COMPLETED"};
        String[] priorities = {"LOW", "MEDIUM", "HIGH"};
        StringBuilder json = new StringBuilder("{\"app\":\"do-it-to-it\",\"formatVersion\":1,\"tasks\":[");
        LocalDate base = LocalDate.of(2026, 1, 1);
        for (int i = 0; i < count; i++) {
            if (i > 0) {
                json.append(',');
            }
            StringBuilder description = new StringBuilder();
            for (int w = 0; w < 3 + i % 12; w++) {
                description.append(words[(i * 7 + w * 3) % words.length]).append(w % 4 == 3 ? ", " : " ");
            }
            description.append('#').append(i);
            json.append("{\"description\":\"").append(description).append('"');
            json.append(",\"status\":\"").append(statuses[i % 3]).append('"');
            json.append(",\"priority\":\"").append(priorities[(i / 3) % 3]).append('"');
            if (i % 4 != 0) {
                json.append(",\"dueDate\":\"").append(base.plusDays(i % 400)).append('"');
            }
            String created = java.time.Instant.parse("2026-01-01T00:00:00Z").plusSeconds(i * 61L).toString();
            json.append(",\"createdAt\":\"").append(created).append("\",\"updatedAt\":\"").append(created);
            json.append("\"}");
        }
        return json.append("]}").toString();
    }

    private static long consoleRun() throws IOException, InterruptedException {
        Path dataDir = Files.createTempDirectory("do-it-to-it-bench");
        try {
            List<String> command = javaCommand();
            command.add("--todo.data-dir=" + dataDir);
            long start = System.nanoTime();
            Process process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(dataDir.resolve("stdout.txt").toFile())
                    .start();
            try {
                process.getOutputStream().write("0\n".getBytes(StandardCharsets.UTF_8));
                process.getOutputStream().close();
                if (!process.waitFor(120, TimeUnit.SECONDS) || process.exitValue() != 0) {
                    throw new IllegalStateException("console did not exit cleanly");
                }
                return (System.nanoTime() - start) / 1_000_000;
            } finally {
                process.destroyForcibly();
            }
        } finally {
            deleteRecursively(dataDir);
        }
    }

    private static List<String> javaCommand() {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(jvmArgs);
        command.add("-jar");
        command.add(jar.toString());
        return command;
    }

    /** The web app, started on a fresh data directory and stopped (and the directory deleted) on close. */
    static final class Server implements AutoCloseable {
        final Process process;
        final Path dataDir;
        final long startupMillis;

        private Server(Process process, Path dataDir, long startupMillis) {
            this.process = process;
            this.dataDir = dataDir;
            this.startupMillis = startupMillis;
        }

        static Server start() throws IOException, InterruptedException {
            Path dataDir = Files.createTempDirectory("do-it-to-it-bench");
            List<String> command = javaCommand();
            command.addAll(List.of(
                    "--spring",
                    "--server.port=" + port,
                    "--todo.data-dir=" + dataDir,
                    "--management.endpoints.web.exposure.include=health,info,metrics"));
            command.addAll(appArgs);
            long start = System.nanoTime();
            Process process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(dataDir.resolve("stdout.txt").toFile())
                    .start();
            Runtime.getRuntime().addShutdownHook(new Thread(process::destroyForcibly));
            while (true) {
                if (!process.isAlive()) {
                    throw new IllegalStateException("The app exited during startup; see " + dataDir);
                }
                try {
                    // An API call rather than the health check, which can answer before JPA is ready.
                    if (http.send(get("/api/todos/stats", false), HttpResponse.BodyHandlers.discarding())
                                    .statusCode()
                            == 200) {
                        break;
                    }
                } catch (IOException e) {
                    // not listening yet
                }
                Thread.sleep(20);
                if (millisSince(start) > 120_000) {
                    process.destroyForcibly();
                    throw new IllegalStateException("The app did not start within 2 minutes");
                }
            }
            return new Server(process, dataDir, (System.nanoTime() - start) / 1_000_000);
        }

        String rssMegabytes() {
            try {
                long pid = process.pid();
                if (System.getProperty("os.name").startsWith("Windows")) {
                    Process tasklist = new ProcessBuilder(
                                    "tasklist", "/FI", "PID eq " + pid, "/FO", "CSV", "/NH")
                            .redirectErrorStream(true)
                            .start();
                    String out = new String(tasklist.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                    tasklist.waitFor();
                    Matcher m = Pattern.compile("\"([\\d,.]+) K\"").matcher(out);
                    return m.find() ? String.valueOf(Long.parseLong(m.group(1).replaceAll("[,.]", "")) / 1024) : "?";
                }
                for (String line : Files.readAllLines(Path.of("/proc/" + pid + "/status"))) {
                    if (line.startsWith("VmRSS:")) {
                        return String.valueOf(Long.parseLong(line.replaceAll("\\D", "")) / 1024);
                    }
                }
                return "?";
            } catch (IOException | InterruptedException e) {
                return "?";
            }
        }

        @Override
        public void close() throws IOException, InterruptedException {
            if (jfr != null) {
                // The process is killed rather than shut down, so write the recording first.
                Path jcmd = Path.of(System.getProperty("java.home"), "bin", "jcmd");
                new ProcessBuilder(jcmd.toString(), String.valueOf(process.pid()), "JFR.stop", "name=bench")
                        .inheritIO()
                        .start()
                        .waitFor();
            }
            process.destroy();
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor(20, TimeUnit.SECONDS);
            }
            deleteRecursively(dataDir);
        }
    }

    private static String metric(String name) throws IOException, InterruptedException {
        HttpResponse<byte[]> response = http.send(get("/actuator/metrics/" + name, false), HttpResponse.BodyHandlers.ofByteArray());
        for (int i = 0; i < 500 && response.statusCode() == 404; i++) {
            Thread.sleep(20); // not recorded until the application is ready
            response = http.send(get("/actuator/metrics/" + name, false), HttpResponse.BodyHandlers.ofByteArray());
        }
        String body = new String(response.body(), StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("\"value\":([0-9.Ee+-]+)").matcher(body);
        return m.find() ? String.format(Locale.ROOT, "%.2f", Double.parseDouble(m.group(1))) : "?";
    }

    /** How many times a database connection has been taken from the pool so far. */
    private static double connectionCheckouts() throws IOException, InterruptedException {
        String body = new String(
                send(get("/actuator/metrics/hikaricp.connections.usage", false), 200).body(), StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("\"statistic\":\"COUNT\",\"value\":([0-9.Ee+-]+)")
                .matcher(body);
        return m.find() ? Double.parseDouble(m.group(1)) : Double.NaN;
    }

    private static String metricMegabytes(String name, String tag) throws IOException, InterruptedException {
        String body = new String(
                send(get("/actuator/metrics/" + name + "?tag=" + tag, false), 200).body(), StandardCharsets.UTF_8);
        Matcher m = Pattern.compile("\"value\":([0-9.Ee+-]+)").matcher(body);
        return m.find() ? String.valueOf((long) (Double.parseDouble(m.group(1)) / (1024 * 1024))) : "?";
    }

    private static URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static HttpRequest get(String path, boolean gzip) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).GET();
        if (gzip) {
            builder.header("Accept-Encoding", "gzip");
        }
        return builder.build();
    }

    private static HttpRequest post(String path, byte[] json) {
        return HttpRequest.newBuilder(uri(path))
                .POST(HttpRequest.BodyPublishers.ofByteArray(json))
                .header("Content-Type", "application/json")
                .build();
    }

    private static HttpResponse<byte[]> send(HttpRequest request, int expectedStatus)
            throws IOException, InterruptedException {
        HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != expectedStatus) {
            throw new IllegalStateException(request.method() + " " + request.uri() + " returned "
                    + response.statusCode() + ": " + new String(response.body(), StandardCharsets.UTF_8));
        }
        return response;
    }

    private static byte[] gunzip(byte[] bytes) {
        try (var in = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
            var out = new ByteArrayOutputStream();
            in.transferTo(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static double millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000.0;
    }

    private static void deleteRecursively(Path dir) throws IOException {
        // H2 may hold the file for a moment after the process exits on Windows.
        for (int attempt = 0; attempt < 20; attempt++) {
            try (Stream<Path> paths = Files.walk(dir)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
                return;
            } catch (IOException e) {
                try {
                    Thread.sleep(250);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        System.err.println("Could not delete " + dir);
    }
}
