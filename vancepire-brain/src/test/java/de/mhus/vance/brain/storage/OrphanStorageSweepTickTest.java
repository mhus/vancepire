package de.mhus.vance.brain.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.document.OrphanArchiveCleanupService;
import de.mhus.vance.shared.storage.StorageOrphanCleanupService;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Drives {@link OrphanStorageSweepTick#sweep(Instant)} directly so all
 * branches are reachable without the Spring scheduler — same pattern as
 */
class OrphanStorageSweepTickTest {

    private StorageOrphanCleanupService cleanupService;
    private OrphanArchiveCleanupService archiveCleanupService;
    private OrphanStorageSweepTick tick;

    @BeforeEach
    void setUp() throws Exception {
        cleanupService = mock(StorageOrphanCleanupService.class);
        archiveCleanupService = mock(OrphanArchiveCleanupService.class);
        tick = new OrphanStorageSweepTick(cleanupService, archiveCleanupService);
        // Override @Value defaults so the test pins the values it asserts on.
        setField(tick, "gracePeriod", Duration.ofMinutes(90));
        setField(tick, "batchSize", 250);
    }

    @Test
    void sweep_passesConfiguredGraceAndBatchSize() {
        Instant now = Instant.parse("2026-06-12T08:00:00Z");
        when(archiveCleanupService.sweepOnce(anyInt())).thenReturn(2L);
        when(cleanupService.sweepOnce(any(), any(), anyInt())).thenReturn(3L);

        OrphanStorageSweepTick.CleanupResult r = tick.sweep(now);

        assertThat(r.orphanArchivesDeleted()).isEqualTo(2);
        assertThat(r.orphanStorageDeleted()).isEqualTo(3);
        verify(cleanupService).sweepOnce(eq(now), eq(Duration.ofMinutes(90)), eq(250));
    }

    @Test
    void tick_runs() {
        when(cleanupService.sweepOnce(any(), any(), anyInt())).thenReturn(0L);

        tick.tick();

        verify(cleanupService).sweepOnce(any(), any(), anyInt());
    }

    @Test
    void sweep_archivePhaseFailure_stillRunsTheBlobPhase() {
        // The two phases are independent — running archives first is only an
        // optimisation. A Mongo hiccup while walking the archives used to skip
        // the blob sweep for a whole hour.
        when(archiveCleanupService.sweepOnce(anyInt())).thenThrow(new RuntimeException("mongo hiccup"));
        when(cleanupService.sweepOnce(any(), any(), anyInt())).thenReturn(4L);

        OrphanStorageSweepTick.CleanupResult r = tick.sweep(Instant.parse("2026-06-12T08:00:00Z"));

        assertThat(r.orphanArchivesDeleted()).isZero();
        assertThat(r.orphanStorageDeleted()).isEqualTo(4);
        verify(cleanupService).sweepOnce(any(), any(), anyInt());
    }

    @Test
    void tick_swallowsSweepFailure() {
        when(cleanupService.sweepOnce(any(), any(), anyInt())).thenThrow(new RuntimeException("mongo down"));

        // Must not propagate — the scheduler thread would otherwise die.
        tick.tick();
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
