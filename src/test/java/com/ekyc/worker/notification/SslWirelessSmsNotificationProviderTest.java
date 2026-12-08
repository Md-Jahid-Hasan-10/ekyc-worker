package com.ekyc.worker.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves the real SMS provider against a real HTTP server.
 *
 * <p><strong>WHY A REAL SERVER AND NOT A MOCKED HttpClient.</strong> Because the parts of
 * this provider most worth testing are the parts a mocked client would hide: the request
 * that actually goes on the wire, and the reading of the response that actually comes
 * back. The JDK's own {@code com.sun.net.httpserver.HttpServer} gives both with no new
 * dependency, and it binds to loopback on an ephemeral port, so the test does not need a
 * network or a fixed port.
 *
 * <p><strong>AND WHY THE REQUEST IS INSPECTED RATHER THAN JUST THE OUTCOME.</strong>
 * Because the request shape is part of the provider's contract with the gateway — the
 * field names, the client-supplied message id, the number's form. A test that only
 * checked "it returned a message id" would pass against a provider that sends the wrong
 * body.
 */
class SslWirelessSmsNotificationProviderTest {

    /**
     * The JSON mapper.
     */
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * The server.
     */
    private HttpServer server;

    /**
     * The endpoint the provider sends to.
     */
    private String endpoint;

    /**
     * The bodies the server received.
     */
    private final List<JsonNode> received = new CopyOnWriteArrayList<>();

    /**
     * The status the server answers with.
     */
    private volatile int responseStatus = 200;

    /**
     * The body the server answers with.
     */
    private volatile String responseBody = "{\"status\":\"success\",\"status_code\":200}";

    /**
     * Starts the server.
     *
     * @throws IOException when the server cannot bind
     */
    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/send-sms", this::handle);
        server.start();
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/send-sms";
    }

    /**
     * Stops the server.
     */
    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    /**
     * Answers one request.
     *
     * @param exchange the exchange
     * @throws IOException when the exchange cannot be read or written
     */
    private void handle(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            received.add(objectMapper.readTree(new String(in.readAllBytes(),
                    StandardCharsets.UTF_8)));
        }
        byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(responseStatus, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    /**
     * Builds a provider pointed at the test server.
     *
     * @param apiToken the API token
     * @return the provider
     */
    private SslWirelessSmsNotificationProvider provider(String apiToken) {
        return new SslWirelessSmsNotificationProvider(endpoint, apiToken, "EKYCBANK",
                "880", Duration.ofSeconds(5), objectMapper);
    }

    @Test
    @DisplayName("the request carries the token, the sender id, the number and the body")
    void theRequestCarriesTheTokenTheSenderIdTheNumberAndTheBody() throws Exception {
        String messageId = provider("secret-token").send(
                NotificationChannel.SMS, "+8801712345678", "hello");

        assertThat(received).hasSize(1);
        JsonNode request = received.get(0);

        assertThat(request.path("api_token").asText())
                .as("the gateway reads the token from the body, not from a header")
                .isEqualTo("secret-token");
        assertThat(request.path("sid").asText())
                .as("the registered sender id")
                .isEqualTo("EKYCBANK");
        assertThat(request.path("msisdn").asText())
                .as("the gateway wants the number without a plus")
                .isEqualTo("8801712345678");
        assertThat(request.path("sms").asText()).isEqualTo("hello");
        assertThat(request.path("csms_id").asText())
                .as("the gateway REQUIRES this field — it answers 4022 without it — and "
                        + "it is the message id that gets recorded")
                .isNotBlank()
                .isEqualTo(messageId);
    }

    @Test
    @DisplayName("a local number is given the country code")
    void aLocalNumberIsGivenTheCountryCode() {
        SslWirelessSmsNotificationProvider provider = provider("secret-token");

        assertThat(provider.normaliseForGateway("01712345678"))
                .as("the platform stores E.164 and the gateway wants 8801XXXXXXXXX")
                .isEqualTo("8801712345678");
        assertThat(provider.normaliseForGateway("+8801712345678"))
                .isEqualTo("8801712345678");
        assertThat(provider.normaliseForGateway("008801712345678"))
                .isEqualTo("8801712345678");
    }

    @Test
    @DisplayName("a successful send returns the message id")
    void aSuccessfulSendReturnsTheMessageId() {
        String messageId = provider("secret-token").send(
                NotificationChannel.SMS, "+8801712345678", "hello");

        assertThat(messageId)
                .as("the id is recorded on the notification row, so a delivery can be "
                        + "reconciled with the gateway's own records")
                .isNotBlank();
    }

    @Test
    @DisplayName("a gateway refusal is a FAILED send, even with HTTP 200")
    void aGatewayRefusalIsAFailedSendEvenWithHttp200() {
        // THE CASE THAT MATTERS MOST FOR THIS PROVIDER.
        //
        // The gateway answers HTTP 200 for a REFUSED message. A transport that treated
        // 200 as success would record a refused message as SENT — a receipt for a
        // message that was never delivered, produced for a bank that has to believe it.
        responseStatus = 200;
        responseBody = "{\"status\":\"FAILED\",\"status_code\":4001,"
                + "\"error_message\":\"Unauthorized\"}";

        assertThatThrownBy(() -> provider("wrong-token").send(
                NotificationChannel.SMS, "+8801712345678", "hello"))
                .as("the message was refused, so the row must say FAILED")
                .isInstanceOf(NotificationDeliveryException.class)
                .satisfies(thrown -> assertThat(
                        ((NotificationDeliveryException) thrown).failure())
                        .as("an unauthorized token is a configuration problem — no retry "
                                + "will fix it")
                        .isEqualTo(NotificationProviderFailure.CONFIGURATION));
    }

    @Test
    @DisplayName("a missing required field is our bug, not the recipient's")
    void aMissingRequiredFieldIsOurBugNotTheRecipients() {
        responseBody = "{\"status\":\"FAILED\",\"status_code\":4022,"
                + "\"error_message\":\"The csms id field is required.\"}";

        assertThatThrownBy(() -> provider("secret-token").send(
                NotificationChannel.SMS, "+8801712345678", "hello"))
                .isInstanceOf(NotificationDeliveryException.class)
                .satisfies(thrown -> assertThat(
                        ((NotificationDeliveryException) thrown).failure())
                        .as("a missing field is a bug in this code, and retrying it "
                                + "sends the same broken request forever")
                        .isEqualTo(NotificationProviderFailure.MALFORMED_RESPONSE));
    }

    @Test
    @DisplayName("an invalid number is an invalid recipient")
    void anInvalidNumberIsAnInvalidRecipient() {
        responseBody = "{\"status\":\"FAILED\",\"status_code\":4023,"
                + "\"error_message\":\"Invalid MSISDN\"}";

        assertThatThrownBy(() -> provider("secret-token").send(
                NotificationChannel.SMS, "not-a-number", "hello"))
                .isInstanceOf(NotificationDeliveryException.class)
                .satisfies(thrown -> assertThat(
                        ((NotificationDeliveryException) thrown).failure())
                        .isEqualTo(NotificationProviderFailure.INVALID_RECIPIENT));
    }

    @Test
    @DisplayName("a body that does not fit one segment is REFUSED before the call")
    void aBodyThatDoesNotFitOneSegmentIsRefusedBeforeTheCall() {
        // THE REQUIREMENT THIS TASK EXISTS FOR.
        //
        // "Verify the message length fits a single SMS segment — the resume URL plus
        // the Bangla text must fit, or the link gets truncated and the customer cannot
        // resume."
        //
        // The refusal happens BEFORE the request, so the gateway is never asked to
        // send a message that would arrive truncated.
        String tooLong = "আ".repeat(71);

        assertThatThrownBy(() -> provider("secret-token").send(
                NotificationChannel.SMS, "+8801712345678", tooLong))
                .as("a two-segment message is twice the cost and can be truncated on the "
                        + "handset, and the resume link IS the credential")
                .isInstanceOf(NotificationDeliveryException.class)
                .satisfies(thrown -> assertThat(
                        ((NotificationDeliveryException) thrown).failure())
                        .isEqualTo(NotificationProviderFailure.INVALID_RECIPIENT));

        assertThat(received)
                .as("the gateway was never called — a truncated link must not even be "
                        + "attempted")
                .isEmpty();
    }

    @Test
    @DisplayName("a body that fits one segment IS sent")
    void aBodyThatFitsOneSegmentIsSent() {
        String fits = "আ".repeat(70);

        String messageId = provider("secret-token").send(
                NotificationChannel.SMS, "+8801712345678", fits);

        assertThat(messageId).isNotBlank();
        assertThat(received).hasSize(1);
    }

    @Test
    @DisplayName("the SMS provider refuses to send on the EMAIL channel")
    void theSmsProviderRefusesToSendOnTheEmailChannel() {
        assertThatThrownBy(() -> provider("secret-token").send(
                NotificationChannel.EMAIL, "a@example.com", "hello"))
                .as("a provider that cannot handle a channel refuses it explicitly, "
                        + "rather than the caller having to know which methods exist")
                .isInstanceOf(NotificationDeliveryException.class)
                .satisfies(thrown -> assertThat(
                        ((NotificationDeliveryException) thrown).failure())
                        .isEqualTo(NotificationProviderFailure.CONFIGURATION));

        assertThat(received).isEmpty();
    }

    @Test
    @DisplayName("the real SMS provider says it is production-ready")
    void theRealSmsProviderSaysItIsProductionReady() {
        assertThat(provider("secret-token").productionReady())
                .as("this one actually delivers, which is exactly what the mock does not")
                .isTrue();
        assertThat(provider("secret-token").providerName())
                .isEqualTo(SslWirelessSmsNotificationProvider.NAME);
    }

    @Test
    @DisplayName("the token is never in the recorded message id")
    void theTokenIsNeverInTheRecordedMessageId() {
        String messageId = provider("secret-token").send(
                NotificationChannel.SMS, "+8801712345678", "hello");

        assertThat(messageId)
                .as("the message id is recorded on a notification row that operators "
                        + "read, so it must not carry the credential")
                .doesNotContain("secret-token");
    }

    @Test
    @DisplayName("the gateway codes map to the right failure kinds")
    void theGatewayCodesMapToTheRightFailureKinds() {
        List<String> codes = new ArrayList<>();
        codes.add(null);

        assertThat(SslWirelessSmsNotificationProvider.failureForGatewayCode(
                "4001", "Unauthorized"))
                .isEqualTo(NotificationProviderFailure.CONFIGURATION);
        assertThat(SslWirelessSmsNotificationProvider.failureForGatewayCode(
                "4022", "The csms id field is required."))
                .isEqualTo(NotificationProviderFailure.MALFORMED_RESPONSE);
        assertThat(SslWirelessSmsNotificationProvider.failureForGatewayCode(
                "4023", "Invalid MSISDN"))
                .isEqualTo(NotificationProviderFailure.INVALID_RECIPIENT);
        assertThat(SslWirelessSmsNotificationProvider.failureForGatewayCode(
                "9999", ""))
                .as("a refusal we cannot name is a refusal of the MESSAGE, because a "
                        + "refusal misread as a throttle retries forever")
                .isEqualTo(NotificationProviderFailure.INVALID_RECIPIENT);
    }
}
