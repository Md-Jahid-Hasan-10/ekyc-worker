package com.ekyc.worker.document;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.contracts.config.CaptureQualityConfig;
import com.ekyc.contracts.domain.ReasonCode;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The server-side quality gate's tests.
 *
 * <p><strong>WHY THE THRESHOLDS ARE NOT RESTATED HERE.</strong> Because the point of
 * task 8.13 is that the server and the browser share ONE set of numbers. A test that
 * hard-coded {@code 45.0} would pass even if the shared contract changed, and would then
 * be asserting a threshold the product no longer uses. So the tests read the thresholds
 * from {@link CaptureQualityConfig} and compare the MEASUREMENT against them — which is
 * what actually matters.
 *
 * <p><strong>WHY THE FIXTURES ARE SYNTHETIC.</strong> MASTER.md's task 8.16: "Unit tests
 * on SYNTHETIC fixtures — generate them in the test, do not commit binary images." A
 * committed image is a file nobody can diff, so a change to it is invisible. See
 * {@link CaptureFixtures} for why each fixture isolates one defect.
 *
 * <p><strong>WHY THE REASONS ARE ASSERTED SPECIFICALLY.</strong> Because the specific
 * reason is what the customer is shown. A gate that returned a generic "bad image" for
 * every failure would satisfy a test that only checked {@code passed == false}, and would
 * tell the customer nothing they can act on. So every test here asserts the reason, and
 * a metric that starts failing for the wrong reason is caught.
 */
class QualityGateTest {

    private final CaptureQualityConfig thresholds = CaptureQualityConfig.load();

    private final QualityGate gate = new QualityGate(thresholds);

    // ---------------------------------------------------------------------
    // The good capture.
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the good capture")
    class TheGoodCapture {

        @Test
        @DisplayName("passes")
        void passes() {
            QualityGate.Assessment assessment =
                    gate.assessImage(CaptureFixtures.draw(CaptureFixtures.Options.clean()));

            assertThat(assessment.passed()).isTrue();
            assertThat(assessment.reason()).isNull();
        }

        @Test
        @DisplayName("has no reason code, because it was not refused")
        void hasNoReasonCode() {
            QualityGate.Assessment assessment =
                    gate.assessImage(CaptureFixtures.draw(CaptureFixtures.Options.clean()));

            // The reason code is the bank's stable identifier for a REFUSAL. A capture
            // that passed must not carry one, because a customer who sees
            // DOCUMENT_QUALITY_FAILED on a capture the server accepted would be
            // confused, and a bank reading the code would count a false rejection.
            assertThat(assessment.reasonCode()).isNull();
        }

        @Test
        @DisplayName("measures a sharpness above the threshold")
        void measuresSharpnessAboveTheThreshold() {
            QualityGate.Assessment assessment =
                    gate.assessImage(CaptureFixtures.draw(CaptureFixtures.Options.clean()));

            assertThat(assessment.sharpness()).isGreaterThan(thresholds.blur().minVariance());
        }

        @Test
        @DisplayName("measures a glare ratio below the threshold")
        void measuresGlareBelowTheThreshold() {
            QualityGate.Assessment assessment =
                    gate.assessImage(CaptureFixtures.draw(CaptureFixtures.Options.clean()));

            assertThat(assessment.glareRatio()).isLessThan(thresholds.glare().maxRatio());
        }

        @Test
        @DisplayName("measures an exposure inside the bounds")
        void measuresExposureInsideTheBounds() {
            QualityGate.Assessment assessment =
                    gate.assessImage(CaptureFixtures.draw(CaptureFixtures.Options.clean()));

            assertThat(assessment.meanExposure()).isGreaterThan(thresholds.exposure().minMean());
            assertThat(assessment.meanExposure()).isLessThan(thresholds.exposure().maxMean());
            assertThat(assessment.contrastRatio())
                    .isGreaterThan(thresholds.exposure().minContrastRatio());
        }

        @Test
        @DisplayName("detects the document")
        void detectsTheDocument() {
            QualityGate.Assessment assessment =
                    gate.assessImage(CaptureFixtures.draw(CaptureFixtures.Options.clean()));

            assertThat(assessment.documentDetected()).isTrue();
        }

        @Test
        @DisplayName("a document photographed at an angle still passes")
        void anAngledDocumentStillPasses() {
            // The phone is held at an angle. A gate that only accepted a square-on
            // document would reject most real captures.
            QualityGate.Assessment assessment =
                    gate.assessImage(CaptureFixtures.draw(CaptureFixtures.Options.angled(8)));

            assertThat(assessment.passed()).isTrue();
        }
    }

    // ---------------------------------------------------------------------
    // Each defect.
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the blurred document")
    class TheBlurredDocument {

        @Test
        @DisplayName("is refused, and says WHY")
        void isRefusedWithTheBlurryReason() {
            QualityGate.Assessment assessment =
                    gate.assessImage(CaptureFixtures.draw(CaptureFixtures.Options.blurred(6)));

            assertThat(assessment.passed()).isFalse();
            assertThat(assessment.reason())
                    .isEqualTo(QualityGate.QualityFailureReason.BLURRY);
        }

        @Test
        @DisplayName("carries the DOCUMENT_QUALITY_FAILED reason code")
        void carriesTheUmbrellaReasonCode() {
            QualityGate.Assessment assessment =
                    gate.assessImage(CaptureFixtures.draw(CaptureFixtures.Options.blurred(6)));

            assertThat(assessment.reasonCode()).isEqualTo(ReasonCode.DOCUMENT_QUALITY_FAILED);
        }

        @Test
        @DisplayName("measures a sharpness below the threshold")
        void measuresSharpnessBelowTheThreshold() {
            QualityGate.Assessment assessment =
                    gate.assessImage(CaptureFixtures.draw(CaptureFixtures.Options.blurred(6)));

            assertThat(assessment.sharpness()).isLessThan(thresholds.blur().minVariance());
        }
    }

    @Nested
    @DisplayName("the glared document")
    class TheGlaredDocument {

        @Test
        @DisplayName("is refused, and says WHY")
        void isRefusedWithTheGlareReason() {
            QualityGate.Assessment assessment =
                    gate.assessImage(CaptureFixtures.draw(CaptureFixtures.Options.withGlare()));

            assertThat(assessment.passed()).isFalse();
            assertThat(assessment.reason()).isEqualTo(QualityGate.QualityFailureReason.GLARE);
        }

        @Test
        @DisplayName("measures a glare ratio above the threshold")
        void measuresGlareAboveTheThreshold() {
            QualityGate.Assessment assessment =
                    gate.assessImage(CaptureFixtures.draw(CaptureFixtures.Options.withGlare()));

            assertThat(assessment.glareRatio()).isGreaterThan(thresholds.glare().maxRatio());
        }
    }

    @Nested
    @DisplayName("the too-dark document")
    class TheTooDarkDocument {

        @Test
        @DisplayName("is refused, and says WHY")
        void isRefusedWithTheTooDarkReason() {
            QualityGate.Assessment assessment =
                    gate.assessImage(CaptureFixtures.draw(CaptureFixtures.Options.darkened(0.15)));

            assertThat(assessment.passed()).isFalse();
            assertThat(assessment.reason()).isEqualTo(QualityGate.QualityFailureReason.TOO_DARK);
        }

        @Test
        @DisplayName("measures a mean exposure below the threshold")
        void measuresMeanBelowTheThreshold() {
            QualityGate.Assessment assessment =
                    gate.assessImage(CaptureFixtures.draw(CaptureFixtures.Options.darkened(0.15)));

            assertThat(assessment.meanExposure()).isLessThan(thresholds.exposure().minMean());
        }
    }

    @Nested
    @DisplayName("the document cut off by the frame")
    class TheCutOffDocument {

        @Test
        @DisplayName("is refused, and says WHY")
        void isRefusedWithTheCutOffReason() {
            QualityGate.Assessment assessment =
                    gate.assessImage(CaptureFixtures.draw(CaptureFixtures.Options.cutOffAtEdge()));

            assertThat(assessment.passed()).isFalse();
            assertThat(assessment.reason())
                    .isEqualTo(QualityGate.QualityFailureReason.DOCUMENT_CUT_OFF);
        }

        @Test
        @DisplayName("is NOT caught by the corner check — that is why the border check exists")
        void isNotCaughtByTheCornerCheck() {
            // This test documents the trap that the border check exists to close. Every
            // corner of a cut-off document IS inside the PICTURE, so a check that looked
            // only at whether a corner falls outside the image would pass it. The
            // signal that catches it is the document's cut edge, which lies flat
            // against the frame.
            //
            // The bound here is the frame EDGE, not the inset. The gate's own check
            // uses the inset, and the inset is a second, weaker line of defence — but
            // the point of this test is that the corners alone do not tell you the
            // document is cut off.
            BufferedImage image = CaptureFixtures.draw(CaptureFixtures.Options.cutOffAtEdge());
            QualityGate.GrayImage gray = QualityGate.toGray(image);
            QualityGate.Quadrilateral document = QualityGate.detectDocument(gray,
                    thresholds.frame().cannyLowThreshold(),
                    thresholds.frame().cannyHighThreshold(),
                    thresholds.frame().minDocumentVertices());

            assertThat(document).isNotNull();

            boolean anyCornerOutside = document.corners().stream()
                    .anyMatch(corner -> corner.x() < 0
                            || corner.y() < 0
                            || corner.x() > gray.width() - 1
                            || corner.y() > gray.height() - 1);

            assertThat(anyCornerOutside).isFalse();
        }

        @Test
        @DisplayName("its edge DOES run along the frame border — that is what catches it")
        void itsEdgeRunsAlongTheFrameBorder() {
            BufferedImage image = CaptureFixtures.draw(CaptureFixtures.Options.cutOffAtEdge());
            QualityGate.GrayImage gray = QualityGate.toGray(image);
            QualityGate.Quadrilateral document = QualityGate.detectDocument(gray,
                    thresholds.frame().cannyLowThreshold(),
                    thresholds.frame().cannyHighThreshold(),
                    thresholds.frame().minDocumentVertices());

            assertThat(document).isNotNull();

            // The border check is the one that has to fire, and it is the one the
            // browser's equivalent test asserts too.
            QualityGate gateUnderTest = new QualityGate(thresholds);
            assertThat(gateUnderTest.runsAlongFrameBorder(document.corners(), gray)).isTrue();
        }
    }

    @Nested
    @DisplayName("the blank card")
    class TheBlankCard {

        @Test
        @DisplayName("is refused, and says WHY")
        void isRefusedWithTheLowContrastReason() {
            QualityGate.Assessment assessment = gate.assessImage(
                    CaptureFixtures.draw(CaptureFixtures.Options.withoutDetail()));

            assertThat(assessment.passed()).isFalse();
            assertThat(assessment.reason())
                    .isEqualTo(QualityGate.QualityFailureReason.LOW_CONTRAST);
        }

        @Test
        @DisplayName("has a perfectly good mean exposure, which is why a mean-only check would pass it")
        void hasAGoodMeanExposure() {
            // This is the point of the contrast check. A photograph of a blank card is
            // well exposed — the mean is high and inside the bounds — and a mean-only
            // check would pass it, and the OCR would then read nothing.
            QualityGate.Assessment assessment = gate.assessImage(
                    CaptureFixtures.draw(CaptureFixtures.Options.withoutDetail()));

            assertThat(assessment.meanExposure()).isGreaterThan(thresholds.exposure().minMean());
            assertThat(assessment.contrastRatio())
                    .isLessThan(thresholds.exposure().minContrastRatio());
        }
    }

    // ---------------------------------------------------------------------
    // The file-level checks. These need no pixels, so they run first.
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the file checks")
    class TheFileChecks {

        @Test
        @DisplayName("an unsupported file type is refused")
        void anUnsupportedFileTypeIsRefused() {
            QualityGate.Assessment assessment = gate.assess(new byte[] {1, 2, 3}, "application/pdf");

            assertThat(assessment.passed()).isFalse();
            assertThat(assessment.reason())
                    .isEqualTo(QualityGate.QualityFailureReason.UNSUPPORTED_MIME_TYPE);
        }

        @Test
        @DisplayName("the reason names the type it was given")
        void theReasonNamesTheTypeItWasGiven() {
            QualityGate.Assessment assessment = gate.assess(new byte[] {1, 2, 3}, "application/pdf");

            // The customer is shown this. "The file's type is 'application/pdf'" tells
            // them what to change; "the file is not supported" does not.
            assertThat(assessment.detail()).contains("application/pdf");
        }

        @Test
        @DisplayName("a file that is not an image is refused")
        void aFileThatIsNotAnImageIsRefused() {
            QualityGate.Assessment assessment =
                    gate.assess("this is not a JPEG".getBytes(), "image/jpeg");

            assertThat(assessment.passed()).isFalse();
            assertThat(assessment.reason())
                    .isEqualTo(QualityGate.QualityFailureReason.UNREADABLE_IMAGE);
        }

        @Test
        @DisplayName("an empty file is refused")
        void anEmptyFileIsRefused() {
            QualityGate.Assessment assessment = gate.assess(new byte[0], "image/jpeg");

            assertThat(assessment.passed()).isFalse();
            assertThat(assessment.reason())
                    .isEqualTo(QualityGate.QualityFailureReason.UNREADABLE_IMAGE);
        }

        @Test
        @DisplayName("an image smaller than the readable size is refused")
        void anImageSmallerThanTheReadableSizeIsRefused() {
            BufferedImage tiny = new BufferedImage(
                    QualityGate.MIN_IMAGE_WIDTH_PX - 1, QualityGate.MIN_IMAGE_HEIGHT_PX,
                    BufferedImage.TYPE_INT_RGB);

            QualityGate.Assessment assessment = gate.assessImage(tiny);

            assertThat(assessment.passed()).isFalse();
            assertThat(assessment.reason())
                    .isEqualTo(QualityGate.QualityFailureReason.IMAGE_TOO_SMALL);
        }

        @Test
        @DisplayName("the reason names the size it was given")
        void theReasonNamesTheSizeItWasGiven() {
            BufferedImage tiny = new BufferedImage(
                    QualityGate.MIN_IMAGE_WIDTH_PX - 1, QualityGate.MIN_IMAGE_HEIGHT_PX,
                    BufferedImage.TYPE_INT_RGB);

            QualityGate.Assessment assessment = gate.assessImage(tiny);

            assertThat(assessment.detail())
                    .contains(String.valueOf(QualityGate.MIN_IMAGE_WIDTH_PX - 1))
                    .contains(String.valueOf(QualityGate.MIN_IMAGE_HEIGHT_PX));
        }

        @Test
        @DisplayName("a real JPEG of a good document passes the whole path")
        void aRealJpegOfAGoodDocumentPasses() throws IOException {
            // The byte-level path — encode, then decode — is the one the upload takes.
            // The fixture tests above go through assessImage, which skips the encoder
            // and the decoder entirely, so without this test the two would never be
            // exercised together.
            byte[] bytes = encodeJpeg(CaptureFixtures.draw(CaptureFixtures.Options.clean()));

            QualityGate.Assessment assessment = gate.assess(bytes, "image/jpeg");

            assertThat(assessment.passed()).isTrue();
        }

        @Test
        @DisplayName("a real JPEG of a blurry document is refused")
        void aRealJpegOfABlurryDocumentIsRefused() throws IOException {
            byte[] bytes = encodeJpeg(CaptureFixtures.draw(CaptureFixtures.Options.blurred(6)));

            QualityGate.Assessment assessment = gate.assess(bytes, "image/jpeg");

            assertThat(assessment.passed()).isFalse();
            assertThat(assessment.reason())
                    .isEqualTo(QualityGate.QualityFailureReason.BLURRY);
        }
    }

    // ---------------------------------------------------------------------
    // The shared thresholds. The whole point of task 8.13.
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the shared thresholds")
    class TheSharedThresholds {

        @Test
        @DisplayName("come from the contracts jar, not from local constants")
        void comeFromTheContractsJar() {
            // If the gate had its own copy of the numbers, this would be the moment the
            // two copies drifted. Reading the resource that the browser's mirror is
            // checked against is what makes that impossible.
            assertThat(thresholds.version()).isGreaterThanOrEqualTo(1);
            assertThat(thresholds.blur().minVariance()).isGreaterThan(0);
            assertThat(thresholds.glare().maxRatio()).isBetween(0.0, 1.0);
            assertThat(thresholds.exposure().minMean()).isLessThan(thresholds.exposure().maxMean());
            assertThat(thresholds.exposure().minContrastRatio()).isBetween(0.0, 1.0);
            assertThat(thresholds.frame().minDocumentVertices()).isGreaterThanOrEqualTo(4);
        }

        @Test
        @DisplayName("the gate refuses to start without them")
        void theGateRefusesToStartWithoutThresholds() {
            // A null threshold set would be a NullPointerException at the first
            // measurement — in production, on a customer's upload. The constructor
            // refuses it instead, at startup.
            org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class,
                    () -> new QualityGate(null));
        }
    }

    /**
     * Encodes an image as a JPEG.
     */
    private static byte[] encodeJpeg(BufferedImage image) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpg", out);
        return out.toByteArray();
    }
}
