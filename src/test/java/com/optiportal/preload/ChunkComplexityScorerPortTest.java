package com.optiportal.preload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.hypixel.hytale.common.collection.Flags;
import com.hypixel.hytale.server.core.universe.world.chunk.ChunkFlag;
import com.hypixel.hytale.server.core.universe.world.chunk.WorldChunk;
import com.hypixel.hytale.server.core.universe.world.chunk.section.EnvironmentSection;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;

/**
 * §2 port tests for the 0.7.7 {@link ChunkComplexityScorer} rework:
 * per-section ticking, loaded-section residency, height variance, and
 * environment-diversity inputs (entity factor dropped; weights renormalized
 * to 0.3125 / 0.25 / 0.1875 / 0.125).
 *
 * <p>Follows the suite convention of no booted World: real engine value
 * classes (WorldChunk / ChunkStore / EnvironmentSection) are used directly — the
 * ChunkStore constructor is world-agnostic (verified in bytecode: it only
 * stores the field and returns), so a fresh store is a valid null-safe
 * fixture. Engine-level behavior (a genuinely loaded section producing
 * ticking counts) is covered at runtime by plan gates 4/5.
 *
 * <p>0.8.1 port: the store is an explicit parameter (WorldChunk
 * getReference/setReference are gone) and environment diversity reads the
 * per-section EnvironmentSection instead of BlockChunk column runs.
 */
class ChunkComplexityScorerPortTest {

    /**
     * Hytale server classes carry static initializers that force
     * {@code java.util.logging.manager} to {@code HytaleLogManager} (their
     * static block throws otherwise). Set the property at class-init time —
     * first chance before any engine class loads in the test JVM.
     */
    static {
        System.setProperty("java.util.logging.manager",
                "com.hypixel.hytale.logger.backend.HytaleLogManager");
    }

    /** Real WorldChunk at (3, -2) — bare fixture; load() is pure field writes. */
    private static WorldChunk newChunk(int x, int z) {
        return new WorldChunk(new Flags<ChunkFlag>(), x, z);
    }

    @Test
    void scoreNullChunkIsZero() {
        assertEquals(0.0f, ChunkComplexityScorer.score(null, null));
    }

    @Test
    void chunkWithoutStoreScoresZero() {
        // 0.8.1: no store → all four inputs unreadable → clamped 0.0.
        assertEquals(0.0f, ChunkComplexityScorer.score(newChunk(3, -2), null));
    }

    @Test
    void bareStoreChunkScoresZeroAndStaysInUnitRange() {
        ChunkStore store = new ChunkStore(null);
        WorldChunk chunk = newChunk(0, 0);
        float score = ChunkComplexityScorer.score(chunk, store);
        assertTrue(score >= 0.0f && score <= 1.0f, "score must stay in [0,1], got " + score);
        // Bare store (never started()): section lookups come back empty or
        // throw inside score()'s try/catch → 0.0f; zero inputs clamp the env
        // term to 0.0 either way.
        assertEquals(0.0f, score, 1e-6f);
    }

    @Test
    void estimateRamMBNullChunkIsBaseOnly() {
        // entity term ≡ 0 in 0.7.7; a null chunk returns exactly base/1024.0.
        assertEquals(8.0 / 1024.0, ChunkComplexityScorer.estimateRamMB(null, null, 8.0), 1e-9);
    }

    @Test
    void estimateRamMBChunkWithoutStoreIsBaseOnly() {
        assertEquals(8.0 / 1024.0,
                ChunkComplexityScorer.estimateRamMB(newChunk(3, -2), null, 8.0), 1e-9);
    }

    @Test
    void cachePairIsNullSafeAndStable() {
        ChunkComplexityScorer.Cache cache = new ChunkComplexityScorer.Cache();
        assertEquals(0.0f, cache.getOrComputeScore("w", 1, 2, null, null));
        assertEquals(8.0 / 1024.0, cache.getOrComputeRam("w", 1, 2, null, null, 8.0), 1e-9);
        // Second call hits the cache — same result, no NPE (the rebuilt
        // [ticking, section] pair from the 0.7.7 rework).
        assertEquals(0.0f, cache.getOrComputeScore("w", 1, 2, null, null));
        assertEquals(8.0 / 1024.0, cache.getOrComputeRam("w", 1, 2, null, null, 8.0), 1e-9);
        cache.clearWorld("w");
    }

    // --- Formula seams (goldfish fix pass): the weighted combination and the
    // RAM estimate must be DISCRIMINATING — a "returns zero / base only"
    // implementation fails every one of these. ---

    @Test
    void scoreInputsAllMaximalInputsScorePointEightSevenFive() {
        // All inputs at their maxima: 0.3125 + 0.25 + 0.1875 + 0.125 = 0.875.
        // The weights deliberately sum below 1.0 (entity factor dropped), so a
        // fully dense chunk scores 0.875, NOT 1.0.
        assertEquals(0.875f, ChunkComplexityScorer.scoreInputs(256, 24, 1.0, 1.0), 1e-6f);
    }

    @Test
    void scoreInputsPartialInputsFollowTheWeightTable() {
        // ticking 128/256 = 0.5, sections 6/24 = 0.25, height 0.5, env 0.25:
        // 0.3125*0.5 + 0.25*0.25 + 0.1875*0.5 + 0.125*0.25 = 0.34375
        assertEquals(0.34375f, ChunkComplexityScorer.scoreInputs(128, 6, 0.5, 0.25), 1e-6f);
    }

    @Test
    void scoreInputsClampsOversizedAndNegativeInputs() {
        assertEquals(0.0f, ChunkComplexityScorer.scoreInputs(0, 0, 0.0, 0.0), 1e-6f);
        // Oversized raw counts clamp to their maxima (same as all-maximal).
        assertEquals(0.875f, ChunkComplexityScorer.scoreInputs(10_000, 500, 99.0, 99.0), 1e-6f);
        // Negative inputs clamp to 0 (never a negative score).
        assertEquals(0.0f, ChunkComplexityScorer.scoreInputs(-5, -2, -1.0, -1.0), 1e-6f);
    }

    @Test
    void estimateRamMBFormulaUsesTickingAndSectionTerms() {
        // (8 + 10*0.5 + 3*8.0) / 1024 = (8 + 5 + 24) / 1024 = 37/1024
        assertEquals(37.0 / 1024.0, ChunkComplexityScorer.estimateRamMBFromInputs(10, 3, 8.0), 1e-9);
        // Zero-activity chunk: base only.
        assertEquals(8.0 / 1024.0, ChunkComplexityScorer.estimateRamMBFromInputs(0, 0, 8.0), 1e-9);
    }

    // --- Env-union seam (fix cycle 2026-12-11, battery F2): the production
    // env walk's contract, pinned with fabricated sections. Why reflection:
    // every public mutator (setUniform / setColumn / set / setRange) asserts
    // isKnownEnvironmentId against Environment.getAssetMap(), which needs a
    // booted environment system — and surefire runs with assertions enabled,
    // so the mutators throw AssertionError in a bare JVM. The fixtures
    // therefore bypass the mutators: they build a State with the engine's own
    // State.uniform(int) factory (a package-private static on the record —
    // bytecode-verified asset-map-free: new State(new int[]{id}, null, null,
    // null, null)) and set EnvironmentSection's private `state` field via
    // reflection (classpath classes, so setAccessible is unrestricted). The
    // seam under test calls the REAL readColumnRuns -> ColumnRuns chain —
    // engine-contract coverage, not a mock. ---

    private static Object uniformState(int envId) throws Exception {
        Class<?> stateCls = Class.forName(
                "com.hypixel.hytale.server.core.universe.world.chunk.section.EnvironmentSection$State");
        java.lang.reflect.Method uniform = stateCls.getDeclaredMethod("uniform", int.class);
        uniform.setAccessible(true);
        return uniform.invoke(null, envId);
    }

    private static EnvironmentSection sectionWithUniformEnv(int envId) throws Exception {
        EnvironmentSection section = new EnvironmentSection();
        java.lang.reflect.Field stateField =
                EnvironmentSection.class.getDeclaredField("state");
        stateField.setAccessible(true);
        stateField.set(section, uniformState(envId));
        return section;
    }

    @Test
    void envScoreUnionTwoDistinctIdsScoresQuarter() throws Exception {
        // {0, 5} across two sections -> 2 distinct -> (2-1)/4 = 0.25.
        // RED-under-mutation legs: M1 (divisor/offset flip) and M2
        // (first-section-only walk) — see the fix-cycle report.
        java.util.List<EnvironmentSection> sections = java.util.List.of(
                new EnvironmentSection(),
                sectionWithUniformEnv(5));
        assertEquals(0.25f, ChunkComplexityScorer.envScoreFromSections(sections), 1e-6f);
    }

    @Test
    void envScoreUnionThreeDistinctIdsScoresHalf() throws Exception {
        // {0, 5, 7} -> (3-1)/4 = 0.5. Pins that the union SPANS sections:
        // a first-section-only walk scores 0.0 here (M2 leg).
        java.util.List<EnvironmentSection> sections = java.util.List.of(
                new EnvironmentSection(),
                sectionWithUniformEnv(5),
                sectionWithUniformEnv(7));
        assertEquals(0.5f, ChunkComplexityScorer.envScoreFromSections(sections), 1e-6f);
    }

    @Test
    void envScoreNullAndEmptySectionListScoreZero() {
        // The guard (M3 leg): nothing resolved -> 0.0, never (0-1)/4 = -0.25.
        assertEquals(0.0f, ChunkComplexityScorer.envScoreFromSections(null), 1e-6f);
        assertEquals(0.0f, ChunkComplexityScorer.envScoreFromSections(
                java.util.List.of()), 1e-6f);
    }

    @Test
    void envScoreClampsAtFiveDistinctIds() throws Exception {
        // {0,5,7,9,11} -> (5-1)/4 = 1.0 exactly at the ceiling; a sixth
        // distinct id must not exceed it (the Math.min clamp). M2 leg:
        // first-section-only collapses the union to {0} -> 0.0.
        java.util.List<EnvironmentSection> five = new java.util.ArrayList<>();
        five.add(new EnvironmentSection());
        for (int id : new int[]{5, 7, 9, 11}) five.add(sectionWithUniformEnv(id));
        assertEquals(1.0f, ChunkComplexityScorer.envScoreFromSections(five), 1e-6f);
        five.add(sectionWithUniformEnv(13));
        assertEquals(1.0f, ChunkComplexityScorer.envScoreFromSections(five), 1e-6f);
    }

    @Test
    void envScoreUniformNoArgSectionIsSingleRunIdZero() {
        // Contract pin (GREEN-only coverage leg): the no-arg ctor's
        // uniform-0 state reports exactly one run through the REAL
        // readColumnRuns — bind(s, 0, 1), count 1, id = palette[0] = 0.
        // This is the columnStart==null branch of readColumnRuns; the
        // union of one distinct id maps to 0.0.
        EnvironmentSection section = new EnvironmentSection();
        EnvironmentSection.ColumnRuns runs = new EnvironmentSection.ColumnRuns();
        section.readColumnRuns(0, 0, runs);
        assertEquals(1, runs.getCount());
        assertEquals(0, runs.getEnvironmentId(0));
        assertEquals(0.0f, ChunkComplexityScorer.envScoreFromSections(
                java.util.List.of(section)), 1e-6f);
    }
}
