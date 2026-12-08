package com.ekyc.worker.notification;

import com.ekyc.worker.audit.AuditEvent;
import com.ekyc.worker.audit.AuditEventWriter;
import com.ekyc.worker.common.TenantContext;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The notification module's entry point: decide whether to notify, on which channels, and
 * record what was done.
 *
 * <p><strong>THE TOGGLE SEMANTICS, AND WHY THEY ARE HERE AND NOT AT THE CALL SITE.</strong>
 * MASTER.md task 9.6 and decision D24:
 *
 * <pre>
 *   Effective customer delivery =
 *       notify_customer_on_decision                          (the SWITCH)
 *       AND (decision_email_enabled OR decision_sms_enabled)  (the CHANNELS)
 * </pre>
 *
 * <p>The rule lives here because this is the only place that knows both facts — whether to
 * notify at all, and which channels — and because a caller that decided for itself would
 * have to remember the rule. The rule is about a DECISION, so it is applied in one class
 * with no other entry point into the customer path.
 *
 * <p><strong>WHY THE SWITCH IS READ EXACTLY ONCE.</strong> Because the switch is a fact
 * that can change — a bank can flip it at any moment — and a module that read it twice
 * could act on two different answers: the switch says "no" at the top of the method and
 * "yes" a moment later, and the second reading is the one that gets acted on. One read,
 * one boolean, one decision.
 *
 * <p><strong>WHY THE BRANCH ALERT IS NOT TOGGLEABLE AND WHY THAT IS NOT A SPECIAL CASE
 * IN HERE.</strong> Because it is not a preference. {@code notifyBranch(...)} has no switch
 * and no channel selector — there is nothing to configure. The API's schema makes it
 * structural ({@code CONSTRAINT branch_alerts_are_operational CHECK
 * (branch_alerts_enabled)}), and this method simply never consults a toggle for it.
 *
 * <p><strong>WHY THE PROVIDER IS CALLED OUTSIDE THE TRANSACTION.</strong> A provider is an
 * EXTERNAL system. Holding a database transaction open across a network call to a third
 * party is how a connection pool runs dry, and a slow provider would take the worker's
 * database connections with it. So the send happens first, and only the storing happens in
 * a transaction.
 *
 * <p><strong>AND WHY THE RESUME LINK IS A SEPARATE ENTRY POINT.</strong> Because a resume
 * link is not a decision notification. It is a step of the customer's journey — like the
 * OTP — and {@code notify_customer_on_decision} does not govern it: a bank that has taken
 * over its own customer messaging still needs its customer to be able to RESUME, because a
 * customer who cannot resume is a customer who never finishes, and the bank never learns
 * that either. So the resume link has no toggle at all.
 */
public class NotificationService {

    /**
     * The audit event type for a notification that was sent.
     */
    public static final String EVENT_NOTIFICATION_SENT = "NOTIFICATION_SENT";

    /**
     * The audit event type for a notification that was not sent.
     */
    public static final String EVENT_NOTIFICATION_SKIPPED = "NOTIFICATION_SKIPPED";

    /**
     * The audit event type for a notification whose send failed.
     */
    public static final String EVENT_NOTIFICATION_FAILED = "NOTIFICATION_FAILED";

    /**
     * The insert of a notification log row.
     */
    private static final String INSERT_LOG_SQL = """
            INSERT INTO notification.notification_log (
                client_id, session_id, application_id, channel, recipient,
                template_key, template_params, provider_name, provider_message_id,
                status, error, correlation_id
            ) VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?)
            RETURNING id
            """;

    private final JdbcTemplate jdbc;
    private final TenantContext tenantContext;
    private final Map<NotificationChannel, NotificationProvider> providers;
    private final NotificationSwitchSource switchSource;
    private final NotificationChannelSource channelSource;
    private final CustomerContactSource contactSource;
    private final BranchContactSource branchContactSource;
    private final TemplateService templateService;
    private final AuditEventWriter auditWriter;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;

    /**
     * Creates the notification service.
     *
     * @param jdbc            the {@link JdbcTemplate} bound to the notification schema's role
     * @param tenantContext   the tenant-context helper, over the same pool
     * @param providers       the provider for each channel
     * @param switchSource    the switch — do we notify the customer at all
     * @param channelSource   the channel selectors
     * @param contactSource   the session's deliverable contacts
     * @param branchContactSource the branch's own contact details
     * @param templateService the sanitized template set and the renderer
     * @param auditWriter     the audit writer, over the same pool
     * @param transactionTemplate the transaction template, over the same pool
     */
    public NotificationService(JdbcTemplate jdbc,
                               TenantContext tenantContext,
                               Map<NotificationChannel, NotificationProvider> providers,
                               NotificationSwitchSource switchSource,
                               NotificationChannelSource channelSource,
                               CustomerContactSource contactSource,
                               BranchContactSource branchContactSource,
                               TemplateService templateService,
                               AuditEventWriter auditWriter,
                               TransactionTemplate transactionTemplate) {
        this(jdbc, tenantContext, providers, switchSource, channelSource, contactSource,
                branchContactSource, templateService, auditWriter, transactionTemplate,
                Clock.systemUTC());
    }

    /**
     * Creates the notification service with an explicit clock.
     *
     * <p>Present so that the tests can pin the timestamps. The production wiring uses the
     * system clock.
     *
     * @param clock the clock
     */
    public NotificationService(JdbcTemplate jdbc,
                               TenantContext tenantContext,
                               Map<NotificationChannel, NotificationProvider> providers,
                               NotificationSwitchSource switchSource,
                               NotificationChannelSource channelSource,
                               CustomerContactSource contactSource,
                               BranchContactSource branchContactSource,
                               TemplateService templateService,
                               AuditEventWriter auditWriter,
                               TransactionTemplate transactionTemplate,
                               Clock clock) {
        this.jdbc = jdbc;
        this.tenantContext = tenantContext;
        this.providers = Map.copyOf(providers);
        this.switchSource = switchSource;
        this.channelSource = channelSource;
        this.contactSource = contactSource;
        this.branchContactSource = branchContactSource;
        this.templateService = templateService;
        this.auditWriter = auditWriter;
        this.transactionTemplate = transactionTemplate;
        this.clock = clock;
    }

    /**
     * Notifies the customer about a decision.
     *
     * <p><strong>THE ORDER OF THE DECISIONS IS THE RULE.</strong>
     *
     * <ol>
     *   <li>The SWITCH, first. If the platform does not notify the customer at all, there
     *       is nothing to send on any channel, and the channels are not even consulted.</li>
     *   <li>The CHANNELS, second — only when the switch is on.</li>
     *   <li>The CONTACT, third — and only the channels whose selector is on are looked
     *       at, so a missing email does not stop the phone from being delivered.</li>
     * </ol>
     *
     * @param request what to tell the customer
     * @return what happened, per channel
     */
    public NotificationOutcome notifyCustomer(NotificationRequest request) {
        UUID clientId = request.clientId();
        Instant now = Instant.now(clock);

        // THE SWITCH. READ ONCE.
        //
        // A bank that has taken over its own customer messaging turns this off, and the
        // platform then sends nothing to the end user. The bank's webhook still fires —
        // that is the independence rule (D25), and it is enforced in the webhook module,
        // which does not read this flag at all.
        boolean notifyCustomer = switchSource.customerNotificationEnabled(clientId);

        if (!notifyCustomer) {
            // THE CHANNELS ARE NOT EVEN CONSULTED.
            //
            // Reading them anyway would be harmless today, but it would create the
            // possibility of a future refactor that read the switch out of the
            // preferences table — which is precisely the second switch that D24 forbids.
            // Not consulting them here makes the two independent in code, not only in
            // intent.
            //
            // AND THE ROWS ARE STILL WRITTEN. "We deliberately did not notify this
            // customer" and "we did not notify this customer" are different facts, and a
            // bank asking why its customer heard nothing needs the first one.
            return recordSkippedForEveryChannel(request, clientId, now,
                    "the bank's notify_customer_on_decision switch is off");
        }

        // THE CHANNELS. Only now.
        NotificationChannels channels = channelSource.channelsFor(clientId);

        List<NotificationOutcome.ChannelResult> results = new ArrayList<>();

        // THE EMAIL CHANNEL.
        if (channels.decisionEmailEnabled()) {
            results.add(deliverToEmail(request, clientId, now));
        }

        // THE SMS CHANNEL.
        if (channels.decisionSmsEnabled()) {
            results.add(deliverToSms(request, clientId, now));
        }

        // NEITHER CHANNEL WAS SELECTED.
        //
        // The switch is on and no channel is selected, so nothing was sent. This is a
        // configuration gap rather than a decision, but it is still not a FAILED send —
        // nothing was attempted — so it is SKIPPED_DISABLED on both channels.
        if (results.isEmpty()) {
            results.add(skip(request, NotificationChannel.EMAIL,
                    NotificationStatus.SKIPPED_DISABLED,
                    "the tenant selected no decision-notification channel", clientId, now));
            results.add(skip(request, NotificationChannel.SMS,
                    NotificationStatus.SKIPPED_DISABLED,
                    "the tenant selected no decision-notification channel", clientId, now));
        }

        return new NotificationOutcome(results);
    }

    /**
     * Sends the resume link.
     *
     * <p><strong>THERE IS NO TOGGLE HERE, AND THAT IS DELIBERATE.</strong> The resume link
     * is a step of the customer's journey, not a decision notification. A bank that has
     * taken over its own customer messaging still needs its customer to be able to RESUME:
     * a customer who cannot resume is a customer who never finishes, and the bank never
     * learns that either.
     *
     * <p>The link itself is a resume TOKEN minted by the API. The module carries the
     * string it was given and never mints one — and never logs it, because the link IS
     * the credential.
     *
     * <p><strong>AND IT USES THE SHORT TEMPLATE, BECAUSE THE FULL ONE DOES NOT FIT IN
     * AN SMS.</strong> MASTER.md task 10.4: "the SMS carries the RESUME LINK. Verify
     * the message length fits a single SMS segment — the resume URL plus the Bangla
     * text must fit, or the link gets truncated and the customer cannot resume."
     *
     * <p>A Bangla body is UCS-2, so its budget is 70 characters for ONE segment, and
     * the full resume-link body's instruction text alone is 106 characters — over the
     * limit before any link is added. With a realistic link the full body is 134
     * characters, which is two segments, and a two-segment message on a handset that
     * shows one segment is a link cut off mid-token.
     *
     * <p>So the SMS carries the short body. The expiry is enforced server-side when the
     * link is redeemed; the long explanation of it belongs in the email, which has the
     * room for it.
     *
     * @param clientId      the tenant
     * @param sessionId     the session
     * @param resumeLink    the link to deliver
     * @param locale        the customer's locale
     * @param correlationId the correlation id
     * @return what happened
     */
    public NotificationOutcome sendResumeLink(UUID clientId, UUID sessionId,
                                               String resumeLink, String locale,
                                               String correlationId) {
        Instant now = Instant.now(clock);

        NotificationRequest request = new NotificationRequest(
                clientId, sessionId, null, NotificationTemplates.RESUME_LINK_SHORT,
                locale, Map.of("resumeLink", resumeLink), correlationId);

        // THE SMS CHANNEL ONLY.
        //
        // MASTER.md task 10.4: "the SMS carries the RESUME LINK". An email link would
        // also work, but the phone is the mandatory, OTP-verified channel and it is the
        // one a customer can read on the handset they are holding.
        return new NotificationOutcome(List.of(deliverToSms(request, clientId, now)));
    }

    /**
     * Alerts a branch that a case has been routed to it.
     *
     * <p><strong>ALWAYS SENT, AND NEVER TOGGLEABLE.</strong> This is an operational alert:
     * a customer has been redirected to a branch and the branch needs to know. The bank
     * does not get to decide that its branches should not hear about a customer who has
     * been sent to them.
     *
     * @param clientId      the tenant
     * @param sessionId     the session
     * @param applicationId the case, or {@code null}
     * @param branchName    the branch
     * @param caseReference the customer's reference
     * @param locale        the branch's locale
     * @param correlationId the correlation id
     * @return what happened
     */
    public NotificationOutcome notifyBranch(UUID clientId, UUID sessionId,
                                             UUID applicationId, String branchName,
                                             String caseReference, String locale,
                                             String correlationId) {
        Instant now = Instant.now(clock);

        NotificationRequest request = new NotificationRequest(
                clientId, sessionId, applicationId, NotificationTemplates.BRANCH_ALERT, locale,
                Map.of("branchName", branchName, "caseReference", caseReference),
                correlationId);

        // NO SWITCH. NO CHANNEL SELECTORS. NO CUSTOMER CONTACT.
        //
        // The branch alert is operational. It goes to the branch's OWN contact — the
        // address the bank configured for that branch — and the branch's contact is not
        // the customer's, so the customer's verified contact plays no part in it.
        //
        // And it is NEVER gated. The bank's notification preferences say what the
        // PLATFORM tells the CUSTOMER; they say nothing about whether the platform tells
        // the branch. A bank that has taken over its own customer messaging still has
        // branches that need to know a customer is on its way.
        BranchContact contact = branchContactSource.contactFor(clientId, branchName);

        List<NotificationOutcome.ChannelResult> results = new ArrayList<>();

        if (contact.hasEmail()) {
            results.add(sendToBranch(request, clientId, now, contact,
                    NotificationChannel.EMAIL, contact.email()));
        }
        if (contact.hasPhone()) {
            results.add(sendToBranch(request, clientId, now, contact,
                    NotificationChannel.SMS, contact.phone()));
        }

        if (results.isEmpty()) {
            // THE BRANCH COULD NOT BE REACHED, AND THAT IS RECORDED.
            //
            // Not silently dropped. An operational alert that vanishes is a customer who
            // arrives at a branch nobody was told to expect.
            results.add(skip(request, NotificationChannel.BRANCH,
                    NotificationStatus.SKIPPED_NO_ADDRESS,
                    "the branch has no email address and no phone number on record",
                    clientId, now));
        }

        return new NotificationOutcome(results);
    }

    /**
     * Sends the branch alert on one channel.
     *
     * @param request   the request
     * @param clientId  the tenant
     * @param now       the timestamp
     * @param contact   the branch's contact
     * @param channel   the channel
     * @param recipient the branch's address on that channel
     * @return the result
     */
    private NotificationOutcome.ChannelResult sendToBranch(NotificationRequest request,
                                                            UUID clientId,
                                                            Instant now,
                                                            BranchContact contact,
                                                            NotificationChannel channel,
                                                            String recipient) {
        String body = templateService.render(request.templateKey(), request.locale(),
                request.parameters());

        // THE BRANCH'S ADDRESS IS MASKED IN THE LOG, LIKE ANY OTHER RECIPIENT.
        //
        // A branch's email is the bank's own configuration, but the log is the module's
        // record of where a message went, and a masked address says "the branch's email"
        // without reproducing it in a table that outlives the message.
        String masked = RecipientMasker.mask(recipient);

        return send(request, channel, recipient, masked, body, clientId, now);
    }

    // -------------------------------------------------------------------------
    //  The channels
    // -------------------------------------------------------------------------

    /**
     * Delivers on the email channel.
     *
     * @param request  the request
     * @param clientId the tenant
     * @param now      the timestamp
     * @return the result
     */
    private NotificationOutcome.ChannelResult deliverToEmail(
            NotificationRequest request, UUID clientId, Instant now) {
        CustomerContact contact = contactSource.contactFor(clientId, request.sessionId());

        // NO ADDRESS, OR AN UNVERIFIED ONE. BOTH ARE THE SAME FACT.
        //
        // MASTER.md task 9.6: "If the session has an email that was never OTP-verified ...
        // do NOT deliver a KYC decision to it ... Treat it as SKIPPED_NO_ADDRESS."
        //
        // The two are indistinguishable from here and that is the POINT: the outcome the
        // bank sees is "the email channel had no deliverable address", and it is the same
        // whether the address was absent or merely unproven. What differs is the CAUSE,
        // and the cause is the operator's business, not the bank's.
        if (!contact.hasDeliverableEmail()) {
            return skip(request, NotificationChannel.EMAIL,
                    NotificationStatus.SKIPPED_NO_ADDRESS,
                    "the session has no OTP-verified email address", clientId, now);
        }

        String body = templateService.render(request.templateKey(), request.locale(),
                request.parameters());

        return send(request, NotificationChannel.EMAIL, contact.email(),
                contact.emailMasked(), body, clientId, now);
    }

    /**
     * Delivers on the SMS channel.
     *
     * @param request  the request
     * @param clientId the tenant
     * @param now      the timestamp
     * @return the result
     */
    private NotificationOutcome.ChannelResult deliverToSms(
            NotificationRequest request, UUID clientId, Instant now) {
        CustomerContact contact = contactSource.contactFor(clientId, request.sessionId());

        if (!contact.hasDeliverablePhone()) {
            return skip(request, NotificationChannel.SMS,
                    NotificationStatus.SKIPPED_NO_ADDRESS,
                    "the session has no OTP-verified phone number", clientId, now);
        }

        String body = templateService.render(request.templateKey(), request.locale(),
                request.parameters());

        return send(request, NotificationChannel.SMS, contact.phone(),
                contact.phoneMasked(), body, clientId, now);
    }

    /**
     * Sends one message and records it.
     *
     * <p><strong>THE PROVIDER IS CALLED OUTSIDE THE TRANSACTION.</strong> A provider is an
     * external system, and holding a transaction open across a network call to a third
     * party is how a connection pool runs dry. So the send happens first and only the
     * storing happens in a transaction.
     *
     * @param request      the request
     * @param channel      the channel
     * @param recipient    the real recipient
     * @param masked       the masked recipient, for the log
     * @param body         the rendered body
     * @param clientId     the tenant
     * @param now          the timestamp
     * @return the result
     */
    private NotificationOutcome.ChannelResult send(NotificationRequest request,
                                                   NotificationChannel channel,
                                                   String recipient,
                                                   String masked,
                                                   String body,
                                                   UUID clientId,
                                                   Instant now) {
        NotificationProvider provider = providers.get(channel);
        if (provider == null) {
            throw new IllegalStateException(
                    "no notification provider is configured for the " + channel
                            + " channel. Every channel the module can send on must have a "
                            + "provider, because a channel with no provider is a channel "
                            + "that silently delivers nothing.");
        }

        String providerMessageId;
        try {
            providerMessageId = provider.send(channel, recipient, body);
        } catch (NotificationDeliveryException e) {
            // A PROVIDER THAT REFUSED THE MESSAGE IS A FAILED SEND, NOT A CRASHED
            // MODULE.
            //
            // The journey continues. The failure is recorded, with the provider's reason,
            // and the customer is not told — which is the honest outcome, because the
            // message did not go out.
            //
            // AND THE REASON CARRIES THE FAILURE KIND, because task 10.4 requires the
            // failure modes to map to SPECIFIC reason codes. An operator reading
            // "INVALID_RECIPIENT: the provider refused the address" knows to fix the
            // address; an operator reading "TRANSIENT: ..." knows to retry. Without the
            // kind, both lines say "FAILED" and neither says what to do.
            String reason = e.failure().name() + ": "
                    + (e.getMessage() == null ? "the provider refused the message"
                            : e.getMessage());
            return record(request, channel, masked, body, clientId, now,
                    NotificationStatus.FAILED, provider.providerName(), null, reason);
        }

        return record(request, channel, masked, body, clientId, now,
                NotificationStatus.SENT, provider.providerName(), providerMessageId, null);
    }

    /**
     * Records a channel that was not sent.
     *
     * @param request  the request
     * @param channel  the channel
     * @param status   the status
     * @param reason   why it was skipped
     * @param clientId the tenant
     * @param now      the timestamp
     * @return the result
     */
    private NotificationOutcome.ChannelResult skip(NotificationRequest request,
                                                   NotificationChannel channel,
                                                   NotificationStatus status,
                                                   String reason,
                                                   UUID clientId,
                                                   Instant now) {
        return record(request, channel, null, null, clientId, now, status, null, null, reason);
    }

    /**
     * Records that the switch was off, on every channel.
     *
     * @param request  the request
     * @param clientId the tenant
     * @param now      the timestamp
     * @param reason   why it was skipped
     * @return the outcome
     */
    private NotificationOutcome recordSkippedForEveryChannel(NotificationRequest request,
                                                               UUID clientId, Instant now,
                                                               String reason) {
        List<NotificationOutcome.ChannelResult> results = new ArrayList<>();
        results.add(skip(request, NotificationChannel.EMAIL,
                NotificationStatus.SKIPPED_DISABLED, reason, clientId, now));
        results.add(skip(request, NotificationChannel.SMS,
                NotificationStatus.SKIPPED_DISABLED, reason, clientId, now));
        return new NotificationOutcome(results);
    }

    /**
     * Writes one notification log row, and its audit event, in ONE transaction.
     *
     * @param request           the request
     * @param channel           the channel
     * @param maskedRecipient   the masked recipient, or {@code null} when there is none
     * @param body              the rendered body, or {@code null} when nothing was sent
     * @param clientId          the tenant
     * @param now               the timestamp
     * @param status            what happened
     * @param providerName      the provider that ran, or {@code null}
     * @param providerMessageId the provider's message id, or {@code null}
     * @param error             the reason, or {@code null}
     * @return the result
     */
    private NotificationOutcome.ChannelResult record(NotificationRequest request,
                                                     NotificationChannel channel,
                                                     String maskedRecipient,
                                                     String body,
                                                     UUID clientId,
                                                     Instant now,
                                                     NotificationStatus status,
                                                     String providerName,
                                                     String providerMessageId,
                                                     String error) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (body != null) {
            // THE LOGGED BODY IS RENDERED FROM THE TEMPLATE, NOT HANDED IN.
            //
            // This is the difference between a log that can hold a credential and one
            // that cannot. The body that went to the provider is the body the CUSTOMER
            // read, and for the resume-link template that body IS a credential. So the
            // log does not record the body it was given — it renders the LOG body from
            // the template, which for every credential-carrying template is the same
            // message with the credential taken out.
            //
            // And because the log body is rendered rather than passed in, there is no
            // call site at which a caller could hand the sent body to the log by
            // mistake. The token cannot reach the row, because the row never sees it.
            params.put("rendered", templateService.renderForLog(
                    request.templateKey(), request.locale(), request.parameters()));
        }

        transactionTemplate.execute(transactionStatus -> {
            tenantContext.setClientId(clientId);

            jdbc.queryForObject(
                    INSERT_LOG_SQL,
                    UUID.class,
                    clientId,
                    request.sessionId(),
                    request.applicationId(),
                    channel.storedValue(),
                    maskedRecipient,
                    request.templateKey(),
                    toJson(params),
                    providerName,
                    providerMessageId,
                    status.storedValue(),
                    error,
                    request.correlationId());

            auditWriter.append(new AuditEvent(
                    UUID.randomUUID(),
                    auditEventType(status),
                    clientId,
                    AuditEvent.SYSTEM_ACTOR_TYPE,
                    null,
                    request.correlationId(),
                    now,
                    Map.of(
                            "sessionId", request.sessionId().toString(),
                            "channel", channel.storedValue(),
                            "templateKey", request.templateKey(),
                            "status", status.storedValue(),
                            "recipient", maskedRecipient == null ? "" : maskedRecipient,
                            "providerName", providerName == null ? "" : providerName,
                            "providerMessageId",
                            providerMessageId == null ? "" : providerMessageId,
                            "error", error == null ? "" : error)));

            return null;
        });

        return new NotificationOutcome.ChannelResult(channel, status, providerName,
                providerMessageId, error);
    }

    /**
     * The audit event type for a status.
     *
     * @param status the status
     * @return the event type
     */
    private String auditEventType(NotificationStatus status) {
        return switch (status) {
            case SENT -> EVENT_NOTIFICATION_SENT;
            case FAILED -> EVENT_NOTIFICATION_FAILED;
            case SKIPPED_NO_ADDRESS, SKIPPED_DISABLED -> EVENT_NOTIFICATION_SKIPPED;
        };
    }

    /**
     * A small map as JSON.
     *
     * @param params the map
     * @return the JSON
     */
    private String toJson(Map<String, Object> params) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(params);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "the notification's parameters could not be serialised, so the "
                            + "notification cannot be recorded: " + e.getMessage(), e);
        }
    }
}
