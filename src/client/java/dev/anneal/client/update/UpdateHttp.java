package dev.anneal.client.update;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The updater's HTTP. A request carries the User-Agent "Anneal/&lt;version&gt;" and nothing about the player: Java's
 * HttpClient sends cookies only through a cookie handler, and none is given. HTTPS only; plain HTTP is allowed to this
 * Mac alone, for tests. Redirects are followed except from HTTPS to HTTP. A body that stops arriving for 30 seconds
 * fails instead of hanging.
 */
final class UpdateHttp {
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(15);
    static final Duration HEADERS_TIMEOUT = Duration.ofSeconds(30);
    /** How long a body may send nothing before it fails (shortened by the contracts). */
    static volatile long stallNanos = TimeUnit.SECONDS.toNanos(30);

    private UpdateHttp() {}

    static String userAgent(String annealVersion) {
        return "Anneal/" + annealVersion;
    }

    static boolean allowed(URI u) {
        String scheme = u.getScheme(), host = u.getHost();
        if (scheme == null || host == null) return false;
        if (scheme.equalsIgnoreCase("https")) return true;
        return scheme.equalsIgnoreCase("http") && (host.equals("127.0.0.1") || host.equals("localhost") || host.equals("[::1]"));
    }

    static HttpClient client() {
        return HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).followRedirects(HttpClient.Redirect.NORMAL).build();
    }

    /** Ends a client without waiting: close() would wait for a stalled server to finish its response. */
    static void stop(HttpClient client) {
        client.shutdownNow();
    }

    /** A GET's status, the headers the updater reads, and its body (closed by the caller). */
    record Opened(int status, long contentLength, String contentRange, InputStream body) implements AutoCloseable {
        @Override
        public void close() throws IOException { body.close(); }
    }

    /** Sends a GET (from byte {@code from} on, when above 0) and returns once the headers are in. */
    static Opened open(HttpClient client, URI uri, String userAgent, long from) throws IOException, InterruptedException {
        if (!allowed(uri)) throw new UpdateFailure(UpdateFailure.Problem.INSECURE_LINK, uri.toString());
        var request = HttpRequest.newBuilder(uri)
            .timeout(HEADERS_TIMEOUT)
            .header("User-Agent", userAgent)
            .header("Accept", "*/*");
        if (from > 0) request.header("Range", "bytes=" + from + "-");
        HttpResponse<InputStream> response = client.send(request.GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        var headers = response.headers();
        return new Opened(response.statusCode(), headers.firstValueAsLong("content-length").orElse(-1),
            headers.firstValue("content-range").orElse(null), response.body());
    }

    /** The body of a small text file, or null for HTTP 404. Other statuses, and bodies over {@code max} bytes, fail. */
    static String text(URI uri, String userAgent, int max) throws IOException, InterruptedException {
        var client = client();
        try (var opened = open(client, uri, userAgent, 0)) {
            if (opened.status() == 404) return null;
            if (opened.status() != 200) throw new UpdateFailure(UpdateFailure.Problem.HTTP_STATUS, String.valueOf(opened.status()));
            var out = new ByteArrayOutputStream();
            copy(opened.body(), out, max);
            return out.toString(StandardCharsets.UTF_8);
        } finally {
            stop(client);
        }
    }

    /**
     * Copies until the end of {@code in} and returns the byte count. More than {@code max} bytes fails with TOO_LARGE; a
     * body that stalls fails with STALLED.
     */
    static long copy(InputStream in, OutputStream out, long max) throws IOException {
        try (var watchdog = new Watchdog(in)) {
            byte[] buffer = new byte[64 << 10];
            long total = 0;
            while (true) {
                int n;
                try {
                    n = in.read(buffer);
                } catch (IOException e) {
                    if (watchdog.fired) throw new UpdateFailure(UpdateFailure.Problem.STALLED, null);
                    throw e;
                }
                if (n < 0) return total;
                if (total + n > max) throw new UpdateFailure(UpdateFailure.Problem.TOO_LARGE, null);
                out.write(buffer, 0, n);
                total += n;
                watchdog.last = System.nanoTime();
            }
        }
    }

    /** Closes the stream when nothing has arrived for {@link #stallNanos}, which wakes a read blocked on it. */
    private static final class Watchdog implements AutoCloseable {
        private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "Anneal update watchdog");
            t.setDaemon(true);
            return t;
        });
        volatile long last = System.nanoTime();
        volatile boolean fired;

        Watchdog(InputStream in) {
            long stall = stallNanos, period = Math.max(TimeUnit.MILLISECONDS.toNanos(100), stall / 6);
            timer.scheduleAtFixedRate(() -> {
                if (System.nanoTime() - last > stall) {
                    fired = true;
                    try {
                        in.close();
                    } catch (IOException ignored) {
                        // the blocked read fails either way
                    }
                }
            }, period, period, TimeUnit.NANOSECONDS);
        }

        @Override
        public void close() {
            timer.shutdownNow();
        }
    }
}
