package com.ekyc.worker.screening;

import java.util.UUID;

/**
 * What is being screened.
 *
 * <p><strong>WHY THE NAME IS THE HEADLINE AND NOT THE ONLY FIELD.</strong> Because a
 * screening list is a list of NAMES, so the name is what a provider matches on. But a
 * provider that could match on more than the name — a date of birth, a nationality, a
 * country — needs them, and a request that cannot carry them forces every future
 * provider back to matching on the name alone, which is the weakest match available.
 *
 * <p><strong>WHY THE APPLICATION ID IS OPTIONAL.</strong> Because screening happens
 * before the case exists in some flows and after in others, and the identifier that is
 * ALWAYS present is the session. The service records what it was given; it does not
 * invent a linkage it was not told.
 *
 * @param clientId      the tenant being screened for
 * @param sessionId     the KYC session the screening belongs to
 * @param applicationId the case the screening belongs to; may be {@code null}
 * @param fullName      the name to screen
 * @param dateOfBirth   the date of birth, if known; may be {@code null}
 * @param nationality   the nationality, if known; may be {@code null}
 */
public record ScreeningRequest(UUID clientId,
                                UUID sessionId,
                                UUID applicationId,
                                String fullName,
                                String dateOfBirth,
                                String nationality) {
}
