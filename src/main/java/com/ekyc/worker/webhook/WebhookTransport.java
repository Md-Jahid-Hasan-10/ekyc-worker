package com.ekyc.worker.webhook;

import java.util.Map;

/**
 * The HTTP call the dispatcher makes to the bank's endpoint.
 *
 * <p><strong>WHY THE TRANSPORT IS A PORT.</strong> The dispatcher's job is the parts that are
 * hard to get right — signing the raw bytes, recording the attempt, scheduling the retry,
 * keeping the delivery idempotent on the event id. The HTTP call itself is not one of those
 * parts, and it is the part that needs to be REPLACEABLE, because a test that has to bind a
 * socket to prove a retry was scheduled is a test that fails for reasons that have nothing to
 * do with the retry.
 *
 * <p>So the dispatcher talks to this port, the production implementation makes a real HTTP
 * POST, and a test supplies a stub that returns the status codes it needs.
 */
public interface WebhookTransport {

    /**
     * Posts a delivery to the bank's endpoint.
     *
     * <p>The implementation must NOT throw for a non-2xx response — a refusal is an ANSWER,
     * and the difference between "the bank answered 500" and "the call never arrived" is the
     * difference between a broken endpoint and a broken network. Both are failures, and the
     * delivery record says which one it was.
     *
     * <p>It may throw for a transport failure — a connection refused, a timeout. The
     * dispatcher catches that and records it as an attempt with no status code.
     *
     * @param url     the endpoint to post to
     * @param headers the headers, including the signature, the timestamp and the event id
     * @param body    the raw bytes, exactly as signed
     * @return what the endpoint answered
     */
    WebhookResponse post(String url, Map<String, String> headers, byte[] body);

    /**
     * What the bank's endpoint answered.
     *
     * @param statusCode the HTTP status code
     * @param body       the response body, possibly truncated to a snippet
     */
    record WebhookResponse(int statusCode, String body) {

        /**
         * Whether the bank accepted the delivery.
         *
         * <p>A 2xx is an acceptance. Everything else — including a 3xx the platform did not
         * follow and a 5xx — is a failure, and a failure that is retried on the schedule.
         *
         * @return {@code true} for a 2xx
         */
        public boolean isSuccess() {
            return statusCode >= 200 && statusCode < 300;
        }
    }
}
