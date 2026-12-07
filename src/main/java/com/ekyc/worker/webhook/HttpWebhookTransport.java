package com.ekyc.worker.webhook;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * The real HTTP transport: a POST to the bank's endpoint.
 *
 * <p><strong>WHY THE TIMEOUT IS SHORT AND FIXED.</strong> The bank's endpoint is a third-party
 * system, and the dispatcher's work — signing, recording the attempt, scheduling the retry —
 * happens AROUND this call. A transport with no timeout would let one slow endpoint hold a
 * worker's thread indefinitely, and the retry schedule would stop meaning anything: a
 * delivery stuck in a call that never returns is a delivery that never reaches its next
 * attempt time.
 *
 * <p><strong>WHY THE RESPONSE BODY IS TRUNCATED HERE.</strong> The snippet is stored as
 * evidence for an operator. A bank's error page can be megabytes of HTML, and the delivery
 * row is not an archive.
 */
public class HttpWebhookTransport implements WebhookTransport {

    /**
     * How much of the response body is kept as the snippet.
     *
     * <p>Enough to tell "your endpoint returned an XML error" from "your endpoint is behind
     * a proxy that returned a login page", and not enough to make the delivery row large.
     */
    public static final int RESPONSE_SNIPPET_LIMIT = 2000;

    /**
     * The default request timeout.
     *
     * <p>Short enough that a hung endpoint cannot stall the schedule, long enough that a
     * slow-but-working bank is not failed spuriously.
     */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    private final HttpClient client;
    private final Duration timeout;

    /**
     * Creates a transport with the default timeout.
     */
    public HttpWebhookTransport() {
        this(DEFAULT_TIMEOUT);
    }

    /**
     * Creates a transport with an explicit timeout.
     *
     * @param timeout the request timeout
     */
    public HttpWebhookTransport(Duration timeout) {
        this.timeout = timeout;
        this.client = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public WebhookResponse post(String url, Map<String, String> headers, byte[] body) {
        HttpRequest.Builder request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));

        headers.forEach(request::header);

        try {
            HttpResponse<String> response =
                    client.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new WebhookResponse(
                    response.statusCode(), snippet(response.body()));
        } catch (IOException e) {
            // A TRANSPORT FAILURE IS THROWN, NOT RETURNED.
            //
            // The difference between "the bank answered 500" and "the call never arrived"
            // is the difference between a broken endpoint and a broken network, and the
            // delivery record has to be able to say which one it was. A thrown failure
            // carries no status code; a returned one always does.
            throw new WebhookTransportException(
                    "the delivery to " + url + " could not be completed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WebhookTransportException(
                    "the delivery to " + url + " was interrupted", e);
        }
    }

    /**
     * Truncates a response body to the snippet limit.
     *
     * @param body the response body
     * @return the snippet
     */
    static String snippet(String body) {
        if (body == null) {
            return null;
        }
        if (body.length() <= RESPONSE_SNIPPET_LIMIT) {
            return body;
        }
        return body.substring(0, RESPONSE_SNIPPET_LIMIT);
    }

    /**
     * A transport failure — the call never completed.
     *
     * <p>Distinct from a non-2xx response, which is an answer. The delivery record stores a
     * transport failure as an error with no status code, and an answer as a status code with
     * no error.
     */
    public static class WebhookTransportException extends RuntimeException {

        /**
         * Creates the exception.
         *
         * @param message what went wrong
         * @param cause   the underlying failure
         */
        public WebhookTransportException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * The charset the request body is sent in.
     *
     * <p>UTF-8, and it is the same charset the signature is computed over — the signature is
     * over bytes, so the bytes that are signed and the bytes that are sent must be the same
     * bytes, and the charset is part of that.
     */
    public static final java.nio.charset.Charset CHARSET = StandardCharsets.UTF_8;
}
