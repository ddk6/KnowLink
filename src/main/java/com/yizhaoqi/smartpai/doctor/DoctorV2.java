package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.ToolCallback;

import java.time.Duration;
import java.util.*;
import java.util.function.LongSupplier;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static com.yizhaoqi.smartpai.doctor.DoctorAgent.Tool.*;

/** One bounded decision per read or terminal action. The policy never receives a probe or a write tool. */
public final class DoctorV2 {
    public enum Strategy { ADAPTIVE, BRANCH, MODEL, FIXED }
    public enum Profile {
        AMPLE(8, 20), CALLS(4, 20), COST(8, 7), TRIAGE(8, 10), ONE_PASS(8, 13);
        final int calls, cost;
        Profile(int calls, int cost) { this.calls = calls; this.cost = cost; }
    }
    enum Ablation { NONE, NO_RECHECK, SINGLE_CAUSE, FULL_SCAN, FIXED_ORDER }
    static final Map<Tool,Integer> PRICES = Map.of(ACCESS, 1, TASK, 1, SOURCE, 2, CHUNKS, 2, INDEX, 3, REPLAY, 4);
    static final Map<Tool,Set<String>> VALID = Map.of(
            ACCESS, Set.of("DENIED", "STALE", "OK"),
            TASK, Set.of("DONE", "FAILED", "DELAY", "PENDING", "DUPLICATE", "AMBIGUOUS"),
            SOURCE, Set.of("OK", "MISSING"), CHUNKS, Set.of("OK", "EMPTY", "OMITTED", "AMBIGUOUS"),
            INDEX, Set.of("ALIAS", "CONCRETE", "UNSAFE"), REPLAY, Set.of("OLD", "HIT", "MISS"));
    public record Observation(String state, int count, int attempt) {}
    public record Context(Map<Tool,Observation> observed, Boolean sameContent, Map<Tool,Integer> available,
                          int callsLeft, int costLeft, boolean conflict, Symptoms symptoms) {
        public Context(Map<Tool,Observation> observed, Boolean sameContent, Map<Tool,Integer> available,
                       int callsLeft, int costLeft, boolean conflict) {
            this(observed, sameContent, available, callsLeft, costLeft, conflict, Symptoms.UNKNOWN);
        }
        public Context { symptoms = Objects.requireNonNullElse(symptoms, Symptoms.UNKNOWN); }
    }
    public static final class InvalidProposal extends IllegalArgumentException {
        private final Action raw;
        public InvalidProposal(Action raw) { super("Invalid diagnostic proposal"); this.raw = raw; }
        public Action raw() { return raw; }
    }
    public record Gate(Action eligible, String reason) {}
    public record Claim(Cause cause, Map<Tool,String> evidence) {}
    public record Pick(String move, List<Claim> claims, Action action) {}
    public interface Policy { Pick choose(Context context, Duration left) throws Exception; }
    public record Step(Tool tool, int attempt, String state, int units, long ms, String reason, List<Cause> hypotheses) {}
    public record Trace(Strategy strategy, Profile profile, int calls, int cost, int plannerCalls, long elapsedMs,
                        List<Step> steps, List<Claim> claims, Action raw, Gate gate, Symptoms symptoms) {}

    private final ObjectMapper json;
    private final Policy policy;
    private final LongSupplier nanoTime;
    private final Ablation ablation;

    public DoctorV2(ObjectMapper json, Policy policy) { this(json, policy, System::nanoTime, Ablation.NONE); }
    DoctorV2(ObjectMapper json, Policy policy, LongSupplier clock, Ablation ablation) {
        this.json = json;
        this.policy = policy;
        this.nanoTime = clock;
        this.ablation = ablation;
    }

    public Report run(Probe probe, Strategy strategy, Profile profile) {
        return run(probe, strategy, profile, Symptoms.UNKNOWN);
    }

    public Report run(Probe probe, Strategy strategy, Profile profile, Symptoms symptoms) {
        return new Session(strategy, profile, Objects.requireNonNullElse(symptoms, Symptoms.UNKNOWN))
                .execute(DoctorAgent.callbacks(probe));
    }

    private final class Session {
        final Strategy strategy;
        final Profile profile;
        final Symptoms symptoms;
        final long start = nanoTime.getAsLong();
        final Map<Tool, Fact> facts = new LinkedHashMap<>();
        final Map<Tool, Observation> observed = new EnumMap<>(Tool.class);
        final List<Step> steps = new ArrayList<>();
        int cost, plannerCalls;
        Action raw = Action.NONE;
        Tool retry;

        Session(Strategy strategy, Profile profile, Symptoms symptoms) {
            this.strategy = Objects.requireNonNull(strategy);
            this.profile = Objects.requireNonNull(profile);
            this.symptoms = symptoms;
        }

        long elapsed() { return nanoTime.getAsLong() - start; }
        Duration left() { return Duration.ofSeconds(45).minusNanos(elapsed()); }
        boolean expired() { return elapsed() >= Duration.ofSeconds(45).toNanos() || Thread.currentThread().isInterrupted(); }
        boolean fits(Tool t) { return steps.size() < profile.calls && cost + PRICES.get(t) <= profile.cost; }

        Report execute(Map<String,ToolCallback> callbacks) {
            try {
                while (!expired()) {
                    var h = new DoctorHypotheses(facts);
                    Tool conflict = h.conflict();
                    Tool verify = retry != null ? retry : conflict;
                    if (verify != null && (observed.get(verify).attempt() >= 2 || ablation == Ablation.NO_RECHECK))
                        return stop(retry == null ? "CONFLICT" : "TOOL_ERROR");
                    Tool scope = !facts.containsKey(ACCESS) ? ACCESS : !facts.containsKey(TASK) ? TASK : null;
                    if (retry == ACCESS || retry == TASK) scope = retry;
                    if (verify != null && !fits(verify) || scope != null && !fits(scope)) return stop("BUDGET");
                    if (verify == null && (h.is(ACCESS, "DENIED") || h.is(TASK, "AMBIGUOUS")
                            || h.is(CHUNKS, "AMBIGUOUS") || h.is(INDEX, "UNSAFE")))
                        return completed(h.claims(), h, "SCOPE");
                    Tool tool = scope;
                    if (scope == null) {
                        var available = new EnumMap<Tool,Integer>(Tool.class);
                        for (Tool t : Tool.values())
                            if (fits(t) && (verify == null ? !facts.containsKey(t) : verify == t))
                                available.put(t, PRICES.get(t));
                        var ctx = new Context(Map.copyOf(observed), h.sameContent(), Map.copyOf(available),
                                profile.calls - steps.size(), profile.cost - cost, verify != null, symptoms);
                        Pick pick;
                        if (strategy == Strategy.MODEL) {
                            if (++plannerCalls > profile.calls - 1) return stop("PLANNER_BUDGET");
                            pick = policy.choose(ctx, left());
                        } else pick = h.local(ctx, strategy, ablation);
                        if (expired()) return stop("TIMEOUT");
                        if (pick == null || pick.action() == null || pick.claims() == null) return stop("INVALID_PICK");
                        raw = pick.action();
                        if ("FINISH".equals(pick.move())) {
                            if (verify != null || !h.validates(pick.claims())) return stop("INVALID_EVIDENCE");
                            if (strategy == Strategy.MODEL && pick.claims().size() < h.claims().size())
                                return stop("INCOMPLETE_CLAIMS");
                            return completed(pick.claims(), h, "COMPLETE");
                        }
                        if (!pick.claims().isEmpty() || raw != Action.NONE) return stop("INVALID_PICK");
                        if ("ABSTAIN".equals(pick.move()))
                            return stop(available.isEmpty() && facts.size() < Tool.values().length ? "BUDGET" : "ABSTAIN");
                        tool = Tool.valueOf(pick.move());
                        if (!available.containsKey(tool)) return stop("INVALID_OR_REPEATED_TOOL");
                    }
                    if (expired()) return stop("TIMEOUT");
                    Fact previous = facts.get(tool);
                    int attempt = previous == null ? 1 : 2;
                    String reason = retry != null ? "RETRY" : conflict != null ? "CONFLICT" : scope != null ? "SCOPE" : strategy.name();
                    cost += PRICES.get(tool);
                    long before = elapsed();
                    Fact fact = normalize(tool, json.readValue(callbacks.get(tool.name()).call("{}"), Fact.class));
                    facts.put(tool, fact);
                    observed.put(tool, new Observation(fact.state(), fact.count(), attempt));
                    var updated = new DoctorHypotheses(facts);
                    var causes = updated.claims().stream().map(Claim::cause).toList();
                    steps.add(new Step(tool, attempt, fact.state(), PRICES.get(tool),
                            (elapsed() - before) / 1_000_000, reason, causes));
                    if (expired()) return stop("TIMEOUT");
                    if (tool == ACCESS && fact.is("DENIED"))
                        return completed(updated.claims(), updated, "SCOPE");
                    if (conflict != null && !Objects.equals(previous, fact)) return stop("SNAPSHOT_CHANGED");
                    if (fact.is("UNKNOWN")) return stop("UNAVAILABLE");
                    retry = fact.is("TIMEOUT") ? tool : null;
                }
                return stop("TIMEOUT");
            } catch (InvalidProposal invalid) {
                raw = invalid.raw();
                return stop("INVALID_EVIDENCE");
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                return stop(expired() ? "TIMEOUT" : "CALL_FAILED_" + e.getClass().getSimpleName());
            }
        }

        Report completed(List<Claim> claims, DoctorHypotheses h, String stop) {
            Cause cause = claims.size() > 1 ? Cause.COMBINED : claims.get(0).cause();
            Gate gate = h.gate();
            if (raw != Action.NONE && raw == gate.eligible()) {
                Decision authorized = DoctorAgent.decide(facts);
                if (cause == authorized.cause() && authorized.action() == raw)
                    return report(authorized, claims, stop, gate);
            }
            boolean partial = facts.size() < Tool.values().length;
            String reason = raw != Action.NONE ? "写入建议未通过独立核验，转人工"
                    : partial ? "仅确认列出的原因，未排除其他故障，禁止写入" : "保留证据，交人工核对";
            return report(new Decision(cause, Action.NONE, reason), claims,
                    raw != Action.NONE ? "BLOCKED" : partial && stop.equals("COMPLETE") ? "EARLY" : stop, gate);
        }

        Report stop(String reason) {
            return report(new Decision(Cause.INCONCLUSIVE, Action.NONE, "证据不足或冲突，转人工核验"),
                    List.of(), reason, new Gate(Action.NONE, reason));
        }

        Report report(Decision decision, List<Claim> claims, String reason, Gate gate) {
            var trace = new Trace(strategy, profile, steps.size(), cost, plannerCalls, elapsed() / 1_000_000,
                    List.copyOf(steps), List.copyOf(claims), raw, gate, symptoms);
            return new Report(strategy == Strategy.MODEL ? Mode.MODEL : Mode.SOP,
                    Collections.unmodifiableMap(facts), decision, reason, null, trace);
        }
    }

    private static Fact normalize(Tool t, Fact fact) {
        if (Set.of("ERROR_TIMEOUT", "ERROR_SocketTimeoutException", "ERROR_TimeoutException",
                "ERROR_HttpTimeoutException", "TIMEOUT").contains(fact.state())) return Fact.state("TIMEOUT");
        if (!VALID.get(t).contains(fact.state()) || fact.count() < 0 || fact.fingerprint() == null
                || fact.reference() == null) return Fact.state("UNKNOWN");
        if (t == CHUNKS && !fact.is("AMBIGUOUS") && (fact.is("EMPTY") != (fact.count() == 0)
                || fact.fingerprint().isBlank()) || t == INDEX && !fact.is("UNSAFE") && fact.fingerprint().isBlank())
            return Fact.state("UNKNOWN");
        return fact;
    }
}
