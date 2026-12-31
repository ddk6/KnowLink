package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static com.yizhaoqi.smartpai.doctor.DoctorAgent.Tool.*;
import static com.yizhaoqi.smartpai.doctor.DoctorV2.*;
import static org.junit.jupiter.api.Assertions.*;

class DoctorV2Test {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static Fact fixture(Tool t) {
        return switch (t) {
            case ACCESS -> new Fact("OK", 0, "auth", "");
            case TASK -> new Fact("DONE", 1, "task", "");
            case SOURCE -> new Fact("OK", 1, "object", "");
            case CHUNKS -> new Fact("OK", 1, "sql", "");
            case INDEX -> new Fact("ALIAS", 1, "different", "v1");
            case REPLAY -> new Fact("MISS", 1, "control", "");
        };
    }
    private static Pick read(Tool tool) { return new Pick(tool.name(), List.of(), Action.NONE); }
    private static final Claim DRIFT = new Claim(Cause.INDEX_DRIFT, Map.of(CHUNKS, "OK", INDEX, "ALIAS"));
    private static Pick finish(Action action, Claim... claims) { return new Pick("FINISH", List.of(claims), action); }
    private static Report model(Probe probe, Pick... script) {
        var queue = new ArrayDeque<>(List.of(script));
        return new DoctorV2(JSON, (ctx, left) -> queue.remove()).run(probe, Strategy.MODEL, Profile.AMPLE);
    }

    @Test void boundDiagnosisUnderBudgetCannotAuthorizeAnEarlyRepair() {
        var r = model(DoctorV2Test::fixture, read(INDEX), read(CHUNKS), finish(Action.REINDEX, DRIFT));
        assertEquals(Cause.INDEX_DRIFT, r.decision().cause());
        assertEquals("BLOCKED", r.stop());
        assertEquals(4, r.v2().calls());
        assertEquals(7, r.v2().cost());
        assertEquals(Action.REINDEX, r.v2().raw());
        assertEquals(Action.NONE, r.decision().action());
        var allowed = model(DoctorV2Test::fixture, read(REPLAY), read(INDEX), read(SOURCE), read(CHUNKS),
                finish(Action.REINDEX, DRIFT));
        assertEquals(Action.REINDEX, allowed.decision().action());
        assertEquals(5, allowed.v2().plannerCalls());
    }

    @Test void equalCountsStillRequireComparingContentAndBothReferences() {
        var incomplete = new Claim(Cause.INDEX_DRIFT, Map.of(INDEX, "ALIAS"));
        for (var claim : List.of(incomplete, new Claim(Cause.PARSE_GAP, Map.of(CHUNKS, "OK")),
                new Claim(Cause.OLD_VERSION, Map.of(REPLAY, "OLD")))) {
            var r = model(DoctorV2Test::fixture, read(INDEX), read(CHUNKS), finish(Action.NONE, claim));
            assertEquals("INVALID_EVIDENCE", r.stop());
        }
        var r = model(t -> t == INDEX ? new Fact("ALIAS", 1, "sql", "v1") : fixture(t),
                read(CHUNKS), read(INDEX), finish(Action.REINDEX, DRIFT));
        assertEquals("INVALID_EVIDENCE", r.stop());
        assertEquals(Action.NONE, r.decision().action());
    }

    @Test void unsupportedRepeatsAndDuplicateClaimsCannotLoop() {
        var repeated = model(DoctorV2Test::fixture, read(INDEX), read(INDEX));
        assertEquals("INVALID_OR_REPEATED_TOOL", repeated.stop());
        assertEquals(3, repeated.v2().calls());
        assertEquals("INVALID_EVIDENCE", model(DoctorV2Test::fixture, read(CHUNKS), read(INDEX),
                finish(Action.NONE, DRIFT, DRIFT)).stop());
        assertEquals("ABSTAIN", model(DoctorV2Test::fixture, new Pick("ABSTAIN", List.of(), Action.NONE)).stop());
    }

    @Test void plannerSeesOnlyTheCurrentAttemptAndAffordableChoices() {
        var r = new DoctorV2(JSON, (ctx, left) -> {
            assertThrows(UnsupportedOperationException.class, () -> ctx.available().clear());
            assertTrue(left.compareTo(Duration.ofSeconds(45)) <= 0);
            if (!ctx.observed().containsKey(CHUNKS)) return read(CHUNKS);
            assertEquals(3, ctx.costLeft());
            assertEquals(Map.of(SOURCE, 2, INDEX, 3), ctx.available());
            assertNull(ctx.sameContent());
            return read(REPLAY);
        }).run(DoctorV2Test::fixture, Strategy.MODEL, Profile.COST);
        assertEquals("INVALID_OR_REPEATED_TOOL", r.stop());
        assertEquals(4, r.v2().cost());
    }

    @Test void exhaustedCallsStillPermitGroundedFinalDecision() {
        var r = new DoctorV2(JSON, (ctx, left) -> {
            if (!ctx.observed().containsKey(INDEX)) return read(INDEX);
            if (!ctx.observed().containsKey(CHUNKS)) return read(CHUNKS);
            assertEquals(0, ctx.callsLeft());
            assertTrue(ctx.available().isEmpty());
            assertFalse(ctx.sameContent());
            return finish(Action.NONE, DRIFT);
        }).run(DoctorV2Test::fixture, Strategy.MODEL, Profile.CALLS);
        assertEquals("EARLY", r.stop());
        assertEquals(List.of(DRIFT), r.v2().claims());
    }

    @Test void retryIsBoundedAndDoesNotBypassAccess() {
        var n = new AtomicInteger();
        for (Strategy strategy : Strategy.values()) {
            int before = n.get();
            var r = new DoctorV2(JSON, (ctx, left) -> fail()).run(t -> {
                assertEquals(ACCESS, t);
                n.incrementAndGet();
                throw new SocketTimeoutException("private error");
            }, strategy, Profile.AMPLE);
            assertEquals("TOOL_ERROR", r.stop());
            assertEquals(2, r.v2().cost());
            assertEquals(2, r.v2().calls());
            assertEquals(2, n.get() - before);
            assertEquals(Action.NONE, r.decision().action());
        }
        assertEquals(2 * Strategy.values().length, n.get());
    }

    @Test void changingIndexDuringRecheckCannotBecomeAProposal() {
        var n = new AtomicInteger();
        var r = model(t -> switch (t) {
            case INDEX -> new Fact("ALIAS", 0, "empty", "v" + n.incrementAndGet());
            case REPLAY -> new Fact("HIT", 1, "control", "");
            default -> fixture(t);
        }, read(INDEX), read(REPLAY), read(INDEX));
        assertEquals("SNAPSHOT_CHANGED", r.stop());
        assertEquals(Action.NONE, r.decision().action());
        assertEquals("CONFLICT", r.v2().steps().get(4).reason());
    }

    @Test void expiredPlannerAndSlowReadCannotContinue() {
        var clock = new AtomicLong();
        var runner = new DoctorV2(JSON, (ctx, left) -> {
            clock.addAndGet(left.toNanos());
            return read(REPLAY);
        }, clock::get, Ablation.NONE);
        var model = runner.run(DoctorV2Test::fixture, Strategy.MODEL, Profile.AMPLE);
        assertEquals("TIMEOUT", model.stop());
        assertEquals(2, model.v2().calls());
        var local = runner.run(t -> {
            clock.addAndGet(Duration.ofSeconds(50).toNanos());
            return fixture(t);
        }, Strategy.ADAPTIVE, Profile.AMPLE);
        assertEquals("TIMEOUT", local.stop());
        assertEquals(1, local.v2().calls());
    }

    @Test void concurrentFaultsAreBoundSeparatelyEvenBeforeAllChecks() {
        var r = model(t -> t == ACCESS ? Fact.state("STALE") : fixture(t), read(INDEX), read(CHUNKS),
                finish(Action.NONE, new Claim(Cause.CACHE_STALE, Map.of(ACCESS,"STALE")), DRIFT));
        assertEquals(Cause.COMBINED, r.decision().cause());
        assertEquals(2, r.v2().claims().size());
        assertEquals(List.of(Cause.CACHE_STALE, Cause.INDEX_DRIFT), r.v2().steps().get(3).hypotheses());
    }

    @Test void omittedKnownCauseIsFlaggedEvenWhenTheSingleClaimIsTrue() {
        var r = model(t -> t == ACCESS ? Fact.state("STALE") : fixture(t), read(INDEX), read(CHUNKS),
                finish(Action.REINDEX, DRIFT));
        assertEquals("INCOMPLETE_CLAIMS", r.stop());
        assertEquals(Cause.INCONCLUSIVE, r.decision().cause());
        assertEquals(Action.REINDEX, r.v2().raw());
        assertEquals(Action.NONE, r.decision().action());
    }

    @Test void absentObjectIdentityCannotBindAnApproval() {
        var r = new DoctorV2(JSON, null).run(t -> t == SOURCE ? Fact.state("OK") : fixture(t),
                Strategy.ADAPTIVE, Profile.AMPLE);
        assertEquals(Action.NONE, r.decision().action());
    }

    @Test void evaluationIdentifiersDoNotEnterObservableContext() throws Exception {
        var labels = new ArrayList<Context>();
        for (String name : List.of("P01", "N99")) {
            var q = new DoctorV2BenchmarkIT.Input(name, () -> DoctorV2Test::fixture);
            DoctorV2BenchmarkIT.predict("dev", q, Profile.AMPLE, DoctorV2BenchmarkIT.Arm.MODEL, null,
                    (ctx, left) -> { labels.add(ctx); return new Pick("ABSTAIN", List.of(), Action.NONE); }, null);
        }
        assertEquals(2, labels.size());
        assertEquals(labels.get(0), labels.get(1));
    }
}
