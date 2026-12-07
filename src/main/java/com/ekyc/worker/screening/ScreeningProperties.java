package com.ekyc.worker.screening;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The screening module's properties.
 *
 * <p><strong>WHY THE PROVIDER IS CHOSEN BY A PROPERTY AT ALL.</strong> Because
 * MASTER.md's capability 12 requires every external capability to sit behind an
 * interface with a dummy and a real implementation, swappable "by configuration, with no
 * code change". Screening is the capability most likely to be swapped — a bank will
 * buy its screening from a vendor, and which vendor is a per-deployment decision — so
 * the seam has to be real.
 */
@ConfigurationProperties(prefix = "ekyc.screening")
public class ScreeningProperties {

    /**
     * The provider to use.
     *
     * <p>The only value today is {@link MockScreeningProvider#NAME}. A real provider
     * arrives with the vendor choice.
     */
    private String provider = MockScreeningProvider.NAME;

    /**
     * The classpath resource holding the mock provider's test map.
     *
     * <p>Only used by the mock provider.
     */
    private String mockResource = "screening/mock-screening.yml";

    public String getProvider() {
        return provider;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public String getMockResource() {
        return mockResource;
    }

    public void setMockResource(String mockResource) {
        this.mockResource = mockResource;
    }
}
