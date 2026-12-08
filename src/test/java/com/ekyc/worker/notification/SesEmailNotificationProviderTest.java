package com.ekyc.worker.notification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;
import software.amazon.awssdk.services.sesv2.model.SendEmailResponse;
import software.amazon.awssdk.services.sesv2.model.TooManyRequestsException;

/**
 * Proves the real email provider.
 *
 * <p><strong>WHY THE CLIENT IS STUBBED RATHER THAN MOCKED END TO END.</strong> Because
 * the parts of this provider worth testing are the REQUEST it builds and the FAILURE it
 * maps — not the SDK's own HTTP handling, which is AWS's code and is not ours to test.
 * The request is captured and asserted on, because a provider that sent the wrong
 * request would pass any test that only checked the return value.
 */
class SesEmailNotificationProviderTest {

    /**
     * The sender address used in the tests.
     */
    private static final String FROM = "no-reply@bank.bd";

    @Test
    @DisplayName("the request carries the sender, the recipient and the body")
    void theRequestCarriesTheSenderTheRecipientAndTheBody() {
        SesV2Client client = mock(SesV2Client.class);
        when(client.sendEmail(any(SendEmailRequest.class)))
                .thenReturn(SendEmailResponse.builder().messageId("ses-message-1").build());

        SesEmailNotificationProvider provider =
                new SesEmailNotificationProvider(client, FROM, null);
        String messageId = provider.send(NotificationChannel.EMAIL, "a@example.com",
                "আপনার পরিচয় যাচাই চালিয়ে যান।");

        ArgumentCaptor<SendEmailRequest> captor =
                ArgumentCaptor.forClass(SendEmailRequest.class);
        org.mockito.Mockito.verify(client).sendEmail(captor.capture());
        SendEmailRequest request = captor.getValue();

        assertThat(messageId)
                .as("the provider's message id is recorded on the notification row, so a "
                        + "delivery can be reconciled with SES's own records")
                .isEqualTo("ses-message-1");
        assertThat(request.fromEmailAddress()).isEqualTo(FROM);
        assertThat(request.destination().toAddresses()).containsExactly("a@example.com");
        assertThat(request.content().simple().body().text().data())
                .as("the plain-text part is the one that is always there — a mail client "
                        + "that cannot read HTML shows the customer nothing at all")
                .isEqualTo("আপনার পরিচয় যাচাই চালিয়ে যান।");
        assertThat(request.content().simple().body().text().charset())
                .as("without an explicit charset SES assumes US-ASCII, and a Bangla body "
                        + "arrives mangled — unreadable to exactly the people it is for")
                .isEqualTo("UTF-8");
        assertThat(request.content().simple().subject().charset()).isEqualTo("UTF-8");
    }

    @Test
    @DisplayName("the HTML part escapes the body")
    void theHtmlPartEscapesTheBody() {
        assertThat(SesEmailNotificationProvider.escapeHtml("<b>Bold</b> & \"quoted\""))
                .as("the body is rendered into HTML that a mail client displays, and an "
                        + "unescaped body in an HTML part is an injection surface")
                .isEqualTo("&lt;b&gt;Bold&lt;/b&gt; &amp; &quot;quoted&quot;");
        assertThat(SesEmailNotificationProvider.escapeHtml(null)).isEmpty();
    }

    @Test
    @DisplayName("a throttle becomes a THROTTLED failure")
    void aThrottleBecomesAThrottledFailure() {
        SesV2Client client = mock(SesV2Client.class);
        when(client.sendEmail(any(SendEmailRequest.class)))
                .thenThrow(TooManyRequestsException.builder().message("slow down").build());

        SesEmailNotificationProvider provider =
                new SesEmailNotificationProvider(client, FROM, null);

        assertThatThrownBy(() -> provider.send(NotificationChannel.EMAIL, "a@example.com",
                "hello"))
                .isInstanceOf(NotificationDeliveryException.class)
                .satisfies(thrown -> assertThat(
                        ((NotificationDeliveryException) thrown).failure())
                        .isEqualTo(NotificationProviderFailure.THROTTLED));
    }

    @Test
    @DisplayName("the real email provider says it is production-ready")
    void theRealEmailProviderSaysItIsProductionReady() {
        SesV2Client client = mock(SesV2Client.class);
        SesEmailNotificationProvider provider =
                new SesEmailNotificationProvider(client, FROM, null);

        assertThat(provider.productionReady())
                .as("this one actually delivers, which is exactly what the mock does not")
                .isTrue();
        assertThat(provider.providerName())
                .isEqualTo(SesEmailNotificationProvider.NAME);
    }

    @Test
    @DisplayName("the email provider refuses to send on the SMS channel")
    void theEmailProviderRefusesToSendOnTheSmsChannel() {
        SesV2Client client = mock(SesV2Client.class);
        SesEmailNotificationProvider provider =
                new SesEmailNotificationProvider(client, FROM, null);

        assertThatThrownBy(() -> provider.send(NotificationChannel.SMS, "+8801712345678",
                "hello"))
                .as("a provider that cannot handle a channel refuses it explicitly, "
                        + "rather than the caller having to know which methods exist")
                .isInstanceOf(NotificationDeliveryException.class)
                .satisfies(thrown -> assertThat(
                        ((NotificationDeliveryException) thrown).failure())
                        .isEqualTo(NotificationProviderFailure.CONFIGURATION));
    }

    @Test
    @DisplayName("the reply-to address is only set when there is one")
    void theReplyToAddressIsOnlySetWhenThereIsOne() {
        SesV2Client client = mock(SesV2Client.class);
        when(client.sendEmail(any(SendEmailRequest.class)))
                .thenReturn(SendEmailResponse.builder().messageId("m").build());

        SesEmailNotificationProvider withReplyTo =
                new SesEmailNotificationProvider(client, FROM, "support@bank.bd");
        withReplyTo.send(NotificationChannel.EMAIL, "a@example.com", "hello");

        ArgumentCaptor<SendEmailRequest> captor =
                ArgumentCaptor.forClass(SendEmailRequest.class);
        org.mockito.Mockito.verify(client).sendEmail(captor.capture());
        assertThat(captor.getValue().replyToAddresses())
                .containsExactly("support@bank.bd");

        SesV2Client second = mock(SesV2Client.class);
        when(second.sendEmail(any(SendEmailRequest.class)))
                .thenReturn(SendEmailResponse.builder().messageId("m").build());
        new SesEmailNotificationProvider(second, FROM, null)
                .send(NotificationChannel.EMAIL, "a@example.com", "hello");

        ArgumentCaptor<SendEmailRequest> secondCaptor =
                ArgumentCaptor.forClass(SendEmailRequest.class);
        org.mockito.Mockito.verify(second).sendEmail(secondCaptor.capture());
        assertThat(secondCaptor.getValue().replyToAddresses())
                .as("an unset reply-to must not be sent as an empty list")
                .isEmpty();
    }
}
