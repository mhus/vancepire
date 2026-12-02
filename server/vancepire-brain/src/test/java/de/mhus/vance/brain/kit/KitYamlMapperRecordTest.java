package de.mhus.vance.brain.kit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.mhus.vance.api.kit.KitArtefactDto;
import de.mhus.vance.api.kit.KitArtefactsDto;
import de.mhus.vance.api.kit.KitConfigDto;
import de.mhus.vance.api.kit.KitDescriptorDto;
import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.api.kit.KitInstalledRecordDto;
import de.mhus.vance.api.kit.KitMetadataDto;
import de.mhus.vance.api.kit.KitOriginDto;
import de.mhus.vance.api.kit.KitPolicyAction;
import de.mhus.vance.api.kit.KitPolicyDto;
import de.mhus.vance.api.kit.KitPolicyRuleDto;
import de.mhus.vance.api.kit.KitSignatureStatus;
import de.mhus.vance.shared.kit.KitException;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * YAML mapping of the install record and the user config document —
 * spec: {@code planning/kit-installed-multi.md} §4.
 */
class KitYamlMapperRecordTest {

    // ── install record ───────────────────────────────────────────────

    @Test
    void installedRecord_roundTrips() {
        KitInstalledRecordDto original = KitInstalledRecordDto.builder()
                .id("kernel-security-a4f32b")
                .kit(KitMetadataDto.builder()
                        .name("kernel-security")
                        .description("Kernel research")
                        .version("1.2.0")
                        .build())
                .origin(KitOriginDto.builder()
                        .url("https://github.com/mhus/vance-kits.git")
                        .path("kernel-security")
                        .branch("main")
                        .commit("a4f32b1")
                        .installedAt(Instant.parse("2026-08-17T10:00:00Z"))
                        .installedBy("jane@example.com")
                        .build())
                .descriptor(KitDescriptorDto.builder()
                        .name("kernel-security")
                        .description("Kernel research")
                        .inherits(List.of(KitInheritDto.builder()
                                .url("https://github.com/mhus/vance-kits.git")
                                .path("c-development")
                                .branch("main")
                                .build()))
                        .build())
                .artefacts(KitArtefactsDto.builder()
                        .documents(List.of(KitArtefactDto.builder()
                                .id("skills/cve/SKILL.md")
                                .hash("sha256:1f0c")
                                .layer("kernel-security")
                                .build()))
                        .settings(List.of(KitArtefactDto.builder()
                                .id("ai.alias.default.analyze")
                                .hash("sha256:44de")
                                .layer("c-development")
                                .build()))
                        .build())
                .hasEncryptedSecrets(true)
                .build();

        KitInstalledRecordDto parsed = KitYamlMapper.parseInstalledRecord(KitYamlMapper.writeInstalledRecord(original));

        assertThat(parsed.getId()).isEqualTo("kernel-security-a4f32b");
        assertThat(parsed.getKit().getVersion()).isEqualTo("1.2.0");
        assertThat(parsed.getOrigin().getCommit()).isEqualTo("a4f32b1");
        assertThat(parsed.getOrigin().getInstalledAt()).isEqualTo(Instant.parse("2026-08-17T10:00:00Z"));
        assertThat(parsed.getDescriptor().getInherits()).hasSize(1);
        assertThat(parsed.getDescriptor().getInherits().get(0).getPath()).isEqualTo("c-development");
        assertThat(parsed.getArtefacts().getDocuments()).hasSize(1);
        assertThat(parsed.getArtefacts().getDocuments().get(0).getLayer()).isEqualTo("kernel-security");
        assertThat(parsed.getArtefacts().getSettings().get(0).getId()).isEqualTo("ai.alias.default.analyze");
        assertThat(parsed.getArtefacts().getSettings().get(0).getLayer()).isEqualTo("c-development");
        assertThat(parsed.isHasEncryptedSecrets()).isTrue();
    }

    @Test
    void installedRecord_signatureStatusAndSource_roundTrip() {
        KitInstalledRecordDto original = minimalRecord();
        original.setSignatureStatus(KitSignatureStatus.VERIFIED);
        original.setSourceId("vancepire-library");

        KitInstalledRecordDto parsed = KitYamlMapper.parseInstalledRecord(KitYamlMapper.writeInstalledRecord(original));

        assertThat(parsed.getSignatureStatus()).isEqualTo(KitSignatureStatus.VERIFIED);
        assertThat(parsed.getSourceId()).isEqualTo("vancepire-library");
    }

    @Test
    void installedRecord_unknownSignatureStatus_isTreatedAsAbsent() {
        // A value we cannot interpret says nothing; failing the parse would
        // hide an installed kit from its owner over a cosmetic field.
        String yaml = KitYamlMapper.writeInstalledRecord(minimalRecord()) + "signatureStatus: from-the-future\n";
        assertThat(KitYamlMapper.parseInstalledRecord(yaml).getSignatureStatus())
                .isNull();
    }

    @Test
    void installedRecord_documentsUsePathKey_settingsUseKeyKey() {
        // The YAML should read like what it describes, not like a generic
        // id list — this is a file people open in the document editor.
        String yaml = KitYamlMapper.writeInstalledRecord(minimalRecord());
        assertThat(yaml).contains("- path: onboarding.md");
        assertThat(yaml).contains("- key: tracing.llm");
    }

    @Test
    void installedRecord_withoutId_isRejected() {
        // A record without an id cannot be addressed for update or
        // uninstall — tolerating it would create an entry nobody can remove.
        String yaml = """
                kit:
                  name: k
                  description: d
                origin:
                  url: file:///x
                """;
        assertThatThrownBy(() -> KitYamlMapper.parseInstalledRecord(yaml))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("id");
    }

    @Test
    void installedRecord_withoutOrigin_isRejected() {
        String yaml = """
                id: k-abc123
                kit:
                  name: k
                  description: d
                """;
        assertThatThrownBy(() -> KitYamlMapper.parseInstalledRecord(yaml))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("origin");
    }

    // ── config document ──────────────────────────────────────────────

    @Test
    void config_absentPolicy_leavesItUnset() {
        // Null means "the user has no opinion", which is what lets the
        // kit author's suggested policy through. Defaulting it here would
        // silence every suggestion a kit ever ships.
        KitConfigDto config = KitYamlMapper.parseConfig("sortIndex: 20\n");
        assertThat(config.getSortIndex()).isEqualTo(20);
        assertThat(config.getPolicy()).isNull();
    }

    @Test
    void config_explicitKeep_isNotTheSameAsAbsent() {
        // Written out, `keep` is a decision and overrides the kit's suggestion.
        KitConfigDto config = KitYamlMapper.parseConfig("policy: keep\n");
        assertThat(config.getPolicy()).isNotNull();
        assertThat(config.getPolicy().getDefaultAction()).isEqualTo(KitPolicyAction.KEEP);
    }

    @Test
    void config_scalarShorthand_expandsToDefaultAction() {
        KitConfigDto config = KitYamlMapper.parseConfig("policy: overwrite\n");
        assertThat(config.getPolicy().getDefaultAction()).isEqualTo(KitPolicyAction.OVERWRITE);
        assertThat(config.getPolicy().getRules()).isEmpty();
        assertThat(config.getSortIndex()).isNull();
    }

    @Test
    void config_fullPolicy_parsesRulesInOrder() {
        KitConfigDto config = KitYamlMapper.parseConfig("""
                policy:
                  default: overwrite
                  rules:
                    - document: "recipes/*.yaml"
                      action: keep
                    - setting: "ai.alias.*"
                      action: ignore
                """);
        assertThat(config.getPolicy().getDefaultAction()).isEqualTo(KitPolicyAction.OVERWRITE);
        assertThat(config.getPolicy().getRules()).hasSize(2);
        assertThat(config.getPolicy().getRules().get(0).getDocument()).isEqualTo("recipes/*.yaml");
        assertThat(config.getPolicy().getRules().get(1).getSetting()).isEqualTo("ai.alias.*");
        assertThat(config.getPolicy().getRules().get(1).getAction()).isEqualTo(KitPolicyAction.IGNORE);
    }

    @Test
    void config_absentOverwriteSecrets_meansNo() {
        KitConfigDto config = KitYamlMapper.parseConfig("policy: overwrite\n");
        assertThat(config.getOverwriteSecrets()).isNull();
    }

    @Test
    void config_overwriteSecrets_isParsed() {
        assertThat(KitYamlMapper.parseConfig("overwriteSecrets: true\n").getOverwriteSecrets())
                .isTrue();
        assertThat(KitYamlMapper.parseConfig("overwriteSecrets: false\n").getOverwriteSecrets())
                .isFalse();
    }

    @Test
    void config_overwriteSecretsWithAnUnreadableValue_isRejected() {
        // Refused rather than read as false: the value the author wrote means
        // something to them, and the safe-looking direction would silently be
        // the one they were trying to turn off.
        assertThatThrownBy(() -> KitYamlMapper.parseConfig("overwriteSecrets: sometimes\n"))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("overwriteSecrets must be true or false");
    }

    @Test
    void config_overwriteSecretsFalse_survivesARoundTrip() {
        // An explicit "no" is a decision. Dropping it on write would lose the
        // difference between "decided against" and "never considered".
        String yaml = KitYamlMapper.writeConfig(
                KitConfigDto.builder().overwriteSecrets(false).build());
        assertThat(KitYamlMapper.parseConfig(yaml).getOverwriteSecrets()).isFalse();
    }

    @Test
    void config_ruleWithBothNamespaces_isRejected() {
        assertThatThrownBy(() -> KitYamlMapper.parseConfig("""
                policy:
                  rules:
                    - document: "a.md"
                      setting: "b"
                      action: keep
                """))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("exactly one");
    }

    @Test
    void config_ruleWithNeitherNamespace_isRejected() {
        assertThatThrownBy(() -> KitYamlMapper.parseConfig("""
                policy:
                  rules:
                    - action: keep
                """))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("exactly one");
    }

    @Test
    void config_unknownAction_namesTheOffendingValue() {
        // This is the one kit file a human edits by hand — the error has
        // to say what was wrong, not just that something was.
        assertThatThrownBy(() -> KitYamlMapper.parseConfig("policy: replace\n"))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("replace")
                .hasMessageContaining("keep");
    }

    @Test
    void config_mergeAction_isAccepted() {
        assertThat(KitYamlMapper.parseConfig("policy: merge\n").getPolicy().getDefaultAction())
                .isEqualTo(KitPolicyAction.MERGE);
    }

    @Test
    void descriptor_suggestedPolicy_roundTrips() {
        // A kit author may ship a recommendation; it uses the very same
        // grammar as the user's own config.
        String yaml = """
                name: kernel-security
                description: Kernel research
                policy:
                  default: keep
                  rules:
                    - setting: "ai.alias.*"
                      action: ignore
                """;
        KitDescriptorDto parsed = KitYamlMapper.parseDescriptor(yaml);
        assertThat(parsed.getPolicy()).isNotNull();
        assertThat(parsed.getPolicy().getDefaultAction()).isEqualTo(KitPolicyAction.KEEP);
        assertThat(parsed.getPolicy().getRules()).hasSize(1);
        assertThat(parsed.getPolicy().getRules().get(0).getSetting()).isEqualTo("ai.alias.*");

        KitDescriptorDto reparsed = KitYamlMapper.parseDescriptor(KitYamlMapper.writeDescriptor(parsed));
        assertThat(reparsed.getPolicy().getRules().get(0).getAction()).isEqualTo(KitPolicyAction.IGNORE);
    }

    @Test
    void descriptor_vendorAndLicence_roundTrip() {
        String yaml = """
                name: kernel-security
                description: Kernel research
                vendor: Acme Security GmbH
                license: proprietary
                homepage: https://acme.example/kits/kernel-security
                """;
        KitDescriptorDto parsed = KitYamlMapper.parseDescriptor(yaml);
        assertThat(parsed.getVendor()).isEqualTo("Acme Security GmbH");
        assertThat(parsed.getLicense()).isEqualTo("proprietary");
        assertThat(parsed.getHomepage()).isEqualTo("https://acme.example/kits/kernel-security");

        KitDescriptorDto reparsed = KitYamlMapper.parseDescriptor(KitYamlMapper.writeDescriptor(parsed));
        assertThat(reparsed.getVendor()).isEqualTo("Acme Security GmbH");
    }

    @Test
    void descriptor_deliveryFields_roundTrip() {
        // Written by the shop, not the author — but parsed everywhere, so a
        // purchased kit that gets re-imported from a checkout keeps its trail.
        String yaml = """
                name: kernel-security
                description: Kernel research
                licensedTo: acme-tenant
                purchaseId: pur_7f3a
                licenseExpiresAt: 2027-01-31T00:00:00Z
                """;
        KitDescriptorDto parsed = KitYamlMapper.parseDescriptor(yaml);
        assertThat(parsed.getLicensedTo()).isEqualTo("acme-tenant");
        assertThat(parsed.getPurchaseId()).isEqualTo("pur_7f3a");
        assertThat(parsed.getLicenseExpiresAt()).isEqualTo(Instant.parse("2027-01-31T00:00:00Z"));

        KitDescriptorDto reparsed = KitYamlMapper.parseDescriptor(KitYamlMapper.writeDescriptor(parsed));
        assertThat(reparsed.getLicenseExpiresAt()).isEqualTo(Instant.parse("2027-01-31T00:00:00Z"));
    }

    @Test
    void descriptor_withoutTheNewFields_leavesThemNull() {
        // Absent must stay absent: an empty string in `vendor` would render
        // as a vendor line in the UI for every kit that never named one.
        KitDescriptorDto parsed = KitYamlMapper.parseDescriptor("""
                name: plain
                description: a kit that names nobody
                """);
        assertThat(parsed.getVendor()).isNull();
        assertThat(parsed.getLicense()).isNull();
        assertThat(parsed.getLicensedTo()).isNull();
        assertThat(parsed.getLicenseExpiresAt()).isNull();
        assertThat(KitYamlMapper.writeDescriptor(parsed))
                .doesNotContain("vendor")
                .doesNotContain("license");
    }

    @Test
    void descriptor_withoutPolicy_leavesItUnset() {
        // Absent means "no opinion" — which is different from "keep", and
        // the cascade relies on telling those apart.
        KitDescriptorDto parsed = KitYamlMapper.parseDescriptor("""
                name: plain
                description: no opinion on updates
                """);
        assertThat(parsed.getPolicy()).isNull();
    }

    @Test
    void config_nonNumericSortIndex_isRejected() {
        assertThatThrownBy(() -> KitYamlMapper.parseConfig("sortIndex: last\n"))
                .isInstanceOf(KitException.class)
                .hasMessageContaining("sortIndex");
    }

    @Test
    void config_roundTripsThroughShorthandAndFullForm() {
        KitConfigDto shorthand = KitConfigDto.builder()
                .policy(KitPolicyDto.builder()
                        .defaultAction(KitPolicyAction.IGNORE)
                        .build())
                .build();
        assertThat(KitYamlMapper.parseConfig(KitYamlMapper.writeConfig(shorthand))
                        .getPolicy()
                        .getDefaultAction())
                .isEqualTo(KitPolicyAction.IGNORE);

        KitConfigDto full = KitConfigDto.builder()
                .sortIndex(30)
                .policy(KitPolicyDto.builder()
                        .defaultAction(KitPolicyAction.OVERWRITE)
                        .rules(List.of(KitPolicyRuleDto.builder()
                                .document("recipes/*.yaml")
                                .action(KitPolicyAction.KEEP)
                                .build()))
                        .build())
                .build();
        KitConfigDto parsed = KitYamlMapper.parseConfig(KitYamlMapper.writeConfig(full));
        assertThat(parsed.getSortIndex()).isEqualTo(30);
        assertThat(parsed.getPolicy().getRules()).hasSize(1);
        assertThat(parsed.getPolicy().getRules().get(0).getAction()).isEqualTo(KitPolicyAction.KEEP);
    }

    private static KitInstalledRecordDto minimalRecord() {
        return KitInstalledRecordDto.builder()
                .id("k-abc123")
                .kit(KitMetadataDto.builder().name("k").description("d").build())
                .origin(KitOriginDto.builder().url("file:///x").build())
                .artefacts(KitArtefactsDto.builder()
                        .documents(List.of(KitArtefactDto.builder()
                                .id("onboarding.md")
                                .hash("sha256:aa")
                                .layer("k")
                                .build()))
                        .settings(List.of(KitArtefactDto.builder()
                                .id("tracing.llm")
                                .hash("sha256:bb")
                                .layer("k")
                                .build()))
                        .build())
                .build();
    }
}
