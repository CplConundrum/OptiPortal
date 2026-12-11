package com.optiportal.teleport;

import com.optiportal.support.FakePluginConfig;
import com.optiportal.support.FakeStorageBackend;
import com.optiportal.support.RecordingScheduledExecutor;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.modules.entity.teleport.TeleportRecord;
import com.hypixel.hytale.server.core.universe.world.World;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Off-thread poll pass (A + C1): pollTeleportRecords reads TeleportRecord via
 * the concurrent-safe getComponentConcurrent (zero per-player world tasks),
 * batches transform capture to one world task per world per poll, and runs
 * jump detection + position bookkeeping off-thread. C1: the staggered
 * proximity path carries only the transform capture on the world thread.
 */
class TeleportInterceptorOffThreadPollTest {

    static {
        // 0.8.1 insurance: the engine statics chain (HytaleServer ->
        // HytaleServerConfig -> DefaultPlayerStorageProvider ->
        // DiskPlayerStorageProvider -> Constants) reads
        // Options.getOptionSet(), which is null unless the server's
        // CLI-parse step has run. Mirror that step with empty args (all
        // options false; the help/version/unknown-arg side branches are not
        // reached). Guarantee scope (fix cycle 2026-12-11): this covers only
        // engine classes whose clinit runs AFTER this class's clinit — under
        // an adverse surefire order in the reused fork (no runOrder pin in
        // the pom), a chain class initialized first would still fail.
        // Currently vacuous: no other test class loads the statics chain.
        // If a future engine-touching test class appears, hoist this parse
        // into a shared bootstrap loaded first by every engine-touching
        // class.
        try {
            com.hypixel.hytale.server.core.Options.parse(new String[0]);
        } catch (java.io.IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final UUID uuid = UUID.randomUUID();

    private static FakePluginConfig cfg() {
        try {
            return new FakePluginConfig(Files.createTempDirectory("opti-poll-test").toFile());
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
    }

    private final TestablePollInterceptor interceptor = new TestablePollInterceptor(
            cfg(), new FakeStorageBackend(), new RecordingScheduledExecutor());

    private void seedPlayer() {
        interceptor.playerRefs.put(uuid, hollowPlayerRef());
    }

    /**
     * 0.8.1: PlayerRef's only constructor unconditionally builds a
     * WorldMapTracker, which requires a booted HytaleServer instance
     * (HytaleServer.get().getEventBus()) — impossible in a bare test JVM
     * (the server constructor spawns threads and loads config from disk).
     * Every path under test passes the ref ONLY to the three overridden
     * seams (ensureTrackedWorld / trackedWorldNameFor /
     * readTeleportRecordConcurrent), and all bookkeeping is keyed by the
     * map's UUID, so a constructor-bypassed instance (all fields null) is
     * sufficient for the tested paths. Objenesis-style allocation via
     * theUnsafe. The overrides MUST stay in place (fix cycle 2026-12-11 —
     * the prior comment's "sole production deref" claim was false): the
     * production bodies of ensureTrackedWorld / trackedWorldNameFor also
     * consume the ref — WorldRegistry.getWorldForPlayer derefs
     * playerRef.getWorldUuid() (TeleportInterceptor.java:585/:593 ->
     * WorldRegistry.java:133), where a hollow ref returns null and
     * silently falls through to getAnyWorld().
     */
    private static PlayerRef hollowPlayerRef() {
        try {
            java.lang.reflect.Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            sun.misc.Unsafe unsafe = (sun.misc.Unsafe) f.get(null);
            return (PlayerRef) unsafe.allocateInstance(PlayerRef.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** A1: fresh record + live world -> lastSeen updated on the scheduler thread
     *  (no world task involved), exactly one snapshot dispatch for the poll world. */
    @Test
    void pollUpdatesLastSeenWithoutWorldTasks() {
        seedPlayer();
        long ts = System.nanoTime() - 100_000_000L; // 0.1s old — inside the 3s window
        interceptor.stubbedRecord = new TeleportRecord();
        interceptor.stubbedRecord.setLastTeleport(new TeleportRecord.Entry(null, null, ts));
        interceptor.pollTeleportRecords();
        assertEquals(Long.valueOf(ts), interceptor.lastSeenTeleportNanosFor(uuid),
                "lastSeen must be updated off-thread by the poll itself (no world task)");
        assertEquals(1, interceptor.dispatchCalls,
                "one transform-snapshot dispatch for the single poll world");
    }

    /** A2: two players in one world -> pollWorlds dedupes to a single dispatch
     *  (O(worlds) world tasks per poll, not O(players)). */
    @Test
    void pollDedupesSnapshotDispatchPerWorld() {
        seedPlayer();
        UUID other = UUID.randomUUID();
        interceptor.playerRefs.put(other, hollowPlayerRef());
        interceptor.pollTeleportRecords();
        assertEquals(1, interceptor.dispatchCalls,
                "2 players in 1 sentinel world = 1 dispatch (deduped)");
    }

    /** A3: world gone -> stale ref + per-player maps cleaned (no crash). */
    @Test
    void pollCleansUpPlayersWithNoWorld() {
        seedPlayer();
        interceptor.worldAlive = false;
        interceptor.pollTeleportRecords();
        assertTrue(interceptor.playerRefs.isEmpty(), "stale playerRef removed");
        assertNull(interceptor.lastKnownPositionFor(uuid), "stale position removed");
    }

    /** A4: stale-cycle snapshots are skipped; current-cycle snapshots update
     *  lastKnownPosition. */
    @Test
    void snapshotProcessingSkipsStaleCycles() {
        seedPlayer();
        interceptor.transformSnaps.put(uuid,
                new TeleportInterceptor.TransformSnap(10, 20, 30, "w", 1L));
        interceptor.processPositionSnapshots("w", 2L);
        assertNull(interceptor.lastKnownPositionFor(uuid),
                "stale-cycle snapshot must not update lastKnownPosition");

        interceptor.transformSnaps.put(uuid,
                new TeleportInterceptor.TransformSnap(12, 22, 32, "w", 2L));
        interceptor.processPositionSnapshots("w", 2L);
        assertArrayEquals(new double[]{12, 22, 32}, interceptor.lastKnownPositionFor(uuid));
    }

    /** C1: post-capture proximity work runs off-thread; unchanged position
     *  within the skip window does not re-check. */
    @Test
    void proximityPostCaptureRunsOffThreadAndHonoursSkipCheck() {
        UUID u2 = UUID.randomUUID();
        interceptor.playerRefs.put(u2, hollowPlayerRef());

        interceptor.onProximityTransformCaptured(u2, "w", 1, 2, 3);
        assertTrue(interceptor.proximityCalls.isEmpty(),
                "post-capture proximity work must be deferred (queued), not run synchronously");
        interceptor.executor.runAllExecuted();
        assertEquals(1, interceptor.proximityCalls.size(),
                "first capture at a new position must run the proximity check");

        interceptor.onProximityTransformCaptured(u2, "w", 1, 2, 3);
        assertEquals(1, interceptor.proximityCalls.size(),
                "unchanged-position capture stays deferred (a synchronous implementation would have called the check already)");
        interceptor.executor.runAllExecuted();
        assertEquals(1, interceptor.proximityCalls.size(),
                "unchanged position must be skipped by the skip check (no re-check)");
    }

    /** A5: a jump is learned exactly once even when two world completions run
     *  in the same cycle (world-local processing; a global pass would learn
     *  once per completing world). */
    @Test
    void jumpLearnedExactlyOnceAcrossWorldCompletions() {
        seedPlayer();
        interceptor.transformSnaps.put(uuid,
                new TeleportInterceptor.TransformSnap(0, 0, 0, "w-a", 1L));
        interceptor.processPositionSnapshots("w-a", 1L); // seeds lastKnownPosition

        interceptor.transformSnaps.put(uuid,
                new TeleportInterceptor.TransformSnap(64, 0, 64, "w-a", 2L));
        interceptor.processPositionSnapshots("w-a", 2L);
        interceptor.processPositionSnapshots("w-b", 2L);
        interceptor.executor.runAllExecuted();
        assertEquals(1, interceptor.jumpLearnCounts.size(),
                "one jump = one hotspot learning, not one per completing world");
    }

    /** A6: a world that rejects tasks (shutting down, E1) must not kill the
     *  poll -- the rejection is swallowed and the next poll still dispatches. */
    @Test
    void rejectedWorldDispatchDoesNotKillPoll() {
        seedPlayer();
        interceptor.rejectWorldTasks = true;
        interceptor.pollTeleportRecords(); // must not throw
        assertTrue(interceptor.executor.getExecutedRunnables().isEmpty(),
                "rejected world -> no snapshot processing queued");
        interceptor.rejectWorldTasks = false;
        interceptor.pollTeleportRecords();
        assertEquals(1, interceptor.dispatchCalls, "poll survives the rejection");
    }

    /** A7: a removed player's transform snapshot must not be retained
     *  (transformSnaps would be unbounded otherwise). */
    @Test
    void removedPlayerDropsTransformSnap() {
        seedPlayer();
        interceptor.transformSnaps.put(uuid,
                new TeleportInterceptor.TransformSnap(1, 2, 3, "w", 1L));
        interceptor.removePlayerRef(uuid);
        assertNull(interceptor.transformSnaps.get(uuid),
                "transformSnap must not survive player removal");
    }

    /** Testable subclass: engine-free overrides of the poll seams. The null
     *  World sentinel keeps the pollWorlds dedupe observable without an engine
     *  World instance (fakes cannot construct one). */
    static class TestablePollInterceptor extends TeleportInterceptor {
        final RecordingScheduledExecutor executor;
        final List<String> proximityCalls = new ArrayList<>();
        TeleportRecord stubbedRecord;
        boolean worldAlive = true;
        int dispatchCalls;

        TestablePollInterceptor(FakePluginConfig config, FakeStorageBackend storage,
                                RecordingScheduledExecutor executor) {
            super(null, config, null, null, storage, null, null, null, null, executor);
            this.executor = executor;
        }

        @Override
        protected boolean ensureTrackedWorld(PlayerRef pRef) {
            if (!worldAlive) return false;
            pollWorlds.add(null); // sentinel world — dedupe still observable
            return true;
        }

        @Override
        protected String trackedWorldNameFor(PlayerRef pRef) {
            return worldAlive ? "w-test" : null;
        }

        @Override
        protected TeleportRecord readTeleportRecordConcurrent(PlayerRef pRef) {
            return stubbedRecord;
        }

        boolean rejectWorldTasks;
        final List<String> jumpLearnCounts = new ArrayList<>();

        @Override
        protected void runWorldTask(World world, Runnable task) {
            if (rejectWorldTasks) {
                throw new RuntimeException("simulated E1 SkipSentryException rejection");
            }
            dispatchCalls++;
            // No real engine World in unit tests -- the capture task itself is
            // not run; tests seed transformSnaps directly.
        }

        @Override
        protected List<com.optiportal.model.PortalEntry> getNearbyPlainPortalCandidates(
                String worldName, double x, double z, double radiusBlocks) {
            com.optiportal.model.PortalEntry fake =
                    new com.optiportal.model.PortalEntry("zone-near-jump", worldName, x, 0, z, 0);
            fake.setStrategy(com.optiportal.model.WarmStrategy.PREDICTIVE);
            return java.util.List.of(fake);
        }

        @Override
        protected void learnPortalHotspot(String sourceWorld, double sx, double sz, String destZoneId) {
            jumpLearnCounts.add(sourceWorld + ":" + destZoneId);
        }

        @Override
        protected void performProximityCheck(UUID playerUuid, String worldName,
                                              double cx, double cy, double cz) {
            proximityCalls.add(playerUuid + "@" + worldName);
        }
    }
}
