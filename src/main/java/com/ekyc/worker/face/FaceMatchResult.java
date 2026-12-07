package com.ekyc.worker.face;

import com.ekyc.contracts.domain.ReasonCode;

/**
 * What a face-match provider concluded, and everything needed to record that
 * conclusion later.
 *
 * <p><strong>WHY THE SIMILARITY SCORE IS CARRIED AND NOT JUST A YES/NO.</strong>
 * Because the score is the evidence and the yes/no is a summary. A bank asking
 * "how close was it?" months later needs the number, and a threshold that is
 * right today may not be right after a model change. Storing only the verdict
 * throws away the thing that lets anyone check the threshold decision.
 *
 * <p><strong>WHY THE REASON CODE IS DERIVED FROM THE SCORE AND THE THRESHOLD,
 * NOT PASSED IN.</strong> Because the threshold is a product rule and the reason
 * code is a consequence of it. If the caller supplied the reason code, then the
 * score and the code could disagree — a similarity of 0.99 with
 * {@code FACE_MATCH_BELOW_THRESHOLD} recorded against it — and a database that
 * trusted both would hold a contradiction. Deriving it makes the score the only
 * input.
 *
 * <p><strong>WHY A PROVIDER FAILURE NEVER PRODUCES ONE OF THESE.</strong> Because
 * "the two faces did not match" is a statement about a customer, and "AWS
 * throttled us" is a statement about AWS. The second one is a
 * {@link FaceProviderException.FailureKind}, never a result.
 *
 * @param matched        whether the similarity met the threshold
 * @param similarity     the provider's similarity, 0..1
 * @param threshold      the threshold the comparison was made against
 * @param providerName   the provider that produced the conclusion
 * @param modelVersion   the model version that produced it
 * @param reasonCode     {@code null} when matched, otherwise
 *                       {@code FACE_MATCH_BELOW_THRESHOLD}
 */
public record FaceMatchResult(boolean matched,
                               double similarity,
                               double threshold,
                               String providerName,
                               String modelVersion,
                               ReasonCode reasonCode) {

    /**
     * Creates a result, deriving the reason code from the comparison.
     *
     * @param matched       whether the similarity met the threshold
     * @param similarity    the provider's similarity, 0..1
     * @param threshold     the threshold the comparison was made against
     * @param providerName  the provider that produced it
     * @param modelVersion  the model version that produced it
     */
    public FaceMatchResult(boolean matched,
                            double similarity,
                            double threshold,
                            String providerName,
                            String modelVersion) {
        this(matched, similarity, threshold, providerName, modelVersion,
                matched ? null : ReasonCode.FACE_MATCH_BELOW_THRESHOLD);
    }
}
