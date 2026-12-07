package com.ekyc.worker.notification;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The notification module's properties.
 *
 * <p><strong>WHY THE PROVIDERS ARE PROPERTIES AT ALL.</strong> Because MASTER.md's
 * capability 12 requires every external capability to sit behind an interface with a dummy
 * and a real implementation, swappable "by configuration, with no code change". The email
 * and SMS providers are the two most likely to be swapped — the SMS gateway contract is
 * business-owned and may be late (open item #5) — so the seam has to be real.
 */
@ConfigurationProperties(prefix = "ekyc.notification")
public class NotificationProperties {

    /**
     * The email provider to use.
     *
     * <p>The only value today is {@link MockNotificationProvider#NAME}. The real provider
     * arrives with task 10.4.
     */
    private String providerEmail = MockNotificationProvider.NAME;

    /**
     * The SMS provider to use.
     *
     * <p>The only value today is {@link MockNotificationProvider#NAME}. The real provider
     * arrives with task 10.4.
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
}
