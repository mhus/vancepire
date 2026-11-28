package de.mhus.vance.benchmark;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Word-boundary matching is the whole reason this class exists rather
 * than a {@code String.contains} loop, and both directions of the old
 * bug are pinned here: {@code Java} scoring itself on a
 * {@code JavaScript} leaf, and {@code Go} matching inside {@code good}.
 */
class RequiredElementsTest {

    @Test
    void foundIn_countsOnlyWholeWords() {
        RequiredElements e = RequiredElements.of("Java", "Kotlin");

        // "Java" must not be credited by the JavaScript leaf.
        assertThat(e.foundIn("- JavaScript\n- Kotlin")).isEqualTo(1);
        assertThat(e.foundIn("- Java\n- Kotlin")).isEqualTo(2);
    }

    @Test
    void foundIn_shortTokenDoesNotMatchInsideAWord() {
        RequiredElements e = RequiredElements.of("Go");

        assertThat(e.foundIn("that is a good idea")).isZero();
        assertThat(e.foundIn("- Go")).isEqualTo(1);
    }

    @Test
    void foundIn_isCaseInsensitive() {
        // ER diagrams upper-case their entity names by convention.
        RequiredElements e = RequiredElements.of("Customer", "OrderLine");

        assertThat(e.foundIn("CUSTOMER ||--o{ ORDERLINE : has")).isEqualTo(2);
    }

    @Test
    void foundIn_punctuatedTokenKeepsWorking() {
        // The boundary is only asserted where a word character sits, so a
        // hyphenated or underscored token still matches.
        assertThat(RequiredElements.of("Auth-Server").foundIn("participant Auth-Server"))
                .isEqualTo(1);
        assertThat(RequiredElements.of("ORDER_LINE").foundIn("ORDER_LINE {"))
                .isEqualTo(1);
    }

    @Test
    void any_acceptsEitherSpelling() {
        RequiredElements e = RequiredElements.of("Checkout")
                .any("Warenkorb", "Cart", "Basket");

        assertThat(e.size()).isEqualTo(2);
        assertThat(e.foundIn("Checkout, Cart")).isEqualTo(2);
        assertThat(e.foundIn("Checkout, Warenkorb")).isEqualTo(2);
        assertThat(e.foundIn("Checkout only")).isEqualTo(1);
    }

    @Test
    void missingIn_labelsAnElementByItsFirstSpelling() {
        RequiredElements e = RequiredElements.of("Setup")
                .any("Domain-Intro", "Domain Intro");

        assertThat(e.missingIn("Setup only")).containsExactly("Domain-Intro");
    }

    @Test
    void describe_readsAsAFractionWithTheMissesNamed() {
        RequiredElements e = RequiredElements.of("A", "B", "C");

        assertThat(e.describe("A and B")).isEqualTo("2/3 (missing: C)");
        assertThat(e.describe("A B C")).isEqualTo("all 3 present");
    }

    @Test
    void foundIn_emptyHaystackFindsNothing() {
        assertThat(RequiredElements.of("A").foundIn("")).isZero();
    }

    @Test
    void foundIn_digitTokenMatchesAYearButNotALongerNumber() {
        RequiredElements e = RequiredElements.of("1991");

        assertThat(e.foundIn("1991 : WWW")).isEqualTo(1);
        assertThat(e.foundIn("19910 items")).isZero();
    }
}
