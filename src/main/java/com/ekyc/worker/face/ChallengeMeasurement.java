package com.ekyc.worker.face;

/**
 * One challenge the client MEASURED.
 *
 * <p><strong>WHY THIS RECORD HAS NO "PASSED" FIELD.</strong> Because the client does
 * not decide. The browser compares consecutive frames and reports how much the frame
 * changed; whether that amount is enough to count as a blink is the PROVIDER's question,
 * because a threshold that is right for one camera and one lighting condition is wrong
 * for another.
 *
 * <p>A record with a {@code passed} field would put the decision back in the client's
 * hands — and the client is the party an attacker controls. The frontend is explicit
 * about this: it posts "what it MEASURED" and never "a verdict".
 *
 * <p><strong>WHY THE MOTION MAGNITUDE IS CARRIED AS A NUMBER AND NOT JUST A BOOLEAN.</strong>
 * Because a provider that gets only a boolean has been told the answer and cannot check
 * it. The magnitude is the EVIDENCE, and the boolean is a summary the client made for its
 * own display. A provider asked to judge the evidence needs the evidence.
 *
 * @param challenge     the challenge's name, e.g. {@code "BLINK"} or {@code "TURN_HEAD"}
 * @param motion        the measured change, normalised to 0..1
 * @param motionDetected the client's own summary of that measurement, for reference only —
 *                      the provider decides, and this value is not a verdict
 */
public record ChallengeMeasurement(String challenge,
                                   double motion,
                                   boolean motionDetected) {
}
