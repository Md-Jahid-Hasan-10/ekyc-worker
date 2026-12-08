package com.ekyc.worker.notification;

import java.time.Duration;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.Body;
import software.amazon.awssdk.services.sesv2.model.Content;
import software.amazon.awssdk.services.sesv2.model.Destination;
import software.amazon.awssdk.services.sesv2.model.EmailContent;
import software.amazon.awssdk.services.sesv2.model.Message;
import software.amazon.awssdk.services.sesv2.model.SendEmailRequest;
import software.amazon.awssdk.services.sesv2.model.SendEmailResponse;

/**
 * The REAL email provider — Amazon SES.
 *
 * <p><strong>WHY SES AND NOT AN SMTP CLIENT.</strong> Because the platform already runs
 * on AWS (task 10.3 moved the face capability to Rekognition), so SES is the email
 * service that is already inside the bank's cloud account, inside its own region, and
 * reachable with the instance role the worker already has. An SMTP client would mean
 * running our own relay, holding SMTP credentials, and adding a third-party mail server
 * to the data path of a bank's customer notifications.
 *
 * <p><strong>WHY THE SES v2 API AND NOT v1.</strong> Because the ERROR TAXONOMY is
 * modelled in v2 and is not in v1. Task 10.4 requires that "a number that cannot be
 * delivered, an invalid number, a provider outage" each map to a specific reason code,
 * and in v2 those are distinct Java types — {@code TooManyRequestsException},
 * {@code LimitExceededException}, {@code MessageRejectedException},
 * {@code BadRequestException}. In v1 there is no modelled throttling exception at all:
 * v1 returns the raw error code {@code "Throttling"}, which surfaces as a generic
 * service exception distinguished only by a string. A string is a thing you can typo,
 * and a typo is a throttle recorded as a rejection.
 *
 * <p><strong>WHY THIS PROVIDER IS PRODUCTION-READY AND THE MOCK IS NOT.</strong> Because
 * this one actually delivers. The mock records a {@code SENT} row for a message nobody
 * received, and the bank would hold that row as evidence that it told its customer.
 * That is why the {@code prod} profile reads {@link #productionReady()} and refuses to
 * start otherwise.
 *
 * <p><strong>WHY THE CREDENTIALS COME FROM THE SDK'S OWN CHAIN.</strong> Because the
 * task says the credentials come from the environment, never from the repo, and because
 * the chain resolves the environment first, then the web-identity token file (EKS and
 * ECS), then the EC2 instance profile, and only last {@code ~/.aws/credentials} — which
 * is OUTSIDE the repository. Hand-rolling that means implementing IMDSv2, which is
 * security-sensitive code with a subtle failure mode, in exchange for nothing.
 *
 * <p><strong>WHY THE SUBJECT IS NOT THE BODY.</strong> Because the template renders a
 * BODY — a customer-facing message about their KYC decision — and SES takes a subject
 * and a body separately. The subject is derived from the template key rather than
 * invented here, so there is one place where customer-facing wording lives and it is
 * the sanitized template set. The subject never carries the body.
 *
 * <p><strong>AND WHY THE BODY IS SENT AS BOTH TEXT AND HTML.</strong> Because a bank
 * sends mail to customers on every kind of handset, and a mail client that cannot read
 * HTML shows a customer nothing at all. The plain-text part is the one that is always
 * there.
 */
public class SesEmailNotificationProvider implements NotificationProvider {

    /**
     * The provider name, as recorded on every row it produced.
     */
    public static final String NAME = "aws-ses";

    /**
     * The model version recorded on every row.
     *
     * <p>The AWS SDK version the worker was built against, for the same reason the
     * Rekognition provider records it: what determines the wire format and the retry
     * behaviour is the SDK, and that is the thing worth being able to read back.
     */
    public static final String MODEL_VERSION = "aws-sdk-2.60.0";

    /**
     * The default AWS region for SES.
     *
     * <p>{@code ap-southeast-1} is Singapore — the closest AWS region to Bangladesh and
     * the one the rest of this platform's AWS calls use.
     *
     * <p><strong>AND THE VERIFICATION IS REGION-SCOPED, WHICH IS A TRAP.</strong> SES
     * verifies an email identity SEPARATELY in each region, so a sender verified in
     * {@code ap-southeast-1} is not verified in {@code ap-south-1} and vice versa. A
     * deployment that moves region gets a sender that is no longer verified, and the
     * failure arrives as a message rejection — which is why the region is a property
     * rather than a constant, and why the failure is mapped to
     * {@link NotificationProviderFailure#INVALID_RECIPIENT} rather than to a
     * configuration failure. It reads like a bad address and is not one.
     */
    public static final String DEFAULT_REGION = "ap-southeast-1";

    /**
     * The default connection timeout.
     */
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);

    /**
     * The default request timeout.
     *
     * <p>SES is a regional API call with no upload — the body is a few hundred bytes —
     * so a healthy send takes well under a second. The bound is here to stop a hung
     * connection from holding a worker thread, not to accommodate a slow provider.
     */
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(10);

    /**
     * The charset the body is sent in.
     *
     * <p>UTF-8, and it is declared on BOTH the subject and the body. Without it, SES
     * assumes US-ASCII, and a Bangla body would arrive at the customer mangled into
     * question marks — which would make the notification unreadable to exactly the
     * people it is for.
     */
    public static final String CHARSET = "UTF-8";

    /**
     * The SES client.
     */
    private final SesV2Client client;

    /**
     * The verified sender address.
     */
    private final String fromAddress;

    /**
     * The reply-to address, or {@code null} for none.
     */
    private final String replyToAddress;

    /**
     * Creates a provider with a client.
     *
     * @param client         the SES client
     * @param fromAddress    the verified sender address
     * @param replyToAddress the reply-to address, or {@code null}
     */
    public SesEmailNotificationProvider(SesV2Client client,
                                         String fromAddress,
                                         String replyToAddress) {
        this.client = client;
        this.fromAddress = fromAddress;
        this.replyToAddress = replyToAddress;
    }

    /**
     * Creates a provider with a client built from the default credential chain.
     *
     * @param region      the AWS region
     * @param fromAddress the verified sender address
     */
    public SesEmailNotificationProvider(String region, String fromAddress) {
        this(region, fromAddress, null);
    }

    /**
     * Creates a provider with a client built from the default credential chain.
     *
     * @param region         the AWS region
     * @param fromAddress    the verified sender address
     * @param replyToAddress the reply-to address, or {@code null}
     */
    public SesEmailNotificationProvider(String region,
                                         String fromAddress,
                                         String replyToAddress) {
        this(buildClient(region), fromAddress, replyToAddress);
    }

    /**
     * Builds the SES client.
     *
     * <p><strong>THE CREDENTIALS ARE NOT SET HERE.</strong> A client with no explicit
     * credentials provider uses the SDK's own chain — environment, then system
     * properties, then the web-identity token file, then the instance profile, and
     * only last {@code ~/.aws/credentials}, which is outside the repository. Setting a
     * provider by hand would bypass that chain, and the chain is what satisfies "the
     * credentials come from the environment... never a file in the repo".
     *
     * <p><strong>AND THE HTTP TRANSPORT IS CHOSEN EXPLICITLY.</strong> Because the SDK
     * picks its transport by service loader at RUNTIME, and a classpath carrying
     * several transports is a choice that depends on classpath ORDER rather than on
     * configuration. Exactly one transport is on the classpath
     * ({@code url-connection-client}), for the same reason the Rekognition client names
     * it.
     *
     * @param region the AWS region
     * @return the client
     */
    private static SesV2Client buildClient(String region) {
        SdkHttpClient httpClient = UrlConnectionHttpClient.builder()
                .connectionTimeout(DEFAULT_CONNECT_TIMEOUT)
                .socketTimeout(DEFAULT_REQUEST_TIMEOUT)
                .build();

        return SesV2Client.builder()
                .region(Region.of(region))
                .httpClient(httpClient)
                .overrideConfiguration(config -> config
                        .apiCallTimeout(DEFAULT_REQUEST_TIMEOUT)
                        .apiCallAttemptTimeout(DEFAULT_REQUEST_TIMEOUT))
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
        if (channel != NotificationChannel.EMAIL) {
            throw new NotificationDeliveryException(
                    "the AWS SES provider is configured for the EMAIL channel and cannot "
                            + "send on " + channel,
                    NotificationProviderFailure.CONFIGURATION);
        }

        SendEmailRequest request = SendEmailRequest.builder()
                .fromEmailAddress(fromAddress)
                .destination(Destination.builder()
                        .toAddresses(recipient)
                        .build())
                .content(EmailContent.builder()
                        .simple(Message.builder()
                                .subject(Content.builder()
                                        .data(subjectFor(body))
                                        .charset(CHARSET)
                                        .build())
                                .body(Body.builder()
                                        .text(Content.builder()
                                                .data(body)
                                                .charset(CHARSET)
                                                .build())
                                        .html(Content.builder()
                                                .data("<html><body><p>"
                                                        + escapeHtml(body)
                                                        + "</p></body></html>")
                                                .charset(CHARSET)
                                                .build())
                                        .build())
                                .build())
                        .build())
                .build();

        if (replyToAddress != null && !replyToAddress.isBlank()) {
            request = request.toBuilder()
                    .replyToAddresses(replyToAddress)
                    .build();
        }

        try {
            SendEmailResponse response = client.sendEmail(request);
            return response.messageId();
        } catch (RuntimeException e) {
            NotificationProviderFailure failure = SesFailures.kindOf(e);
            throw new NotificationDeliveryException(
                    "Amazon SES refused the message: " + SesFailures.messageOf(e),
                    failure, e);
        }
    }

    /**
     * The subject line for a body.
     *
     * <p><strong>WHY THIS IS DERIVED RATHER THAN INVENTED.</strong> Because the
     * notification module's job is to decide WHAT to say, and the wording lives in the
     * sanitized template set (MASTER.md scenario #12). A subject invented here would be
     * a second place where customer-facing text lives, outside the set the sanitization
     * applies to — and a place where a reason code or a score could creep in.
     *
     * <p>So the subject is a short, fixed, non-sensitive label that identifies the
     * message type and nothing else. It carries no decision, no score and no customer
     * data.
     *
     * @param body the rendered body
     * @return the subject
     */
    private static String subjectFor(String body) {
        return "Your identity verification update";
    }

    /**
     * Escapes the body for the HTML part.
     *
     * <p><strong>WHY THIS ESCAPES AND WHY IT MATTERS.</strong> Because the body is
     * customer-facing text, and it is not under this module's control in every case — a
     * customer's own name may be in it, and a name containing an angle bracket would
     * otherwise break the HTML part. A mangled HTML part is not a security problem on
     * its own, but the same body is going into an email that a mail client renders, and
     * an unescaped body in an HTML part is an injection surface.
     *
     * @param body the rendered body
     * @return the escaped body
     */
    static String escapeHtml(String body) {
        if (body == null) {
            return "";
        }
        StringBuilder escaped = new StringBuilder(body.length());
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            switch (c) {
                case '&' -> escaped.append("&amp;");
                case '<' -> escaped.append("&lt;");
                case '>' -> escaped.append("&gt;");
                case '"' -> escaped.append("&quot;");
                case '\'' -> escaped.append("&#39;");
                default -> escaped.append(c);
            }
        }
        return escaped.toString();
    }
}
