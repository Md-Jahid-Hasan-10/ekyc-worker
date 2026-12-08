package com.ekyc.worker.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

/**
 * The REAL SMS provider — SSL Wireless, API v3.
 *
 * <p><strong>WHY SSL WIRELESS AND WHY IT IS SWAPPABLE ANYWAY.</strong> Because the SMS
 * gateway contract is BUSINESS-OWNED and may be late — MASTER.md open item #5, and the
 * one long-lead item that touches this task. The task says: "if the SMS provider is not
 * yet contracted, implement the provider behind the interface with a stub, keep the mock
 * working, and document clearly that WITHOUT SMS the OTP is the only resume path".
 *
 * <p>So this class exists, it is wired by configuration, and it is NOT the only thing
 * that can be wired there. Nothing outside this package knows which gateway is behind
 * the {@link NotificationProvider} interface, which is exactly the property the task
 * asks for: "the provider is chosen by configuration — swapping from the mock to the
 * real provider is a config change, not a code change".
 *
 * <p>SSL Wireless is the default because it is the largest BD-NATIVE A2P aggregator, its
 * contract is publicly documented, and it supports the BTRC-masked alphanumeric sender
 * IDs that Bangladesh requires. The alternatives are ZENOR BD (smaller; its own
 * documentation contradicts itself about whether the API key goes in a header or in the
 * body) and international gateways (which do not carry BD sender registration).
 *
 * <p><strong>WHY THE API TOKEN IS A CONSTRUCTOR ARGUMENT AND NEVER A CONSTANT.</strong>
 * Because the task says the credentials come from the environment, "NEVER from the
 * repo", and because a secret in a source file is a secret in every build artefact and
 * every clone of the repository. The token arrives through configuration and is never
 * written to a log line, a notification row, or an error message.
 *
 * <p><strong>WHY THE BODY IS CHECKED FOR SEGMENT LENGTH BEFORE IT IS SENT.</strong>
 * Because the task says "the SMS carries the RESUME LINK. Verify the message length
 * fits a single SMS segment — the resume URL plus the Bangla text must fit, or the link
 * gets truncated and the customer cannot resume."
 *
 * <p>And this is where the arithmetic bites. The Bangla resume-link body is UCS-2, so
 * its limit is 70 characters, and a full-length resume URL is around 67 of them — so a
 * full-length link does NOT fit in one segment. The check is therefore not a formality;
 * it is the check that catches the deployment before a customer gets a truncated link
 * they cannot use. See {@link SmsSegment}.
 *
 * <p><strong>WHY A TOO-LONG MESSAGE IS A FAILURE RATHER THAN A SEND ANYWAY.</strong>
 * Because a two-segment message is not a smaller version of the same message — it is
 * twice the cost, and on a handset that shows one segment it is a message whose link is
 * cut off in the middle. Sending it and recording SENT would put a receipt for an
 * undeliverable link into the bank's log. The failure is recorded, and the operator
 * sees why.
 */
public class SslWirelessSmsNotificationProvider implements NotificationProvider {

    /**
     * The provider name, as recorded on every row it produced.
     */
    public static final String NAME = "sslwireless-sms";

    /**
     * The model version recorded on every row.
     *
     * <p>A transport has no model, so this records the API version the worker speaks —
     * which is the thing that determines the wire format.
     */
    public static final String MODEL_VERSION = "sslwireless-api-v3";

    /**
     * The default endpoint.
     */
    public static final String DEFAULT_ENDPOINT =
            "https://smsplus.sslwireless.com/api/v3/send-sms";

    /**
     * The default request timeout.
     *
     * <p>Short, because the gateway is a third-party system and a slow one must not
     * hold a worker thread. Long enough that a busy-but-working gateway is not failed
     * spuriously.
     */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    /**
     * The HTTP client.
     */
    private final HttpClient client;

    /**
     * The endpoint the request goes to.
     */
    private final String endpoint;

    /**
     * The API token.
     *
     * <p>Never logged, never recorded, never in an error message.
     */
    private final String apiToken;

    /**
     * The registered sender ID.
     */
    private final String senderId;

    /**
     * The request timeout.
     */
    private final Duration timeout;

    /**
     * The JSON mapper.
     */
    private final ObjectMapper objectMapper;

    /**
     * The country code a local number is given, without a plus.
     */
    private final String countryCode;

    /**
     * Creates a provider.
     *
     * @param endpoint     the endpoint
     * @param apiToken     the API token
     * @param senderId     the registered sender ID
     * @param countryCode  the country code for local numbers, without a plus
     * @param timeout      the request timeout
     * @param objectMapper the JSON mapper
     */
    public SslWirelessSmsNotificationProvider(String endpoint,
                                               String apiToken,
                                               String senderId,
                                               String countryCode,
                                               Duration timeout,
                                               ObjectMapper objectMapper) {
        this.endpoint = endpoint;
        this.apiToken = apiToken;
        this.senderId = senderId;
        this.countryCode = countryCode;
        this.timeout = timeout;
        this.objectMapper = objectMapper;
        this.client = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public String providerName() {
        return NAME;
    }

    @Override
    public String modelVersion() {
        return MODEL_VERSION;
    }

    @Override
    public boolean productionReady() {
        return true;
    }

    @Override
    public String send(NotificationChannel channel, String recipient, String body) {
        if (channel != NotificationChannel.SMS) {
            throw new NotificationDeliveryException(
                    "the SSL Wireless provider is configured for the SMS channel and "
                            + "cannot send on " + channel,
                    NotificationProviderFailure.CONFIGURATION);
        }

        // THE SEGMENT CHECK, BEFORE THE CALL.
        //
        // This is the task's requirement, and it is checked against the REAL rendered
        // body rather than an estimate.
        int segments = SmsSegment.segmentCount(body);
        if (segments > 1) {
            throw new NotificationDeliveryException(
                    "the SMS body is " + segments + " segments, not one. A message that "
                            + "spills into a second segment can be truncated on the "
                            + "handset, and the resume link is the credential — a "
                            + "truncated link is a link the customer cannot use. Use a "
                            + "short link for the resume path.",
                    NotificationProviderFailure.INVALID_RECIPIENT);
        }

        String clientMessageId = clientMessageId();

        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("api_token", apiToken);
        payload.put("sid", senderId);
        payload.put("msisdn", normaliseForGateway(recipient));
        payload.put("sms", body);
        // THE GATEWAY REQUIRES THIS FIELD.
        //
        // The live API answers 4022 "The csms id field is required." without it, so it
        // is not optional here. It is ALSO the message id we record, and it is
        // client-supplied — which is what makes it useful: it is the id the customer
        // can quote, and the id that can be reconciled with the gateway's own records.
        payload.put("csms_id", clientMessageId);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        payload.toString(), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            // THE CALL NEVER COMPLETED. That is a transport failure, and it is worth
            // retrying — unlike a refusal, which is an answer.
            throw new NotificationDeliveryException(
                    "the SSL Wireless gateway could not be reached: " + e.getMessage(),
                    NotificationProviderFailure.TRANSIENT, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NotificationDeliveryException(
                    "the send to the SSL Wireless gateway was interrupted",
                    NotificationProviderFailure.TRANSIENT, e);
        }

        return readResponse(response, clientMessageId);
    }

    /**
     * Reads the gateway's answer.
     *
     * <p><strong>WHY THE SUCCESS TEST IS ON {@code status_code} AND NOT ON THE HTTP
     * STATUS.</strong> Because the gateway answers HTTP 200 for a REFUSED message. A
     * gateway that answers 200 with a body saying {@code "status":"FAILED"} is the
     * normal shape of this API, and a transport that treats 200 as success would record
     * a refused message as SENT — which is a receipt for a message that was never
     * delivered, produced for a bank that has to believe it.
     *
     * @param response        the response
     * @param clientMessageId the client-supplied message id
     * @return the message id to record
     */
    private String readResponse(HttpResponse<String> response, String clientMessageId) {
        String responseBody = response.body();
        JsonNode root = null;
        try {
            root = objectMapper.readTree(responseBody == null ? "" : responseBody);
        } catch (IOException e) {
            // A BODY WE CANNOT PARSE. If the HTTP status says it failed, that is still
            // an answer; if it says it succeeded, then a body we cannot read is a
            // response shape we do not understand, and it is not a success.
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                throw new NotificationDeliveryException(
                        "the SSL Wireless gateway returned a response that could not be "
                                + "read as JSON, so the outcome is unknown. It was not "
                                + "recorded as sent, because a message whose delivery "
                                + "cannot be confirmed must not be recorded as delivered.",
                        NotificationProviderFailure.MALFORMED_RESPONSE, e);
            }
            throw new NotificationDeliveryException(
                    "the SSL Wireless gateway refused the message with HTTP "
                            + response.statusCode(),
                    failureForStatus(response.statusCode()), e);
        }

        if (root == null || !root.has("status_code")) {
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                throw new NotificationDeliveryException(
                        "the SSL Wireless gateway returned a response without a "
                                + "status_code, so the outcome is unknown",
                        NotificationProviderFailure.MALFORMED_RESPONSE);
            }
            throw new NotificationDeliveryException(
                    "the SSL Wireless gateway refused the message with HTTP "
                            + response.statusCode(),
                    failureForStatus(response.statusCode()));
        }

        int statusCode = root.path("status_code").asInt(-1);
        if (statusCode == 200) {
            return clientMessageId;
        }

        // THE GATEWAY SAID NO.
        //
        // The error code and message come from the body, and the code is what tells us
        // WHICH failure this is. The documented codes are 4022 (a required field is
        // missing) and 4001 (unauthorized), and the codes are what separate "our
        // request was wrong" from "our credentials are wrong" from "this number
        // cannot be delivered".
        String gatewayCode = String.valueOf(statusCode);
        String gatewayMessage = root.path("error_message").asText("");

        throw new NotificationDeliveryException(
                "the SSL Wireless gateway refused the message (code " + gatewayCode + ")"
                        + (gatewayMessage.isBlank() ? "" : ": " + gatewayMessage),
                failureForGatewayCode(gatewayCode, gatewayMessage));
    }

    /**
     * The failure kind for a gateway error code.
     *
     * <p><strong>WHY THE CODE IS EXAMINED RATHER THAN EVERY FAILURE BEING
     * TRANSIENT.</strong> Because the codes mean different things and the difference
     * is what an operator acts on. An unauthorized token is a configuration problem
     * that no retry will fix. A missing field is a bug in this code, and retrying it
     * sends the same broken request forever. Anything the gateway rejects for a reason
     * it does not name — most often an undeliverable number — is a recipient problem.
     *
     * @param gatewayCode    the gateway's error code
     * @param gatewayMessage the gateway's error message
     * @return the kind
     */
    static NotificationProviderFailure failureForGatewayCode(String gatewayCode,
                                                             String gatewayMessage) {
        if ("4001".equals(gatewayCode)) {
            return NotificationProviderFailure.CONFIGURATION;
        }
        if ("4022".equals(gatewayCode)) {
            // A required field was missing. That is OUR bug, and it will recur on
            // every retry.
            return NotificationProviderFailure.MALFORMED_RESPONSE;
        }
        String message = gatewayMessage == null ? "" : gatewayMessage.toLowerCase();
        if (message.contains("msisdn") || message.contains("mobile number")
                || message.contains("invalid number") || message.contains("not valid")) {
            return NotificationProviderFailure.INVALID_RECIPIENT;
        }
        if (message.contains("balance") || message.contains("credit")) {
            return NotificationProviderFailure.QUOTA_EXCEEDED;
        }
        if (message.contains("too many") || message.contains("rate")
                || message.contains("throttl")) {
            return NotificationProviderFailure.THROTTLED;
        }
        // A REFUSAL WE CANNOT NAME.
        //
        // The gateway is answering with "no" and not saying why. The safe reading is
        // that the MESSAGE was refused rather than that the PLATFORM was busy,
        // because a refusal misread as a throttle retries forever and a throttle
        // misread as a refusal costs the customer one message.
        return NotificationProviderFailure.INVALID_RECIPIENT;
    }

    /**
     * The failure kind for an HTTP status.
     *
     * @param statusCode the HTTP status
     * @return the kind
     */
    private static NotificationProviderFailure failureForStatus(int statusCode) {
        if (statusCode == 429) {
            return NotificationProviderFailure.THROTTLED;
        }
        if (statusCode == 401 || statusCode == 403) {
            return NotificationProviderFailure.CONFIGURATION;
        }
        if (statusCode >= 500) {
            return NotificationProviderFailure.TRANSIENT;
        }
        if (statusCode >= 200 && statusCode < 300) {
            return NotificationProviderFailure.MALFORMED_RESPONSE;
        }
        return NotificationProviderFailure.INVALID_RECIPIENT;
    }

    /**
     * The client-supplied message id.
     *
     * @return the id
     */
    private static String clientMessageId() {
        return "ekyc-" + UUID.randomUUID();
    }

    /**
     * Puts the number into the form the gateway expects.
     *
     * <p><strong>WHY THE NORMALISATION IS HERE AND NOT IN THE SERVICE.</strong> Because
     * the form of a number is the TRANSPORT's business. The gateway documents its
     * destination as {@code 01XXXXXXXXX} or {@code 8801XXXXXXXXX}, and the platform
     * stores E.164. This is the last point before the wire, so it is where the two
     * meet.
     *
     * <p><strong>AND WHY THE NATIONAL TRUNK PREFIX IS STRIPPED.</strong> Because a number
     * written in the national form carries a leading {@code 0} — the trunk prefix that
     * says "this is a local number" — and that digit is NOT part of the international
     * number. {@code 01712345678} is {@code +880 1712345678}: the country code is 880,
     * the national significant number is 1712345678, and the leading zero is a dialling
     * artefact.
     *
     * <p><strong>AND WHY THE COUNTRY CODE IS NOT HARDCODED.</strong> Because the
     * national trunk prefix is a property of the country's numbering plan, and a
     * deployment that serves customers in more than one country configures both rather
     * than having Bangladesh baked into the transport.
     *
     * @param recipient the recipient, as the module holds it
     * @return the number in the gateway's form
     */
    String normaliseForGateway(String recipient) {
        if (recipient == null) {
            return "";
        }
        String trimmed = recipient.trim();
        if (trimmed.startsWith("+")) {
            return trimmed.substring(1);
        }
        if (trimmed.startsWith("00")) {
            return trimmed.substring(2);
        }

        // THE NATIONAL TRUNK PREFIX IS DROPPED BEFORE THE COUNTRY CODE IS ADDED.
        //
        // A number written in the national form carries a leading "0" — the trunk
        // prefix that says "this is a local number" — and that digit is NOT part of
        // the international number. 01712345678 is +880 1712345678: the country code
        // is 880, the national significant number is 1712345678, and the leading zero
        // is a dialling artefact.
        //
        // Getting this wrong produces 88001712345678 — thirteen digits, one too many
        // — and the gateway rejects it as an invalid number. That failure would be
        // indistinguishable from a customer's number genuinely being wrong, which is
        // the worst kind: it looks like the customer's fault and it is ours.
        String national = trimmed.startsWith("0") && trimmed.length() > 1
                ? trimmed.substring(1)
                : trimmed;

        return countryCode + national;
    }
}
