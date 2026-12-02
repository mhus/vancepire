package de.mhus.vance.shared.project;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.audit.AuditService;
import de.mhus.vance.shared.megadodo.MegadodoService;
import de.mhus.vance.shared.permission.PermissionService;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.mongodb.core.MongoTemplate;

/**
 * Only the tenant project is homeless. Every other project — the personal
 * hubs {@code _user_<login>} included — starts as {@link LifecycleType#AUTO}
 * and is placed through a lease.
 */
class ProjectServiceLifecycleTypeTest {

    private final ProjectRepository repository = mock(ProjectRepository.class);
    private final MongoTemplate mongoTemplate = mock(MongoTemplate.class);

    @SuppressWarnings("unchecked")
    private final ObjectProvider<PermissionService> permissions = mock(ObjectProvider.class);

    private final ProjectService service = new ProjectService(
            repository, mongoTemplate, mock(AuditService.class), mock(MegadodoService.class), permissions);

    @Test
    void create_tenantProject_isHomeless() {
        when(repository.save(any(ProjectDocument.class))).thenAnswer(inv -> inv.getArgument(0));

        ProjectDocument created =
                service.create("acme", ProjectService.TENANT_PROJECT_NAME, null, null, List.of(), ProjectKind.SYSTEM);

        assertThat(created.getLifecycleType()).isEqualTo(LifecycleType.HOMELESS);
    }

    @Test
    void create_userHub_isAutoLikeAnyProject() {
        when(repository.save(any(ProjectDocument.class))).thenAnswer(inv -> inv.getArgument(0));

        ProjectDocument created = service.create("acme", "_user_marvin", null, null, List.of(), ProjectKind.SYSTEM);

        assertThat(created.getLifecycleType()).isEqualTo(LifecycleType.AUTO);
    }

    @Test
    void isHomeless_onlyTheTenantProject() {
        assertThat(ProjectService.isHomeless("_tenant")).isTrue();
        assertThat(ProjectService.isHomeless("_user_marvin")).isFalse();
        assertThat(ProjectService.isHomeless("kunde-x")).isFalse();
        assertThat(ProjectService.isHomeless((String) null)).isFalse();
    }

    @Test
    void setLifecycleType_userHub_mayBePinnedEphemeral() {
        ProjectDocument hub = ProjectDocument.builder()
                .tenantId("acme")
                .name("_user_marvin")
                .kind(ProjectKind.SYSTEM)
                .lifecycleType(LifecycleType.AUTO)
                .build();
        when(repository.findByTenantIdAndName("acme", "_user_marvin")).thenReturn(Optional.of(hub));
        ProjectDocument updated = ProjectDocument.builder()
                .tenantId("acme")
                .name("_user_marvin")
                .kind(ProjectKind.SYSTEM)
                .lifecycleType(LifecycleType.EPHEMERAL)
                .build();
        when(mongoTemplate.findAndModify(
                        org.mockito.ArgumentMatchers.any(org.springframework.data.mongodb.core.query.Query.class),
                        org.mockito.ArgumentMatchers.any(
                                org.springframework.data.mongodb.core.query.UpdateDefinition.class),
                        org.mockito.ArgumentMatchers.any(
                                org.springframework.data.mongodb.core.FindAndModifyOptions.class),
                        org.mockito.ArgumentMatchers.eq(ProjectDocument.class)))
                .thenReturn(updated);

        assertThat(service.setLifecycleType("acme", "_user_marvin", LifecycleType.EPHEMERAL)
                        .getLifecycleType())
                .isEqualTo(LifecycleType.EPHEMERAL);
    }

    @Test
    void setLifecycleType_otherSystemProject_isRefused() {
        ProjectDocument system = ProjectDocument.builder()
                .tenantId("acme")
                .name("_vance_something")
                .kind(ProjectKind.SYSTEM)
                .lifecycleType(LifecycleType.AUTO)
                .build();
        when(repository.findByTenantIdAndName("acme", "_vance_something")).thenReturn(Optional.of(system));

        assertThatThrownBy(() -> service.setLifecycleType("acme", "_vance_something", LifecycleType.PERMANENT))
                .isInstanceOf(ProjectService.SystemProjectProtectedException.class);
    }
}
