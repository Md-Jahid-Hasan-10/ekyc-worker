package com.ekyc.worker.notification;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The notification module's properties.
 *
 * <p><strong>WHY THE PROVIDERS ARE PROPERTIES AT ALL.</strong> Because MASTER.md's
 * capability 12 requires every external capability to sit behind an interface with a dummy
 * and a real implementation, swappable "by configuration, with no code change". The email
 * and SMS providers are the two most likely to be swapped — the SMS gateway contract is
 * business-owned and may be late (open item #5) — so the seam has to be real.
 *
 * <p><strong>AND WHY THE REAL PROVIDERS' SETTINGS ARE PROPERTIES HERE RATHER THAN
 * CONSTANTS IN THE PROVIDER CLASSES.</strong> Because a credential or an endpoint that
 * lives in a class is a credential in the repository. Every secret below arrives from the
 * environment, and the ones with no default are empty by default ON PURPOSE — see
 * {@link #getAwsSesFromAddress()}.
 */
@ConfigurationProperties(prefix = "ekyc.notification")
public class NotificationProperties {

    /**
     * The email provider to use.
     *
     * <p>One of {@link MockNotificationProvider#NAME} or
     * {@link SesEmailNotificationProvider#NAME}. An unrecognised value is a startup
     * failure, never a fallback — a misspelled property that quietly fell back to the
     * mock would leave a bank holding a log of customer messages that nobody sent.
     */
    private String providerEmail = MockNotificationProvider.NAME;

    /**
     * The SMS provider to use.
     *
     * <p>One of {@link MockNotificationProvider#NAME} or
     * {@link SslWirelessSmsNotificationProvider#NAME}.
     */
    private String providerSms = MockNotificationProvider.NAME;

    /**
     * The classpath resource holding the template set.
     *
     * <p>Only used when the templates are loaded from a resource. The built-in set is
     * compiled in, so this resource can OVERRIDE it — but an override that added a reason
     * code to a template body would defeat scenario #12, so the built-in set is the
     * default and the resource is for the tenant's OWN wording, not for internal facts.
     */
    private String templatesResource = "notification/templates.yml";

    /**
     * The AWS region the SES client talks to.
     */
    private String awsSesRegion = SesEmailNotificationProvider.DEFAULT_REGION;

    /**
     * The verified sender address for SES.
     *
     * <p><strong>EMPTY BY DEFAULT, AND THAT IS THE POINT.</strong> Because a sender
     * address is an identity, not a default — there is no sensible one to ship. A
     * deployment that turns on the SES provider without configuring this must fail at
     * startup, loudly, rather than start and then reject every message because the
     * sender is not verified.
     */
    private String awsSesFromAddress = "";

    /**
     * The reply-to address for SES, or empty for none.
     */
    private String awsSesReplyToAddress = "";

    /**
     * The request timeout for the SES calls.
     */
    private Duration awsSesRequestTimeout = SesEmailNotificationProvider.DEFAULT_REQUEST_TIMEOUT;

    /**
     * The endpoint the SMS provider sends to.
     */
    private String smsEndpoint = SslWirelessSmsNotificationProvider.DEFAULT_ENDPOINT;

    /**
     * The API token for the SMS provider.
     *
     * <p><strong>EMPTY BY DEFAULT, FOR THE SAME REASON AS THE SENDER ADDRESS.</strong> A
     * token that is ever in the repository is a token that has to be rotated. This
     * arrives from the environment and is never written to a log line, a notification row
     * or an error message.
     */
    private String smsApiToken = "";

    /**
     * The registered sender ID for the SMS provider.
     *
     * <p><strong>EMPTY BY DEFAULT.</strong> A sender ID in Bangladesh has to be registered
     * with the aggregator and the operators against the bank's legal entity name, so
     * there is no default that could be correct.
     */
    private String smsSenderId = "";

    /**
     * The country code a local number is given, without a plus.
     *
     * <p>Bangladesh's is 880. It is a property rather than a constant because the
     * transport's form of a number is a deployment fact, and hardcoding Bangladesh into
     * the transport would make the transport wrong for every other country.
     */
    private String smsCountryCode = "880";

    /**
     * The request timeout for the SMS calls.
     */
    private Duration smsRequestTimeout = SslWirelessSmsNotificationProvider.DEFAULT_TIMEOUT;

    public String getProviderEmail() {
        return providerEmail;
    }

    public void setProviderEmail(String providerEmail) {
        this.providerEmail = providerEmail;
    }

    public String getProviderSms() {
        return providerSms;
    }

    public void setProviderSms(String providerSms) {
        this.providerSms = providerSms;
    }

    public String getTemplatesResource() {
        return templatesResource;
    }

    public void setTemplatesResource(String templatesResource) {
        this.templatesResource = templatesResource;
    }

    public String getAwsSesRegion() {
        return awsSesRegion;
    }

    public void setAwsSesRegion(String awsSesRegion) {
        this.awsSesRegion = awsSesRegion;
    }

    public String getAwsSesFromAddress() {
        return awsSesFromAddress;
    }

    public void setAwsSesFromAddress(String awsSesFromAddress) {
        this.awsSesFromAddress = awsSesFromAddress;
    }

    public String getAwsSesReplyToAddress() {
        return awsSesReplyToAddress;
    }

    public void setAwsSesReplyToAddress(String awsSesReplyToAddress) {
        this.awsSesReplyToAddress = awsSesReplyToAddress;
    }

    public Duration getAwsSesRequestTimeout() {
        return awsSesRequestTimeout;
    }

    public void setAwsSesRequestTimeout(Duration awsSesRequestTimeout) {
        this.awsSesRequestTimeout = awsSesRequestTimeout;
    }

    public String getSmsEndpoint() {
        return smsEndpoint;
    }

    public void setSmsEndpoint(String smsEndpoint) {
        this.smsEndpoint = smsEndpoint;
    }

    public String getSmsApiToken() {
        return smsApiToken;
    }

    public void setSmsApiToken(String smsApiToken) {
        this.smsApiToken = smsApiToken;
    }

    public String getSmsSenderId() {
        return smsSenderId;
    }

    public void setSmsSenderId(String smsSenderId) {
        this.smsSenderId = smsSenderId;
    }

    public String getSmsCountryCode() {
        return smsCountryCode;
    }

    public void setSmsCountryCode(String smsCountryCode) {
        this.smsCountryCode = smsCountryCode;
    }

    public Duration getSmsRequestTimeout() {
        return smsRequestTimeout;
    }

    public void setSmsRequestTimeout(Duration smsRequestTimeout) {
        this.smsRequestTimeout = smsRequestTimeout;
    }
}
