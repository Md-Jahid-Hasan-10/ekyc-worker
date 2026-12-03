package com.ekyc.worker.risk;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The assembler — it turns what is KNOWN about a case into the factor values the
 * engine weighs.
 *
 * <p><strong>WHY THIS EXISTS, AND WHY THE ENGINE DOES NOT DO IT.</strong> Task 9.4:
 * "the engine is PURE: evaluate(factors) takes inputs and returns a result. It does not
 * read the database itself — the caller assembles the factors. That makes it
 * exhaustively testable."
 *
 * <p>So the engine is a formula and this is the thing that feeds it. The split is what
 * makes the engine exhaustively testable: the formula is tested without a database,
 * and the assembly is tested without re-deriving a score.
 *
 * <p><strong>THE SCENARIO #15 LINK — WHY A CORRECTION RAISES THE GRADE.</strong>
 * Task 8.12's scenario #15 says a correction to a CRITICAL field (name, date of birth,
 * document number, nationality) flags the case as HIGH RISK, and that "the corrected
 * value is what the rest of the pipeline uses; the OCR value is what the audit trail
 * and the risk scoring see".
 *
 * <p>So the risk scoring sees the ORIGINAL read, and the fact that the customer
 * corrected a critical field is itself a risk signal. This class is where that signal
 * enters the score: when a critical field has been corrected, the
 * {@code CRITICAL_FIELD_CORRECTED} factor is supplied at 1.0 — its maximum — and the
 * engine's formula does the rest.
 *
 * <p><strong>WHY THE SOURCE IS A PORT AND NOT A DEPENDENCY ON THE OCR TABLES.</strong>
 * The correction comes from the OCR module, and the OCR module owns its tables. If this
 * class read {@code ocr.ocr_risk_flags} directly, the risk module would need rights on
 * another schema's table, its pool would span three schemas, and the coupling would
 * be invisible from the risk module's own files. A port says what this class needs —
 * "has a critical field been corrected for this case?" — and the wiring decides who
 * answers it.
 */
public class RiskFactorAssembler {

    /**
     * The factor code for "a critical identity field was corrected".
     *
     * <p>Named in the code, and it is a CODE rather than an id because the factor
     * catalogue is per-tenant: a tenant may define its own factors on top of the
     * platform's, and the weights are matched on the code.
     */
    public static final String FACTOR_CRITICAL_FIELD_CORRECTED =
            "CRITICAL_FIELD_CORRECTED";

    /**
     * The factor code for "the document failed its quality check".
     */
    public static final String FACTOR_DOCUMENT_QUALITY_FAILED =
            "DOCUMENT_QUALITY_FAILED";

    /**
     * The factor code for "the customer's name did not match the document".
     */
    public static final String FACTOR_NAME_MISMATCH = "NAME_MISMATCH";

    /**
     * The factor code for "the face match was below the threshold".
     */
    public static final String FACTOR_FACE_MATCH_LOW = "FACE_MATCH_LOW";

    /**
     * The factor code for "a screening provider returned a hit".
     */
    public static final String FACTOR_SCREENING_HIT = "SCREENING_HIT";

    /**
     * The factor code for "the KYC category".
     */
    public static final String FACTOR_KYC_CATEGORY = "KYC_CATEGORY";

    /**
     * Tells the assembler whether a critical identity field was corrected.
     *
     * <p>A port rather than a direct dependency, so the risk module does not reach
     * into another module's tables. The wiring supplies the implementation.
     *
     * <p><strong>WHY IT TAKES A SESSION AND NOT AN APPLICATION.</strong> The two are
     * different identifiers, and only the OCR module's own key is usable here. The
     * correction belongs to the DOCUMENT-READING SESSION — the flags table carries
     * {@code session_id} and no {@code application_id}, because the application is a
     * later thing in the pipeline than the reading that was corrected. So the port
     * asks the question in the OCR module's terms, and the caller — which knows
     * both the session and the application — supplies the session.
     */
    @FunctionalInterface
    public interface CriticalFieldCorrectionSource {

        /**
         * Whether a critical field was corrected for this session.
         *
         * @param clientId  the tenant
         * @param sessionId the KYC session the reading belonged to
         * @return {@code true} if at least one critical identity field was corrected
         */
        boolean hasCriticalCorrection(UUID clientId, UUID sessionId);
    }

    private final CriticalFieldCorrectionSource correctionSource;

    /**
     * Creates the assembler.
     *
     * @param correctionSource tells the assembler whether a critical field was
     *                         corrected for the session
     */
    public RiskFactorAssembler(CriticalFieldCorrectionSource correctionSource) {
        this.correctionSource = correctionSource;
    }

    /**
     * Assembles the factor values the engine weighs, from what is known so far.
     *
     * <p><strong>WHY THE PROVISIONAL AND THE FINAL EVALUATION CALL THE SAME METHOD.</strong>
     * Because there is one formula and it is called twice. The difference between the
     * two evaluations is not a different calculation — it is a different set of known
     * facts. At submission, the Maker has not yet completed the missing factors, so
     * they are absent. At Maker completion, they are present.
     *
     * <p>That difference shows up in the engine as the MISSING factors: the engine
     * weighs the factors it is given and reports the ones it was not. It is not a
     * different denominator and it is not a different grade rule — it is the same
     * formula over a different set of facts.
     *
     * @param clientId         the tenant
     * @param sessionId        the KYC session the case belongs to
     * @param measuredFactors  the factors that have been measured, by code
     * @return the factor values, in the order the engine will weigh them
     */
    public List<RiskFactorValue> assemble(UUID clientId,
                                           UUID sessionId,
                                           MeasuredFactors measuredFactors) {
        List<RiskFactorValue> values = new ArrayList<>();

        // THE SCENARIO #15 FACTOR.
        //
        // A critical-field correction is a risk signal in its own right, and it is
        // supplied at 1.0 — its maximum. A factor measured at 1.0 is the most
        // concerning value it can hold, so the weight decides how much of the score
        // it carries.
        //
        // The corrected value is NOT what is scored. The ORIGINAL read is what the
        // risk scoring sees, per scenario #15; the correction is what tells us the
        // customer disagreed with what the document said.
        if (correctionSource.hasCriticalCorrection(clientId, sessionId)) {
            values.add(new RiskFactorValue(FACTOR_CRITICAL_FIELD_CORRECTED, 1.0));
        }

        // The factors the pipeline has measured. A factor that has not been measured
        // is NOT supplied — supplying it at 0.0 would say "measured, and it was
        // fine", which is a different fact from "not measured yet". The engine
        // reports the difference as a missing factor.
        values.addAll(measuredFactors.asFactorValues());

        return values;
    }

    /**
     * The factors that have been measured, and their values.
     *
     * <p>A small holder rather than a map, so the assembler cannot accidentally
     * iterate a map in an order that varies — the engine sorts by factor code itself,
     * but the assembler should not hand it an unordered collection.
     *
     * @param nameMismatch        the customer's name against the document, 0..1
     * @param faceMatchLow        the face match being below threshold, 0..1
     * @param documentQualityFailed the document failing its quality check, 0..1
     * @param screeningHit        a screening provider returning a hit, 0..1
     */
    public record MeasuredFactors(Double nameMismatch,
                                  Double faceMatchLow,
                                  Double documentQualityFailed,
                                  Double screeningHit) {

        /**
         * The measured factors, as factor values, skipping the ones that were not
         * measured.
         *
         * <p>A {@code null} means "not measured". A {@code null} is NOT the same as
         * {@code 0.0}: a factor measured at 0.0 was measured and found benign, while a
         * factor that was not measured is not a fact at all.
         */
        public List<RiskFactorValue> asFactorValues() {
            List<RiskFactorValue> values = new ArrayList<>();
            addIfMeasured(values, FACTOR_NAME_MISMATCH, nameMismatch);
            addIfMeasured(values, FACTOR_FACE_MATCH_LOW, faceMatchLow);
            addIfMeasured(values, FACTOR_DOCUMENT_QUALITY_FAILED, documentQualityFailed);
            addIfMeasured(values, FACTOR_SCREENING_HIT, screeningHit);
            return values;
        }

        private static void addIfMeasured(List<RiskFactorValue> values,
                                           String factorCode,
                                           Double value) {
            if (value != null) {
                values.add(new RiskFactorValue(factorCode, value));
            }
        }
    }
}
