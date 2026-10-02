package io.idempotent.payments.proof;

import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Fires N concurrent requests at one idempotency key, then asks Postgres how
 * many payments were really written.
 *
 * Run with: mvn -q test-compile exec:java -Dexec.args="--n 500"
 * Flags: --n, --url, --db, --key, --retries, --label
 */
public final class Proof {

    enum State { CREATED, REPLAYED, CONFLICT, ERROR }

    record Result(State state, int status, int attempts, String servedBy, String bodyHash) {}

    private static final String PAYLOAD =
            "{\"amount\":4200,\"currency\":\"EUR\",\"reference\":\"invoice-7781\"}";

    private final int n;
    private final int retries;
    private final String base;
    private final String db;
    private final String key;
    private final String label;

    // The JDK client places no cap on HTTP/1.1 connections per host, so each
    // caller gets its own socket and the burst is not quietly serialised. That
    // cap is the difference between testing the database and testing the client.
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private Proof(Map<String, String> args) {
        this.n = Integer.parseInt(args.getOrDefault("n", "500"));
        this.retries = Integer.parseInt(args.getOrDefault("retries", "20"));
        this.base = args.getOrDefault("url", "http://localhost:8080");
        this.db = args.getOrDefault("db",
                System.getenv().getOrDefault("DATABASE_URL", "postgres://idem:idem@localhost:5432/idem"));
        this.key = args.getOrDefault("key", "proof-" + System.currentTimeMillis());
        this.label = args.getOrDefault("label", "current");
    }

    public static void main(String[] argv) throws Exception {
        int failed = new Proof(parseArgs(argv)).run();
        System.exit(failed > 0 ? 1 : 0);
    }

    private int run() throws Exception {
        System.out.printf("firing %d concurrent requests at %s%n", n, base);
        System.out.printf("key: %s%n%n", key);

        // Every caller is started and parked on the gate before any of them is
        // released. Starting them one by one would stagger the burst past the
        // window being tested.
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch gate = new CountDownLatch(1);
        List<Result> results = new ArrayList<>(n);
        long elapsed;

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Result>> tasks = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                tasks.add(pool.submit(() -> {
                    ready.countDown();
                    gate.await();
                    return fire();
                }));
            }
            ready.await();
            long t0 = System.nanoTime();
            gate.countDown();
            for (Future<Result> task : tasks) results.add(task.get());
            elapsed = Duration.ofNanos(System.nanoTime() - t0).toMillis();
        }

        return report(results, elapsed);
    }

    private Result fire() {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/payments"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(PAYLOAD))
                .build();

        for (int attempt = 1; ; attempt++) {
            try {
                HttpResponse<String> res = http.send(request, HttpResponse.BodyHandlers.ofString());
                int status = res.statusCode();

                // 409 means the winner holds the key but has not committed yet.
                // That is the endpoint working, not failing.
                if (status == 409 && attempt <= retries) {
                    Thread.sleep(attempt * 25L);
                    continue;
                }

                boolean replayed = "true".equals(res.headers().firstValue("idempotency-replayed").orElse(""));
                boolean ok = status >= 200 && status < 300;
                State state = status == 409 ? State.CONFLICT
                        : ok && replayed ? State.REPLAYED
                        : ok ? State.CREATED
                        : State.ERROR;

                return new Result(state, status, attempt,
                        res.headers().firstValue("x-served-by").orElse("unknown"),
                        sha256(res.body()).substring(0, 12));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Result(State.ERROR, 0, attempt, "unreachable", "");
            } catch (Exception e) {
                return new Result(State.ERROR, 0, attempt, "unreachable", "");
            }
        }
    }

    private int report(List<Result> results, long elapsed) throws Exception {
        Map<String, Integer> bodies = new LinkedHashMap<>();
        Map<String, Integer> instances = new TreeMap<>();
        int created = 0, replayed = 0, conflicts = 0, errors = 0, maxAttempts = 0;

        for (Result r : results) {
            instances.merge(r.servedBy(), 1, Integer::sum);
            maxAttempts = Math.max(maxAttempts, r.attempts());
            if (r.state() == State.CREATED || r.state() == State.REPLAYED) {
                bodies.merge(r.bodyHash(), 1, Integer::sum);
            }
            switch (r.state()) {
                case CREATED -> created++;
                case REPLAYED -> replayed++;
                case CONFLICT -> conflicts++;
                case ERROR -> errors++;
            }
        }

        long[] counts = counts();
        long rows = counts[0];

        System.out.printf("=== %s ===%n", label);
        row("wall clock", elapsed + " ms");
        row("payment rows created", rows);
        row("idempotency key rows", counts[1]);
        row("HTTP 201 created", created);
        row("HTTP replays", replayed);
        row("distinct bodies", bodies.size());
        row("unresolved 409s", conflicts);
        row("errors", errors);
        row("max attempts by one", maxAttempts);
        List<String> served = new ArrayList<>();
        instances.forEach((name, count) -> served.add(name + "=" + count));
        row("served by", String.join("  ", served));

        if (bodies.size() > 1) {
            System.out.println("\ndistinct response bodies (each one is a separate payment):");
            bodies.forEach((hash, count) -> System.out.printf("  %s  x%d%n", hash, count));
        }

        record Check(String name, boolean ok, String detail) {}
        List<Check> checks = List.of(
                new Check("exactly one payment row", rows == 1, String.valueOf(rows)),
                new Check("exactly one 201 created", created == 1, String.valueOf(created)),
                new Check("all others replayed", replayed == n - 1, replayed + ", want " + (n - 1)),
                new Check("one distinct response body", bodies.size() == 1, String.valueOf(bodies.size())),
                new Check("no errors", errors == 0, String.valueOf(errors)),
                new Check("no unresolved conflicts", conflicts == 0, String.valueOf(conflicts)));

        System.out.println();
        int failed = 0;
        for (Check c : checks) {
            if (!c.ok()) failed++;
            System.out.printf("[%s] %-28s %s%n", c.ok() ? "PASS" : "FAIL", c.name(), c.detail());
        }

        if (failed > 0) {
            System.out.printf("%n%d/%d checks failed. Duplicates: %d extra payment rows.%n",
                    failed, checks.size(), rows - 1);
        } else {
            System.out.printf("%nall %d checks passed.%n", checks.size());
        }
        return failed;
    }

    /** Ground truth: what is actually in the tables for this key. */
    private long[] counts() throws Exception {
        Jdbc conn = Jdbc.from(db);
        try (Connection c = DriverManager.getConnection(conn.url(), conn.user(), conn.password())) {
            return new long[] {
                    count(c, "SELECT count(*) FROM payments WHERE idempotency_key = ?"),
                    count(c, "SELECT count(*) FROM idempotency_keys WHERE key = ?"),
            };
        }
    }

    private long count(Connection c, String sql) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    /** Accepts postgres://user:pass@host:port/db (as the Makefile passes) or a jdbc: URL. */
    record Jdbc(String url, String user, String password) {
        static Jdbc from(String dsn) {
            if (dsn.startsWith("jdbc:")) {
                return new Jdbc(dsn, System.getenv("DB_USER"), System.getenv("DB_PASSWORD"));
            }
            URI uri = URI.create(dsn);
            String user = null, password = null;
            if (uri.getRawUserInfo() != null) {
                String[] parts = uri.getRawUserInfo().split(":", 2);
                user = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
                if (parts.length > 1) password = URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
            int port = uri.getPort() == -1 ? 5432 : uri.getPort();
            String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
            return new Jdbc("jdbc:postgresql://" + uri.getHost() + ":" + port + uri.getRawPath() + query, user, password);
        }
    }

    private static Map<String, String> parseArgs(String[] argv) {
        Map<String, String> args = new HashMap<>();
        for (int i = 0; i < argv.length; i++) {
            String arg = argv[i];
            if (!arg.startsWith("--")) continue;
            String name = arg.substring(2);
            int eq = name.indexOf('=');
            if (eq >= 0) {
                args.put(name.substring(0, eq), name.substring(eq + 1));
            } else if (i + 1 < argv.length) {
                args.put(name, argv[++i]);
            }
        }
        return args;
    }

    private static void row(String label, Object value) {
        System.out.printf("%-22s%s%n", label, value);
    }

    private static String sha256(String text) throws Exception {
        return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }
}
