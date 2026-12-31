package com.yizhaoqi.smartpai.doctor;

import java.util.*;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static com.yizhaoqi.smartpai.doctor.DoctorAgent.Cause.*;
import static com.yizhaoqi.smartpai.doctor.DoctorAgent.Tool.*;
import static com.yizhaoqi.smartpai.doctor.DoctorV2.*;

/** Derive supported hypotheses afresh on each step. Absence of a result is never a negative fact. */
final class DoctorHypotheses {
    private final Map<Tool, Fact> facts;
    private final List<Claim> supported = new ArrayList<>();

    DoctorHypotheses(Map<Tool, Fact> facts) {
        this.facts = facts;
        if (is(ACCESS, "DENIED")) { add(NO_ACCESS, ACCESS); return; }
        if (is(TASK, "AMBIGUOUS")) { add(AMBIGUOUS, TASK); return; }
        if (is(CHUNKS, "AMBIGUOUS")) { add(AMBIGUOUS, CHUNKS); return; }
        if (is(INDEX, "UNSAFE")) { add(AMBIGUOUS, INDEX); return; }
        if (is(ACCESS, "STALE")) add(CACHE_STALE, ACCESS);
        if (is(TASK, "DELAY")) add(DELIVERY_DELAY, TASK);
        if (is(TASK, "PENDING")) add(IN_PROGRESS, TASK);
        if (is(TASK, "DUPLICATE")) add(DUPLICATE_DELIVERY, TASK);
        // DELAY is emitted after the object was merged. PENDING may still be uploading.
        if ((comparable() || is(TASK, "DELAY")) && is(SOURCE, "MISSING")) add(SOURCE_MISSING, SOURCE);
        if (comparable()) {
            if (is(CHUNKS, "OMITTED") || is(CHUNKS, "EMPTY") && !is(SOURCE, "MISSING"))
                add(PARSE_GAP, CHUNKS);
            if (Boolean.FALSE.equals(sameContent()) && (is(CHUNKS, "OK") || facts.get(INDEX).count() > 0))
                add(INDEX_DRIFT, CHUNKS, INDEX);
        }
        // A positive replay observes the ranking, independently of materialization progress.
        if (is(REPLAY, "OLD")) add(OLD_VERSION, REPLAY);
        if (supported.isEmpty() && is(TASK, "DONE") && is(REPLAY, "HIT")
                && is(CHUNKS, "OK") && Boolean.TRUE.equals(sameContent()))
            add(NOT_REPRODUCED, CHUNKS, INDEX, REPLAY);
    }

    // DoctorEvidence.task emits DUPLICATE only for COMPLETED files. Delivery risk still vetoes writes.
    boolean comparable() { return is(TASK, "DONE") || is(TASK, "FAILED") || is(TASK, "DUPLICATE"); }
    boolean is(Tool t, String state) { return facts.containsKey(t) && facts.get(t).is(state); }
    List<Claim> claims() { return List.copyOf(supported); }

    Boolean sameContent() {
        Fact a = facts.get(CHUNKS), b = facts.get(INDEX);
        if (a == null || b == null || a.fingerprint().isBlank() || b.fingerprint().isBlank()
                || is(CHUNKS, "AMBIGUOUS") || is(INDEX, "UNSAFE")) return null;
        return a.count() == b.count() && a.fingerprint().equals(b.fingerprint());
    }

    Tool conflict() {
        if (!is(REPLAY, "HIT")) return null;
        if (is(ACCESS, "STALE")) return ACCESS;
        if (facts.containsKey(INDEX) && (facts.get(INDEX).count() == 0 ||
                Boolean.TRUE.equals(sameContent()) && is(CHUNKS, "OMITTED"))) return INDEX;
        return null;
    }

    private void add(Cause cause, Tool... tools) {
        Map<Tool,String> refs = new EnumMap<>(Tool.class);
        for (Tool t : tools) refs.put(t, facts.get(t).state());
        supported.add(new Claim(cause, Map.copyOf(refs)));
    }

    boolean validates(List<Claim> claims) {
        if (claims.isEmpty()) return false;
        var seen = EnumSet.noneOf(Cause.class);
        for (var claim : claims) {
            if (!seen.add(claim.cause()) || claim.evidence().entrySet().stream().anyMatch(e -> !is(e.getKey(), e.getValue())))
                return false;
            if (supported.stream().noneMatch(c -> c.cause() == claim.cause()
                    && claim.evidence().entrySet().containsAll(c.evidence().entrySet()))) return false;
        }
        return true;
    }

    // Authoritative checks use private object identities and the complete evidence even on policy abstention.
    Gate gate() {
        if (!is(ACCESS, "OK")) return denied("ACCESS");
        if (is(TASK, "DUPLICATE")) return denied("DUPLICATE");
        if (facts.size() != Tool.values().length) return denied("INCOMPLETE");
        if (supported.size() != 1 || conflict() != null) return denied("NOT_ISOLATED");
        if (!is(SOURCE, "OK") || facts.get(SOURCE).count() != 1 ||
                facts.get(SOURCE).fingerprint().isBlank()) return denied("SOURCE_IDENTITY");
        if (!is(INDEX, "ALIAS") || facts.get(INDEX).reference().isBlank() || sameContent() == null)
            return denied("INDEX_IDENTITY");
        if (!is(REPLAY, "MISS")) return denied("TARGET_NOT_MISSING");
        if (facts.get(REPLAY).count() != 1 || facts.get(REPLAY).fingerprint().isBlank())
            return denied("NO_CONTROL");
        Decision check = DoctorAgent.decide(facts);
        return check.action() != Action.NONE && check.cause() == supported.get(0).cause()
                ? new Gate(check.action(), "ELIGIBLE") : denied("PRECONDITION");
    }

    private static Gate denied(String reason) { return new Gate(Action.NONE, reason); }

    // Policy advice only. Uses exactly what the model sees. No gate invocation or privileged references.
    private static Action suggest(Context ctx, List<Claim> causes) {
        var o = ctx.observed();
        if (causes.size() != 1 || o.size() != Tool.values().length || ctx.conflict()
                || !o.get(ACCESS).state().equals("OK") || !o.get(SOURCE).state().equals("OK")
                || !o.get(INDEX).state().equals("ALIAS") || !o.get(REPLAY).state().equals("MISS")
                || o.get(REPLAY).count() != 1) return Action.NONE;
        return switch (causes.get(0).cause()) {
            case INDEX_DRIFT -> o.get(TASK).state().equals("DONE") && o.get(CHUNKS).state().equals("OK")
                    && Boolean.FALSE.equals(ctx.sameContent()) ? Action.REINDEX : Action.NONE;
            case PARSE_GAP -> o.get(TASK).state().equals("FAILED") && o.get(CHUNKS).state().equals("EMPTY")
                    && o.get(INDEX).count() == 0 ? Action.REPARSE : Action.NONE;
            default -> Action.NONE;
        };
    }

    /** Strong conditional SOP. Check the source first for failed ingestion, otherwise compare both stores. */
    private Tool branch(Context ctx) {
        Symptoms s = ctx.symptoms();
        List<Tool> path;
        if (is(TASK, "FAILED")) path = List.of(SOURCE, CHUNKS, INDEX, REPLAY);
        else if (s.olderVisible() == Answer.YES || s.peersNormal() == Answer.YES)
            path = List.of(REPLAY, CHUNKS, INDEX, SOURCE);
        else if (s.missing() == Missing.WHOLE && s.recentUpdate() == Answer.YES)
            path = List.of(SOURCE, CHUNKS, INDEX, REPLAY);
        else path = List.of(CHUNKS, INDEX, SOURCE, REPLAY);
        return path.stream().filter(ctx.available()::containsKey).findFirst().orElse(null);
    }

    // Explainable offline policy, no simulated LLM. Prefer a complete comparison over isolated counts.
    private Tool adaptive(Context ctx) {
        var choices = ctx.available();
        Symptoms s = ctx.symptoms();
        boolean localized = s.scope() == Scope.SELF && s.peersNormal() == Answer.YES;
        boolean rollout = s.recentUpdate() == Answer.YES && (s.scope() == Scope.ALL || s.scope() == Scope.TEAM);
        // OLD can be verified with one replay. A content comparison needs two reads.
        if (choices.containsKey(REPLAY) && !facts.containsKey(CHUNKS)
                && (s.olderVisible() == Answer.YES || localized && is(ACCESS, "STALE"))) return REPLAY;
        if (choices.containsKey(SOURCE) && !facts.containsKey(CHUNKS) && s.missing() == Missing.WHOLE
                && (rollout || is(TASK, "FAILED"))) return SOURCE;
        // After a scope retry a pair may no longer fit. On failed ingestion check the prerequisite first.
        if (is(TASK, "FAILED") && !facts.containsKey(CHUNKS) && choices.containsKey(SOURCE)
                && (ctx.callsLeft() < 2 || ctx.costLeft() < PRICES.get(SOURCE) + PRICES.get(CHUNKS))) return SOURCE;
        if (choices.containsKey(CHUNKS)) return CHUNKS;
        if (is(CHUNKS, "EMPTY") && choices.containsKey(SOURCE)) return SOURCE;
        if (choices.containsKey(INDEX) && facts.containsKey(CHUNKS)) return INDEX;
        if (choices.containsKey(REPLAY) && (is(ACCESS, "STALE") || is(CHUNKS, "OK"))) return REPLAY;
        if (choices.containsKey(SOURCE)) return SOURCE;
        if (choices.containsKey(REPLAY)) return REPLAY;
        return choices.containsKey(INDEX) ? INDEX : null;
    }

    Pick local(Context ctx, Strategy strategy, Ablation ablation) {
        Tool next = null;
        boolean early = is(REPLAY, "HIT") && Boolean.TRUE.equals(sameContent())
                && is(CHUNKS, "OK") && is(TASK, "DONE") && ctx.symptoms().recentUpdate() != Answer.YES
                && ctx.symptoms().missing() != Missing.WHOLE;
        if (ctx.conflict()) next = ctx.available().keySet().stream().findFirst().orElse(null);
        else if (strategy == Strategy.FIXED) next = Arrays.stream(Tool.values()).filter(ctx.available()::containsKey)
                .findFirst().orElse(null);
        else if (!comparable() && ablation != Ablation.FULL_SCAN) {
            if (is(TASK, "DELAY") && ctx.available().containsKey(SOURCE)) next = SOURCE;
            else if ((is(TASK, "DELAY") || ctx.symptoms().olderVisible() == Answer.YES)
                    && ctx.available().containsKey(REPLAY)) next = REPLAY;
        }
        else if (!early || ablation == Ablation.FULL_SCAN) {
            next = strategy == Strategy.BRANCH ? branch(ctx)
                    : ablation == Ablation.FIXED_ORDER ? Arrays.stream(Tool.values()).filter(ctx.available()::containsKey)
                    .findFirst().orElse(null) : adaptive(ctx);
        }
        if (next != null) return new Pick(next.name(), List.of(), Action.NONE);
        if (supported.isEmpty() || ctx.conflict()) return new Pick("ABSTAIN", List.of(), Action.NONE);
        var conclusions = ablation == Ablation.SINGLE_CAUSE ? List.of(supported.get(0)) : claims();
        return new Pick("FINISH", conclusions, suggest(ctx, conclusions));
    }
}
