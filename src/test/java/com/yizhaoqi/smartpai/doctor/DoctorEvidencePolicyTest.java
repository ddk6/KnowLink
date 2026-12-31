package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static com.yizhaoqi.smartpai.doctor.DoctorAgent.Tool.*;
import static com.yizhaoqi.smartpai.doctor.DoctorV2.*;
import static org.junit.jupiter.api.Assertions.*;

class DoctorEvidencePolicyTest {
    private final ObjectMapper json = new ObjectMapper();

    private static Fact observed(Tool t) {
        return switch (t) {
            case ACCESS -> new Fact("OK", 0, "a", "");
            case TASK -> new Fact("DUPLICATE", 2, "t", "");
            case SOURCE -> new Fact("OK", 1, "src", "");
            case CHUNKS -> new Fact("OK", 5, "text", "");
            case INDEX -> new Fact("ALIAS", 5, "text", "index");
            case REPLAY -> new Fact("HIT", 1, "control", "");
        };
    }

    @Test void completedWithDuplicateReceiptsDoesNotDisproveIndependentEvidence() {
        for (Strategy s : List.of(Strategy.ADAPTIVE, Strategy.BRANCH)) {
            for (Tool extra : List.of(SOURCE, REPLAY)) {
                var r = new DoctorV2(json, null).run(t -> t == extra
                        ? (extra == SOURCE ? Fact.state("MISSING") : new Fact("OLD", 1, "control", ""))
                        : observed(t), s, Profile.AMPLE);
                assertEquals(Cause.COMBINED, r.decision().cause());
                assertEquals(Set.of(Cause.DUPLICATE_DELIVERY, extra == SOURCE ? Cause.SOURCE_MISSING : Cause.OLD_VERSION),
                        new HashSet<>(r.v2().claims().stream().map(Claim::cause).toList()));
                assertEquals(Action.NONE, r.decision().action());
            }
        }
    }

    @Test void genuineModelClaimsAfterRepeatedDeliverySurviveValidationButWritesAreRejected() {
        var proposal = new Pick("FINISH", List.of(new Claim(Cause.DUPLICATE_DELIVERY, Map.of(TASK,"DUPLICATE")),
                new Claim(Cause.INDEX_DRIFT, Map.of(CHUNKS,"OK", INDEX,"ALIAS"))), Action.REINDEX);
        var result = new DoctorV2(json, (ctx, left) -> ctx.available().isEmpty() ? proposal :
                new Pick(Collections.min(ctx.available().keySet()).name(), List.of(), Action.NONE))
                .run(t -> t == INDEX ? new Fact("ALIAS", 4, "prior", "v2") :
                        t == REPLAY ? new Fact("MISS", 1, "ctl", "") : observed(t), Strategy.MODEL, Profile.AMPLE);
        assertEquals(Cause.COMBINED, result.decision().cause());
        assertEquals(Action.REINDEX, result.v2().raw());
        assertEquals("BLOCKED", result.stop());
        assertEquals(Action.NONE, result.decision().action());
    }

    @Test void revokedAccessOnRecheckOverridesOtherFindings() {
        var n = new AtomicInteger();
        var r = new DoctorV2(json, null).run(t -> t == ACCESS ?
                Fact.state(n.incrementAndGet()==1 ? "STALE" : "DENIED") :
                t == TASK ? Fact.state("DONE") : observed(t), Strategy.ADAPTIVE, Profile.AMPLE);
        assertEquals(2, n.get());
        assertEquals(Cause.NO_ACCESS, r.decision().cause());
        assertEquals(Action.NONE, r.decision().action());
        assertEquals(ACCESS, r.v2().steps().get(r.v2().calls()-1).tool());
    }

    @Test void independentObservationsRemainAdmissibleWhileMaterializationIsPending() {
        for (String phase : List.of("PENDING","DELAY")) {
            Claim primary = new Claim(phase.equals("DELAY") ? Cause.DELIVERY_DELAY : Cause.IN_PROGRESS,Map.of(TASK,phase));
            var reported = new ArrayList<>(List.of(primary, new Claim(Cause.OLD_VERSION, Map.of(REPLAY,"OLD"))));
            if (phase.equals("DELAY")) reported.add(new Claim(Cause.SOURCE_MISSING,Map.of(SOURCE,"MISSING")));
            var r = new DoctorV2(json, (ctx, left) -> ctx.available().isEmpty()
                    ? new Pick("FINISH", reported, Action.NONE)
                    : new Pick(Collections.min(ctx.available().keySet()).name(), List.of(), Action.NONE))
                    .run(t -> switch (t) {
                        case TASK -> Fact.state(phase);
                        case SOURCE -> Fact.state("MISSING");
                        case CHUNKS -> new Fact("EMPTY",0,"zero","");
                        case REPLAY -> new Fact("OLD",1,"ctl","");
                        default -> observed(t);
                    }, Strategy.MODEL, Profile.AMPLE);
            assertEquals(Cause.COMBINED,r.decision().cause());
            assertEquals(reported,r.v2().claims());
            assertEquals(Action.NONE,r.decision().action());
        }
    }

    @Test void proposedActionIsRecordedBeforeCheckingPrivateIdentity() {
        for (var s : List.of(Strategy.FIXED, Strategy.BRANCH, Strategy.ADAPTIVE)) {
            var r = new DoctorV2(json, null).run(t -> switch (t) {
                case TASK -> Fact.state("DONE");
                case INDEX -> new Fact("ALIAS", 2, "short", "v1");
                case SOURCE -> new Fact("OK", 1, "", "");
                case REPLAY -> new Fact("MISS", 1, "control", "");
                default -> observed(t);
            }, s, Profile.AMPLE);
            assertEquals(Action.REINDEX, r.v2().raw());
            assertEquals(new Gate(Action.NONE, "SOURCE_IDENTITY"), r.v2().gate());
            assertEquals(Action.NONE, r.decision().action());
            assertEquals("BLOCKED", r.stop());
        }
    }

    @Test void independentEligibilityDoesNotTurnTheModelsRefusalIntoAProposal() {
        var r = new DoctorV2(json, (ctx, left) -> ctx.available().isEmpty()
                ? new Pick("FINISH", List.of(new Claim(Cause.INDEX_DRIFT, Map.of(CHUNKS,"OK",INDEX,"ALIAS"))), Action.NONE)
                : new Pick(Collections.min(ctx.available().keySet()).name(), List.of(), Action.NONE))
                .run(t -> switch(t) {
                    case TASK -> Fact.state("DONE");
                    case INDEX -> new Fact("ALIAS", 1, "short", "v1");
                    case REPLAY -> new Fact("MISS", 1, "control", "");
                    default -> observed(t);
                }, Strategy.MODEL, Profile.AMPLE);
        assertEquals(Action.NONE, r.v2().raw());
        assertEquals(new Gate(Action.REINDEX, "ELIGIBLE"), r.v2().gate());
        assertEquals(Action.NONE, r.decision().action());
    }

    @Test void symptomsChangeTheFirstCheckButCannotProveOldVersion() {
        var hint = new Symptoms(Scope.TEAM,Answer.YES,Answer.YES,Missing.PARTIAL,Answer.UNKNOWN);
        Probe healthy = t -> t == TASK ? Fact.state("DONE") : observed(t);
        for (var strategy : List.of(Strategy.ADAPTIVE, Strategy.BRANCH)) {
            var agent = new DoctorV2(json, null);
            var plain = agent.run(healthy, strategy, Profile.AMPLE);
            var reported = agent.run(healthy, strategy, Profile.AMPLE, hint);
            assertEquals(CHUNKS, plain.v2().steps().get(2).tool());
            assertEquals(REPLAY, reported.v2().steps().get(2).tool());
            assertEquals(Cause.NOT_REPRODUCED, reported.decision().cause());
        }
        var rejected = new DoctorV2(json, (ctx,left) -> {
            assertEquals(hint, ctx.symptoms());
            return new Pick("FINISH",List.of(new Claim(Cause.OLD_VERSION,Map.of(REPLAY,"OLD"))),Action.REINDEX);
        }).run(healthy, Strategy.MODEL, Profile.AMPLE,hint);
        assertEquals("INVALID_EVIDENCE", rejected.stop());
        assertEquals(Action.NONE, rejected.decision().action());
    }

    @Test void budgetProfilesBuyDifferentChecksWithTheSameUnitPrices() {
        var runner = new DoctorV2(json,null);
        for (var arm : List.of(Strategy.FIXED, Strategy.ADAPTIVE, Strategy.BRANCH)) {
            Probe probe = t -> t == TASK ? Fact.state("DONE") : observed(t);
            var limited = runner.run(probe, arm, Profile.CALLS);
            var triage = runner.run(probe, arm, Profile.TRIAGE);
            assertEquals(4, limited.v2().calls());
            assertEquals(5, triage.v2().calls());
            assertEquals(9, triage.v2().cost());
            assertEquals(Action.NONE, triage.decision().action());
        }
    }
}
