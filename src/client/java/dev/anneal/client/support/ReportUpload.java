package dev.anneal.client.support;

import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;

/**
 * Sends a report zip to the Anneal reports endpoint (a private service storing it for 90 days) and
 * returns its ID. Only on the player's explicit request (ReportSending asks first); nothing is sent otherwise. Development builds can override the endpoint for isolated tests.
 */
public final class ReportUpload {
    public static final String ENDPOINT = "https://reports.annealmc.com/v1/reports";

    public record Result(String id, String error) {}

    private ReportUpload() {}

    public static String endpoint() { return dev.anneal.BuildProfile.DEVELOPMENT ? System.getProperty("anneal.reportEndpoint", ENDPOINT) : ENDPOINT; }

    static boolean validId(String id) { return id != null && id.matches("AN-[0-9A-HJKMNP-TV-Z]{4}-[0-9A-HJKMNP-TV-Z]{4}"); }

    /** Request timeout remains active until this bounded body has completed. */
    static final class SmallResponse implements HttpResponse.BodySubscriber<String> {
        private final java.util.concurrent.CompletableFuture<String> result = new java.util.concurrent.CompletableFuture<>();
        private final java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        private java.util.concurrent.Flow.Subscription subscription;
        @Override public java.util.concurrent.CompletionStage<String> getBody() { return result; }
        @Override public void onSubscribe(java.util.concurrent.Flow.Subscription value) {
            if (subscription != null) { value.cancel(); return; }
            subscription = value;
            value.request(1);
        }
        @Override public void onNext(java.util.List<java.nio.ByteBuffer> buffers) {
            if (result.isDone()) return;
            for (var buffer : buffers) {
                if (buffer.remaining() > 8192 - bytes.size()) {
                    subscription.cancel();
                    result.completeExceptionally(new java.io.IOException("The report service returned an invalid response."));
                    return;
                }
                byte[] copy = new byte[buffer.remaining()];
                buffer.get(copy);
                bytes.writeBytes(copy);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable error) { result.completeExceptionally(error); }
        @Override public void onComplete() {
            result.complete(bytes.toString(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    @FunctionalInterface private interface Payload { byte[] read() throws java.io.IOException; }

    /** Player upload: freeze and verify the reviewed bytes before creating the HTTP body. */
    public static Result send(ReportDraft draft) { return send(draft::uploadBytes); }

    /** Development fixture upload (call off the render thread). */
    public static Result send(Path zip) { return send(() -> ReportDraft.readBounded(zip)); }

    private static Result send(Payload payload) {
        try {
            byte[] bytes = payload.read();
            var info = Platform.info();
            String version = net.fabricmc.loader.api.FabricLoader.getInstance().getModContainer("anneal")
                .map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("?");
            var request = HttpRequest.newBuilder(URI.create(endpoint()))
                .timeout(Duration.ofSeconds(60))
                .header("content-type", "application/zip")
                .header("x-anneal-version", version)
                .header("x-minecraft-version", net.minecraft.SharedConstants.getCurrentVersion().name())
                .header("x-anneal-mac", info.chip() + ", " + info.memoryGb() + " GB, macOS " + info.osVersion())
                .header("x-anneal-mode", AnnealMode.kind().name().toLowerCase(java.util.Locale.ROOT))
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
            int status;
            String body;
            try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build()) {
                var response = client.send(request, ignored -> new SmallResponse());
                status = response.statusCode();
                body = response.body();
            }
            if (status == 201) {
                String id = JsonParser.parseString(body).getAsJsonObject().get("id").getAsString();
                if (!validId(id)) return new Result(null, "The report service returned an invalid report ID.");
                return new Result(id, null);
            }
            String error;
            try {
                error = JsonParser.parseString(body).getAsJsonObject().get("error").getAsString();
            } catch (RuntimeException e) {
                error = "HTTP " + status;
            }
            return new Result(null, error);
        } catch (java.io.IOException e) {
            return new Result(null, "Could not send the report (" + e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage()) + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(null, "interrupted");
        } catch (RuntimeException e) {
            return new Result(null, e.toString());
        }
    }
}
