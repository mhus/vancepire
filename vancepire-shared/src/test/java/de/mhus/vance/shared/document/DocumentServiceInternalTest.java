package de.mhus.vance.shared.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.storage.StorageService;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * An {@code internal} document belongs to its owner (an app) and is regenerated
 * from the owner's source: it is never versioned and the default project listing
 * does not return it.
 */
class DocumentServiceInternalTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "research";

    private DocumentRepository repository;
    private SettingService settingService;
    private DocumentService service;

    @BeforeEach
    void setUp() {
        repository = mock(DocumentRepository.class);
        settingService = mock(SettingService.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<de.mhus.vance.shared.permission.PermissionService> psp = mock(ObjectProvider.class);
        service = new DocumentService(
                repository,
                mock(StorageService.class),
                mock(MongoTemplate.class),
                mock(ResourcePatternResolver.class),
                mock(DocumentHeaderParser.class),
                mock(DocumentArchiveService.class),
                settingService,
                psp);
        ReflectionTestUtils.setField(service, "archiveEnabledDefault", true);
    }

    private static DocumentDocument doc(String path, boolean internal) {
        return DocumentDocument.builder()
                .tenantId(TENANT)
                .projectId(PROJECT)
                .path(path)
                .internal(internal ? Boolean.TRUE : null)
                .createdAt(Instant.now().minusSeconds(86400))
                .build();
    }

    @Test
    void archiveOnSave_isOffForInternalDocuments() {
        when(settingService.getBooleanValueCascade(anyString(), anyString(), isNull(), anyString(), anyBoolean()))
                .thenReturn(true);

        assertThat(service.shouldArchiveOnSave(doc("inbox/_index/INBOX.yaml", true)))
                .isFalse();
        // The same document without the flag is archived, so the flag is what turned it off.
        assertThat(service.shouldArchiveOnSave(doc("inbox/notes.md", false))).isTrue();
    }

    @Test
    void listByProject_skipsInternalDocuments() {
        DocumentDocument normal = doc("notes.md", false);
        DocumentDocument internal = doc("inbox/_index/INBOX.yaml", true);
        when(repository.findByTenantIdAndProjectIdAndStatus(any(), any(), any()))
                .thenReturn(List.of(normal, internal));

        assertThat(service.listByProject(TENANT, PROJECT)).containsExactly(normal);
    }

    @Test
    void isInternalDocument_readsAMissingFlagAsFalse() {
        assertThat(doc("a.md", false).isInternalDocument()).isFalse();
        assertThat(doc("a.md", true).isInternalDocument()).isTrue();
    }
}
