package com.edupulse.retrievalpre;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;

class TermDictionaryTest {

    @Test
    void keepsTheAcronymAndItsFullFormsInTheSameGroup() {
        var dictionary = new TermDictionary(new ClassPathResource("acronyms.yml"));
        var mfa = List.of("mfa", "multi-factor authentication", "multifactor authentication");

        assertThat(dictionary.expand("Check MFA and SSO")).containsExactly(
                List.of("Check"), mfa, List.of("and"), List.of("sso", "single sign-on"));
        assertThat(dictionary.expand("MULTI-FACTOR AUTHENTICATION"))
                .containsExactly(mfa);
        assertThat(dictionary.expand("review audit trail"))
                .containsExactly(List.of("review"), List.of("audit log", "audit trail"));
    }

    @Test
    void passesTheOriginalTextThroughWhenThereIsNoWholeTerm() {
        var dictionary = new TermDictionary(new ClassPathResource("acronyms.yml"));

        assertThat(dictionary.expand("Xmfa MFA2 mfa_enabled")).containsExactly(List.of("Xmfa MFA2 mfa_enabled"));
        assertThat(dictionary.expand("Where are the reports?")).containsExactly(List.of("Where are the reports?"));
    }

    @Test
    void loadsTermsFromAnExternalFile(@TempDir Path temp) throws Exception {
        Path file = temp.resolve("custom.yml");
        Files.writeString(file, "DPO:\n  - data protection officer\n");
        var dictionary = new TermDictionary(new FileSystemResource(file));

        assertThat(dictionary.expand("DPO"))
                .containsExactly(List.of("dpo", "data protection officer"));
    }
}
