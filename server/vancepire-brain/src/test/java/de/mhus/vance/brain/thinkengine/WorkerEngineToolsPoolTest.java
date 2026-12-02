package de.mhus.vance.brain.thinkengine;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.toolpack.ToolLabels;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** What the full worker pool ({@code toolPool: all}) leaves out. */
class WorkerEngineToolsPoolTest {

    @Test
    void administrationDestructionAndRights_stayOut() {
        for (String name : new String[] {
            "role_grant", "account_create", "team_delete", "setting_set", "vault_secret_set", "tool_template_apply",
            "scheduler_set", "hook_delete", "project_archive", "kit_uninstall", "doc_lock_remove", "doc_delete"
        }) {
            assertThat(WorkerEngineTools.excludedFromFullPool(name, Set.of("write")))
                    .as(name)
                    .isTrue();
        }
        assertThat(WorkerEngineTools.excludedFromFullPool("anything", Set.of("destructive")))
                .isTrue();
    }

    @Test
    void readingAndConnectedServices_stayIn() {
        assertThat(WorkerEngineTools.excludedFromFullPool("team_list", Set.of(ToolLabels.READ_ONLY)))
                .isFalse();
        assertThat(WorkerEngineTools.excludedFromFullPool("outlook_rest__outlook_messages_send", Set.of("write")))
                .isFalse();
        assertThat(WorkerEngineTools.excludedFromFullPool("sheet_set_cell", Set.of("write")))
                .isFalse();
    }
}
