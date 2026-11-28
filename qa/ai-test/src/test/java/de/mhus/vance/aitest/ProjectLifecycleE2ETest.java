package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.shared.project.ProjectActualState;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.project.ProjectStatus;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end exercise of {@link ProjectLifecycleService}: bring → suspend → bring → close. Uses
 * direct Spring beans (no foot subprocess, no LLM) so the mechanics are verified without timing
 * dependencies on chat turns. Nothing project-local stays in the brain — files and commands live on
 * the runner — so the lifecycle is pure state: desired status and actual state.
 *
 * <p>Each test uses a unique project name so the cases don't interfere inside the shared brain
 * context.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class ProjectLifecycleE2ETest {

    private static final String TENANT = "acme";

    /** Group all closed projects need to be moved into. Seeded by BootstrapBrainService. */
    private static final String CLOSED_GROUP = "archived";

    @Autowired
    ProjectService projectService;

    @Autowired
    ProjectLifecycleService lifecycleService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @Test
    void bring_freshProject_isDesiredAndActuallyRunning() {
        String name = uniqueName("bring");
        projectService.create(TENANT, name, "bring test", null, List.of());

        ProjectDocument before =
                projectService.findByTenantAndName(TENANT, name).orElseThrow();
        assertThat(before.getStatus()).isEqualTo(ProjectStatus.INIT);
        assertThat(before.getActualState()).isEqualTo(ProjectActualState.STOPPED);

        ProjectDocument after = lifecycleService.bring(TENANT, name);

        assertThat(after.getStatus()).isEqualTo(ProjectStatus.RUNNING);
        assertThat(after.getActualState())
                .as("a brought project is recorded as actually running")
                .isEqualTo(ProjectActualState.RUNNING);
    }

    @Test
    void suspend_thenBring_stopsAndRestartsTheProject() {
        String name = uniqueName("suspend");
        projectService.create(TENANT, name, "suspend test", null, List.of());
        lifecycleService.bring(TENANT, name);

        ProjectDocument suspended = lifecycleService.suspend(TENANT, name);

        assertThat(suspended.getStatus()).isEqualTo(ProjectStatus.SUSPENDED);
        ProjectDocument stored =
                projectService.findByTenantAndName(TENANT, name).orElseThrow();
        assertThat(stored.getActualState()).isEqualTo(ProjectActualState.STOPPED);

        ProjectDocument again = lifecycleService.bring(TENANT, name);

        assertThat(again.getStatus()).isEqualTo(ProjectStatus.RUNNING);
        assertThat(again.getActualState()).isEqualTo(ProjectActualState.RUNNING);
    }

    @Test
    void close_movesTheProjectToTheClosedGroup_andStopsIt() {
        String name = uniqueName("close");
        projectService.create(TENANT, name, "close test", null, List.of());
        lifecycleService.bring(TENANT, name);

        lifecycleService.close(TENANT, name, CLOSED_GROUP);

        ProjectDocument closed =
                projectService.findByTenantAndName(TENANT, name).orElseThrow();
        assertThat(closed.getStatus()).isEqualTo(ProjectStatus.CLOSED);
        assertThat(closed.getProjectGroupId()).isEqualTo(CLOSED_GROUP);
        assertThat(closed.getActualState()).isEqualTo(ProjectActualState.STOPPED);
    }

    private static String uniqueName(String prefix) {
        return "lifecycle-" + prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
