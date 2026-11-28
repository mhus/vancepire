package de.mhus.vance.brain.mcpserver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.settings.OperatorSwitch;
import de.mhus.vance.shared.settings.SettingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class ExternalDoorSwitchTest {

    private static final String TENANT = "acme";

    private SettingService settings;
    private ExternalDoorSwitch doorSwitch;

    @BeforeEach
    void setUp() {
        settings = mock(SettingService.class);
        doorSwitch = new ExternalDoorSwitch(new OperatorSwitch(settings));
    }

    private void set(ExternalDoorSwitch.Door door, String value) {
        when(settings.forceGetStringValue(
                        eq(TENANT),
                        eq(SettingService.SCOPE_PROJECT),
                        eq(HomeBootstrapService.TENANT_PROJECT_NAME),
                        eq(door.key())))
                .thenReturn(value);
    }

    @Test
    void absentSetting_leavesEveryDoorOpen() {
        for (ExternalDoorSwitch.Door door : ExternalDoorSwitch.Door.values()) {
            assertThat(doorSwitch.isOpen(TENANT, door)).isTrue();
            assertThat(doorSwitch.refusal(TENANT, door)).isNull();
        }
    }

    @Test
    void falseClosesOnlyThatDoor() {
        set(ExternalDoorSwitch.Door.AGENTS, " False ");

        assertThat(doorSwitch.isOpen(TENANT, ExternalDoorSwitch.Door.AGENTS)).isFalse();
        assertThat(doorSwitch.isOpen(TENANT, ExternalDoorSwitch.Door.BRAIN)).isTrue();
        assertThat(doorSwitch.isOpen(TENANT, ExternalDoorSwitch.Door.PROJECT)).isTrue();
        assertThat(doorSwitch.refusal(TENANT, ExternalDoorSwitch.Door.AGENTS).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void anyOtherValue_keepsTheDoorOpen() {
        set(ExternalDoorSwitch.Door.PROJECT, "true");
        set(ExternalDoorSwitch.Door.BRAIN, "garbage");

        assertThat(doorSwitch.isOpen(TENANT, ExternalDoorSwitch.Door.PROJECT)).isTrue();
        assertThat(doorSwitch.isOpen(TENANT, ExternalDoorSwitch.Door.BRAIN)).isTrue();
    }
}
