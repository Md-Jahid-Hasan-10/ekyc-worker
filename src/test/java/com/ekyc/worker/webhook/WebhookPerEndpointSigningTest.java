package com.ekyc.worker.webhook;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The D110 control for F-5's signing half.
 *
 * <p><strong>WHAT THIS TEST IS FOR.</strong> Before the fix, the platform signed every
 * tenant's delivery with ONE platform-wide secret — the configured default, which is a
 * literal in the source repository. The bank verifies a delivery with the secret it was
 * handed when it created its endpoint, so every delivery was rejected by every bank that
 * actually verifies, while the platform's own log said "delivered".
 *
 * <p><strong>WHY THE CONTROL GOES THROUGH THE DISPATCHER AND NOT THE SIGNER.</strong> This
 * is the part that matters, and it was got wrong the first time. A test that signs with the
 * signer and verifies with the receiver passes in BOTH worlds — before the fix and after
 * it — because the signer's per-endpoint method exists either way. **That version was
 * measured: with the dispatcher reverted to platform-wide signing, it stayed GREEN.** It
 * was a check that could not tell the two mechanisms apart, which is the D177 shape.
 *
 * <p>So the control drives the <strong>dispatcher</strong> — the component that actually
 * decides WHICH secret to sign with — and inspects the bytes and headers the dispatcher
 * produced. Reverting the dispatcher to the platform-wide secret makes this test RED, and
 * for the right reason: the bank rejects the delivery.
 *
 * <p><strong>THE RECEIVER HERE IS THE BANK.</strong> It holds the TENANT'S secret — the one
 * the API hands over once, at endpoint creation — and verifies with it. The platform-wide
 * path cannot produce a signature that satisfies it.
 */
class WebhookPerEndpointSigningTest {

    /**
     * The secret the API hands the bank once, when it creates the endpoint.
     *
     * <p>Deliberately NOT the platform's development default. With it the platform-wide
     * path would verify, and the two paths would look the same.
     */
    private static final String TENANTS_SECRET = "a3F9xK2mQp7LvB1nR8tY4wZ6dH0gJ5sC";

    /**
     * Another tenant's secret, for the cross-tenant case.
     */
    private static final String OTHER_TENANTS_SECRET = "zR4vN8yH1mK6pQ3sT9wB2dF7gX0jL5cE";

    /**
     * The platform's shared fallback secret — the one that was in use before the fix.
     */
    private static final String PLATFORM_SECRET = WebhookProperties.DEVELOPMENT_SECRET;

    /**
     * The bytes a delivery carries.
     */
    private static final byte[] BODY =
            "{\"eventType\":\"case.decided\",\"verdict\":\"APPROVED\"}"
                    .getBytes(StandardCharsets.UTF_8);

    /**
     * A fixed moment, so the timestamps in the assertions are predictable.
     */
    private static final Instant NOW = Instant.parse("2026-12-09T00:00:00Z");

    /**
     * The bank, holding the tenant's own secret.
     */
    private final SampleWebhookReceiver bank = new SampleWebhookReceiver(TENANTS_SECRET);

    @Test
    @DisplayName("THE CONTROL: the dispatcher signs with the TENANT's secret, and the bank accepts it")
    void theBankAcceptsADeliveryTheDispatcherMade() {
        CapturingTransport transport = new CapturingTransport();

        makeDelivery(transport, TENANTS_SECRET);

        assertThat(transport.body)
                .as("the bytes the dispatcher sent must be the bytes it signed")
                .isEqualTo(BODY);

        assertThat(bank.accepts(transport.body,
                transport.headers.get(WebhookSigner.SIGNATURE_HEADER),
                transport.headers.get(WebhookSigner.TIMESTAMP_HEADER),
                NOW))
                .as("the bank verifies with the secret it was handed when it created the "
                        + "endpoint. The dispatcher's platform-wide signature cannot satisfy "
                        + "this — which is exactly why every delivery failed before the fix.")
                .isTrue();
    }

    @Test
    @DisplayName("THE OTHER DIRECTION: the platform-wide signature is what the bank REJECTS")
    void thePlatformWideSecretIsRejectedByTheBank() {
        CapturingTransport transport = new CapturingTransport();

        makeDelivery(transport, PLATFORM_SECRET);

        assertThat(bank.accepts(transport.body,
                transport.headers.get(WebhookSigner.SIGNATURE_HEADER),
                transport.headers.get(WebhookSigner.TIMESTAMP_HEADER),
                NOW))
                .as("this is the pre-fix behaviour, asserted so that the fix's effect is "
                        + "visible: the platform-wide signature is what the bank rejects")
                .isFalse();
    }

    @Test
    @DisplayName("TWO TENANTS' DELIVERIES CARRY DIFFERENT SIGNATURES")
    void twoTenantsGetDifferentSignatures() {
        CapturingTransport first = new CapturingTransport();
        CapturingTransport second = new CapturingTransport();

        makeDelivery(first, TENANTS_SECRET);
        makeDelivery(second, OTHER_TENANTS_SECRET);

        assertThat(first.headers.get(WebhookSigner.SIGNATURE_HEADER))
                .as("two tenants' deliveries must not carry the same signature, or one "
                        + "tenant could forge another's")
                .isNotEqualTo(second.headers.get(WebhookSigner.SIGNATURE_HEADER));

        assertThat(new SampleWebhookReceiver(OTHER_TENANTS_SECRET).accepts(
                second.body,
                second.headers.get(WebhookSigner.SIGNATURE_HEADER),
                second.headers.get(WebhookSigner.TIMESTAMP_HEADER),
                NOW))
                .isTrue();

        assertThat(new SampleWebhookReceiver(OTHER_TENANTS_SECRET).accepts(
                first.body,
                first.headers.get(WebhookSigner.SIGNATURE_HEADER),
                first.headers.get(WebhookSigner.TIMESTAMP_HEADER),
                NOW))
                .as("the other tenant's verifier must reject the first tenant's delivery")
                .isFalse();
    }

    @Test
    @DisplayName("A MISSING SECRET IS AN ERROR, NOT A SILENT DOWNGRADE TO THE PLATFORM SECRET")
    void aMissingSecretIsAnError() {
        WebhookSigner signer = new WebhookSigner(PLATFORM_SECRET);

        assertThatThrownBy(() -> signer.signWith(BODY, null, NOW))
                .as("signing with the platform-wide secret when the endpoint's secret is "
                        + "missing would produce a delivery that looks delivered and is "
                        + "rejected by the bank")
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> signer.signWith(BODY, "  ", NOW))
                .as("a blank secret is as useless as a missing one, and must fail the same way")
                .isInstanceOf(IllegalArgumentException.class);
    }

    /**
     * Drives one delivery through the dispatcher and captures what it sent.
     *
     * <p><strong>THE JDBC AND THE TRANSACTION TEMPLATE ARE STUBS, AND THE POINT IS THAT
     * THEY ARE NOT WHAT IS UNDER TEST.</strong> The dispatcher's recording of the attempt
     * is covered by the webhook module's own integration tests; this test is about WHICH
     * SECRET the delivery was signed with, and that decision happens before any of the
     * recording.
     *
     * @param transport the capturing transport
     * @param secret    the secret the endpoint carries
     */
    private void makeDelivery(CapturingTransport transport, String secret) {
        WebhookSigner signer = new WebhookSigner(PLATFORM_SECRET);

        WebhookDispatcher dispatcher = new WebhookDispatcher(
                (JdbcTemplate) null,
                null,
                signer,
                transport,
                (TransactionTemplate) null,
                new RefusingWebhookDeadLetterPublisher(),
                Clock.fixed(NOW, ZoneOffset.UTC));

        WebhookEndpoint endpoint = new WebhookEndpoint(
                UUID.randomUUID(),
                "https://bank.example.test/webhooks",
                secret,
                java.util.Set.of(WebhookEventType.CASE_DECIDED));

        try {
            dispatcher.deliver(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    endpoint,
                    UUID.randomUUID(),
                    WebhookEventType.CASE_DECIDED,
                    BODY,
                    1,
                    "correlation-1");
        } catch (NullPointerException e) {
            // THE DISPATCHER GETS AS FAR AS THE TRANSPORT, AND THEN THE RECORDING FAILS
            // ON THE STUB JDBC.
            //
            // That is EXPECTED and it is not a weakness of the test: the signature and the
            // bytes are produced BEFORE the recording, and the transport has already
            // captured them by the time the stub JDBC is reached. The recording is covered
            // by the webhook module's own integration tests.
            //
            // The exception is swallowed deliberately, and only this one, because the
            // assertion that matters is on what the transport captured.
        }
    }

    /**
     * A transport that records what it was asked to send.
     */
    private static final class CapturingTransport implements WebhookTransport {

        /**
         * The headers the dispatcher produced.
         */
        private final Map<String, String> headers = new LinkedHashMap<>();

        /**
         * The body the dispatcher produced.
         */
        private byte[] body;

        @Override
        public WebhookResponse post(String url, Map<String, String> headers, byte[] body) {
            this.headers.clear();
            this.headers.putAll(headers);
            this.body = body;
            return new WebhookResponse(200, "ok");
        }
    }
}
