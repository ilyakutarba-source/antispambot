package org.telegramantibot.spam;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.telegramantibot.spam.PolicyRules.Kind.*;
import static org.telegramantibot.spam.PolicyRules.Reaction.*;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PolicyRulesTest {
    @Test
    void checksHiddenInternationalMaskedAndRelatedDomainsWithoutFollowingLinks() {
        var deny = new PolicyRules.Rule(1, SUBDOMAINS, "spam.invalid", DELETE_MESSAGE, true);
        var allow = new PolicyRules.Rule(2, ALLOW_DOMAIN, "auto.spam.invalid", LOG_ONLY, true);
        var idn = new PolicyRules.Rule(3, DOMAIN, PolicyRules.domain("пример.рф"), LOG_ONLY, true);
        var rules = List.of(deny, allow, idn);
        assertThat(inspect("hxxps://ad.spam[.]invalid/a?query=test", List.of(), rules).matches()).containsExactly(deny);
        assertThat(inspect("Скрытая ссылка", List.of("https://пример.рф/путь"), rules).matches()).containsExactly(idn);
        assertThat(inspect("https://auto.spam.invalid/listing https://notspam.invalid", List.of(), rules).matches()).isEmpty();
        assertThat(inspect("https://bit.ly/xyz", List.of(), rules).suspicious()).isTrue();
        assertThat(inspect("https://parts.example/list/product?id=1", List.of(), rules).suspicious()).isFalse();
        assertThat(inspect("https://192.0.2.1/test http://[::1]:80/info", List.of("file:///etc/passwd"), rules).suspicious()).isTrue();
        assertThat(inspect("", List.of("file:///etc/passwd"), rules).links()).isFalse();
    }

    @Test
    void preciseUnicodeLiteralRulesAndPreviewAvoidRegexExecution() {
        var word = new PolicyRules.Rule(1, WORD, "казино", WARNING, true);
        var combined = new PolicyRules.Rule(2, PHRASE_LINK, "легкий доход", LOG_ONLY, true);
        var rules = List.of(word, combined);
        assertThat(inspect("КА​ЗИНО!", List.of(), rules).matches()).containsExactly(word);
        assertThat(inspect("казиновый", List.of(), rules).matches()).isEmpty();
        assertThat(inspect("ЛЕГКИЙ ДОХОД https://example.test/x", List.of(), rules).matches()).containsExactly(combined);
        assertThat(inspect("легкий доход", List.of(), rules).matches()).isEmpty();
        assertThat(PolicyRules.parse("ALLOW_DOMAIN DELETE_MESSAGE ПРИМЕР.РФ").reaction()).isEqualTo(LOG_ONLY);
        assertThatThrownBy(() -> PolicyRules.parse("REGEX LOG_ONLY (a+)+$")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PolicyRules.parse("WORD LOG_ONLY aa bb")).isInstanceOf(IllegalArgumentException.class);
    }

    private static PolicyRules.Result inspect(String text, List<String> entities, List<PolicyRules.Rule> rules) {
        return PolicyRules.evaluate(text, entities, rules, Set.of("spam.invalid"), true, true);
    }
}
