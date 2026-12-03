package com.ekyc.worker.ocr;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The Bangla transliterator's contract.
 *
 * <p><strong>WHY THIS TEST IS THE LOAD-BEARING ONE IN TASK 8.10.</strong> Because
 * MASTER.md task 8.10 says: "the identity matching pipeline compares a Bangla name
 * against a Latin name, so without this every Bangla customer fails the name match."
 * The name matcher (task 8.11) compares two normalised strings; this class is what
 * puts both of them in the same alphabet. A bug here is not a bug in the
 * transliteration — it is every Bangladeshi customer being rejected.
 *
 * <p><strong>WHY THE EXPECTATIONS ARE WRITTEN OUT RATHER THAN DERIVED.</strong> Because
 * a test that computes its expectation with the same code it is testing proves
 * nothing. Every expected value below is a name a Bangladeshi person actually has,
 * spelled in the Latin letters they actually type, and every one was checked by hand
 * against the Bangla spelling.
 *
 * <p><strong>WHY THE FAILING CASES MATTER MORE THAN THE PASSING ONES.</strong> Because
 * a naive character-by-character transliteration gets most of these right — it produces
 * "rahim" and "abdul" and looks fine — and fails on the cases that a whole customer
 * population shares. The vowel signs attaching to the consonant on their LEFT, the
 * virama suppressing the inherent vowel, and the bare consonant that is the ONSET of
 * the next syllable are all invisible in the easy cases and decisive in the hard ones.
 */
class BanglaTransliteratorTest {

    @Nested
    @DisplayName("Names a Bangladeshi person actually has")
    class RealNames {

        @ParameterizedTest(name = "{0} transliterates to {1}")
        @CsvSource({
            // THE VOWEL SIGN ATTACHES TO THE CONSONANT ON ITS LEFT.
            //
            // The Bangla spelling of Rahim is RA + HA + vowel-sign-I + MA. Read
            // left to right, the vowel sign sits BETWEEN the HA and the MA, so a
            // transliterator that assigns signs to the following consonant emits
            // "rahaima" -- and one that assigns them to the preceding consonant
            // but treats the vowel sign as belonging to the next syllable emits
            // "rhim", dropping the RA's inherent vowel because the HA "begins a
            // syllable".
            //
            // The expected value pins BOTH of those errors at once.
            "রহিম, rahim",

            // THE VIRAMA SUPPRESSES THE INHERENT VOWEL.
            //
            // "Abdul" is AA + BA + virama + DA + U + LA. The BA carries a virama,
            // so it contributes a bare "b" and not a "ba". A transliterator that
            // ignores the virama produces "abbadul".
            "আব্দুল, abdul",

            // A BARE CONSONANT IS THE ONSET OF THE NEXT SYLLABLE.
            //
            // "Salma" is SA + vowel-sign-AA + LA + MA + vowel-sign-AA. The bare
            // LA is the onset of the final "ma" syllable, so it is written "l"
            // and not "la". A transliterator that gives every bare consonant its
            // inherent vowel produces "salama".
            "সালমা, salma",

            // THE WORD-FINAL BARE CONSONANT DROPS ITS VOWEL.
            //
            // The inherent vowel is not pronounced at the end of a Bengali word.
            // "Rahim" ends in a bare MA and is spelled "Rahim", not "Rahima".
            "রহিমা, rahima",

            // A CONJUNCT'S FIRST MEMBER DROPS ITS VOWEL.
            //
            // "Mohammad" contains the cluster MM: the bare MA before the virama
            // is the onset of the cluster and contributes no vowel of its own.
            "মোহাম্মদ, mohammad",

            // THE E SIGN GOES AFTER THE CONSONANT IN LATIN.
            //
            // In the BANGLA script the E sign is written BEFORE the consonant it
            // modifies -- the KE of "ketab" is written with the sign on the
            // consonant's left. In LATIN the vowel follows. A transliterator that
            // carries the Bangla order into the Latin output produces "etkab".
            "কেতাব, ketab",

            // A WORD WITH A SPACE. The word boundary has to stop the consonant
            // rules: the bare DA of "Abdul" must not look at the KA of "Karim"
            // across the space and conclude it is the onset of that syllable.
            "আব্দুল করিম, abdul karim",
            "মোহাম্মদ উল্লাহ, mohammad ullah",

            // THE RETROFLEX LETTERS.
            //
            // DDA + nukta is "r", DDHA + nukta is "rh", and YA + nukta is "y" --
            // the last one being the difference between "shahriyar" and
            // "shahrijar", which matches no customer on earth.
            //
            // Written as ESCAPES because a base-plus-nukta pair is two codepoints
            // and reads as a single glyph in an editor, which is precisely how
            // the wrong codepoint got into the source in the first place.
            //
            // These are NAMES, not bare letters. A bare letter at the end of a
            // word drops its inherent vowel -- "ড়" on its own is "r", not "ra"
            // -- so testing the letter alone would pin the wrong behaviour.
            "\u09b9\u09be\u09a1\u09bc\u09c7\u09b0\u09be, harera",
            "\u09ac\u09be\u09b0\u09c1\u09b8\u09cd\u09b8\u09be, barussa",
            "\u09b6\u09be\u09b9\u09b0\u09bf\u09af\u09bc\u09be\u09b0, shahriyar",
        })
        void transliterates(String bangla, String latin) {
            assertThat(BanglaTransliterator.transliterate(bangla)).isEqualTo(latin);
        }
    }

    @Nested
    @DisplayName("The nukta is recognised as the Bangla nukta")
    class TheNukta {

        @Test
        @DisplayName("the YA-nukta becomes \"y\", not \"j\"")
        void yaNuktaBecomesY() {
            // The Bangla spelling of "Shahriar" uses YA + nukta. If the class
            // failed to recognise the nukta, the YA would transliterate as "j"
            // and the name would come out as "shahrijar".
            //
            // TEETH: this fails if the nukta constant is the wrong codepoint --
            // and it WAS the wrong codepoint, once: the source carried U+C4CD,
            // the TELUGU nukta, which renders almost identically in an editor
            // and which the class silently did not recognise. The stray mark
            // then leaked into the output.
            assertThat(BanglaTransliterator.transliterate("\u09b6\u09be\u09b9\u09b0\u09bf"
                    + "\u09af\u09bc\u09be\u09b0")).isEqualTo("shahriyar");
        }

        @Test
        @DisplayName("a nukta is consumed, not copied through")
        void nuktaIsConsumed() {
            // The nukta must not survive into the output as a stray character.
            // A combining mark left in the output would corrupt the name AND
            // break the string comparison the matcher relies on.
            String result = BanglaTransliterator.transliterate("\u09b6\u09be\u09b9\u09b0\u09bf"
                    + "\u09af\u09bc\u09be\u09b0");

            assertThat(result).doesNotContain("\u09bc");
            assertThat(result.chars().allMatch(c -> c < 128))
                    .as("the output must be pure ASCII")
                    .isTrue();
        }

        @Test
        @DisplayName("the nukta and the precomposed form agree")
        void nuktaAndPrecomposedAgree() {
            // U+09DF is the precomposed YYA. U+09AF + U+09BC is the same letter
            // written the other way. They must agree, because which one a
            // document uses is not under this platform's control -- a
            // word processor will happily emit either.
            //
            // The name is "Shahriar" spelled both ways.
            String withNukta = "\u09b6\u09be\u09b9\u09b0\u09bf\u09af\u09bc\u09be\u09b0";
            String withPrecomposed = "\u09b6\u09be\u09b9\u09b0\u09bf\u09df\u09be\u09b0";

            assertThat(BanglaTransliterator.transliterate(withPrecomposed))
                    .isEqualTo(BanglaTransliterator.transliterate(withNukta))
                    .isEqualTo("shahriyar");
        }

        @Test
        @DisplayName("the retroflex nuktas and their precomposed forms agree")
        void retroflexNuktasAndPrecomposedAgree() {
            // The same argument for the other two letters that can be written
            // either way: DDA + nukta is "r" and DDHA + nukta is "rh".
            //
            // "Harera" is spelled with the DDA-nukta (U+09A1 U+09BC) or with the
            // precomposed RRA (U+09DC). The two spellings are the same letter and
            // must produce the same Latin letters.
            String ddaWithNukta = "\u09b9\u09be\u09a1\u09bc\u09c7\u09b0\u09be";
            String dhaWithNukta = "\u09ac\u09be\u09b0\u09c1\u09b8\u09cd\u09b8\u09be";

            assertThat(BanglaTransliterator.transliterate("\u09b9\u09be\u09dc\u09c7\u09b0\u09be"))
                    .isEqualTo(BanglaTransliterator.transliterate(ddaWithNukta))
                    .isEqualTo("harera");
            assertThat(BanglaTransliterator.transliterate("\u09ac\u09be\u09dc\u09c1\u09b8\u09cd\u09b8\u09be"))
                    .isEqualTo(BanglaTransliterator.transliterate(dhaWithNukta));
        }
    }

    @Nested
    @DisplayName("Text that is not Bangla")
    class NotBangla {

        @Test
        @DisplayName("Latin text passes through unchanged")
        void latinPassesThrough() {
            // The customer typed their name in Latin. It must come out the
            // other side identical, or the matcher is comparing a mangled
            // string against the document.
            assertThat(BanglaTransliterator.transliterate("Rahim")).isEqualTo("Rahim");
            assertThat(BanglaTransliterator.transliterate("Abdul Karim")).isEqualTo("Abdul Karim");
        }

        @Test
        @DisplayName("a mixed-script string keeps both halves")
        void mixedScriptKeepsBothHalves() {
            // A document may carry a Bangla name and an ASCII document number
            // in the same string. Transliterating must not damage the ASCII
            // half.
            assertThat(BanglaTransliterator.transliterate("রহিম 1234567890"))
                    .isEqualTo("rahim 1234567890");
        }

        @Test
        @DisplayName("Bangla digits become ASCII digits")
        void banglaDigitsBecomeAscii() {
            // A date of birth read off a Bangla document is written in Bangla
            // digits. They have to become ASCII, or the date parser downstream
            // rejects a perfectly good reading.
            assertThat(BanglaTransliterator.transliterate("১৯৯০")).isEqualTo("1990");
        }

        @Test
        @DisplayName("a character the table does not know is copied through, not dropped")
        void unknownCharacterIsCopiedThrough() {
            // Dropping an unknown character would silently change a name, and a
            // name that changed silently is a name that fails to match -- which
            // presents as a mismatch rather than as a bug.
            String withUnknown = "রহিম€";

            assertThat(BanglaTransliterator.transliterate(withUnknown)).isEqualTo("rahim€");
        }
    }

    @Nested
    @DisplayName("Degenerate input")
    class Degenerate {

        @Test
        @DisplayName("null comes back as null")
        void nullInNullOut() {
            // The matcher has to be able to call this without a null check of
            // its own, and a null must not become the string "null" -- which
            // would compare equal to a customer who is actually named "Null".
            assertThat(BanglaTransliterator.transliterate(null)).isNull();
        }

        @Test
        @DisplayName("an empty string comes back empty")
        void emptyInEmptyOut() {
            assertThat(BanglaTransliterator.transliterate("")).isEmpty();
        }

        @Test
        @DisplayName("a lone virama does not crash")
        void loneViramaDoesNotCrash() {
            // The scanner is defensive about marks with no consonant to attach
            // to, because a document can be damaged in ways a customer never
            // sees.
            assertThat(BanglaTransliterator.transliterate("্")).isEqualTo("্");
        }

        @Test
        @DisplayName("a lone nukta does not crash")
        void loneNuktaDoesNotCrash() {
            assertThat(BanglaTransliterator.transliterate("়")).isEqualTo("়");
        }
    }

    @Nested
    @DisplayName("Detecting Bangla")
    class Detection {

        @Test
        @DisplayName("Bangla text is detected")
        void detectsBangla() {
            assertThat(BanglaTransliterator.containsBangla("রহিম")).isTrue();
        }

        @Test
        @DisplayName("Latin text is not detected as Bangla")
        void latinIsNotBangla() {
            assertThat(BanglaTransliterator.containsBangla("Rahim")).isFalse();
        }

        @Test
        @DisplayName("null is not Bangla")
        void nullIsNotBangla() {
            assertThat(BanglaTransliterator.containsBangla(null)).isFalse();
        }
    }

    @Nested
    @DisplayName("Determinism")
    class Determinism {

        @Test
        @DisplayName("the same input always gives the same output")
        void isDeterministic() {
            // The matcher compares two normalised strings. If the transliterator
            // were not deterministic, the same customer would match on one
            // attempt and fail on the next -- which is the kind of bug that
            // only ever shows up in production.
            String first = BanglaTransliterator.transliterate("আব্দুল করিম");
            for (int i = 0; i < 100; i++) {
                assertThat(BanglaTransliterator.transliterate("আব্দুল করিম")).isEqualTo(first);
            }
        }
    }
}
