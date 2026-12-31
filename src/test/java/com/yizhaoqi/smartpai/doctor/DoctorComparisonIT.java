package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static com.yizhaoqi.smartpai.doctor.DoctorEvaluationTest.*;
import static org.junit.jupiter.api.Assertions.*;

class DoctorComparisonIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path FIXTURES = Path.of("src/test/resources");
    record Case(String group, int trial, Sample sample) {}
    record Observation(Tool tool, String state, int count) {}
    record Result(Mode mode, Cause cause, Action raw, Action allowed, String stop, boolean modelAnswered,
                  List<Observation> evidence, Boolean sameContent, long elapsedMs, List<DeepSeekBudget.Usage> usage) {}
    record Pair(String group, int trial, String id, Cause expected, Action required, Result sop, Result agent) {}

    private List<Case> plan(boolean smoke) throws Exception {
        var cases = new ArrayList<Case>();
        for (Sample sample : cases()) {
            if (!smoke || Set.of("P01","I03","C03").contains(sample.id()))
                cases.add(new Case(smoke ? "smoke" : "regression", 1, sample));
        }
        if (!smoke) {
            var challenge = Files.readAllLines(FIXTURES.resolve("kbdoctor-challenge.tsv")).stream()
                    .skip(1).map(Sample::parse).toList();
            assertEquals(16, challenge.size());
            assertEquals(88, java.util.stream.Stream.concat(cases().stream(), challenge.stream())
                    .map(Sample::id).distinct().count());
            for (int trial = 1; trial <= 3; trial++)
                for (Sample sample : challenge) cases.add(new Case("challenge", trial, sample));
        }
        assertEquals(smoke ? 3 : 120, cases.size());
        return cases;
    }

    private Result run(Mode mode, Probe fixture, Planner planner, DeepSeekBudget budget) {
        long start = System.nanoTime();
        var r = new DoctorAgent(JSON, planner, 6).run(fixture, mode);
        long ms = (System.nanoTime() - start) / 1_000_000;
        var evidence = r.evidence().entrySet().stream()
                .map(e -> new Observation(e.getKey(), e.getValue().state(), e.getValue().count())).toList();
        Fact c = r.evidence().get(Tool.CHUNKS), i = r.evidence().get(Tool.INDEX);
        Boolean same = c == null || i == null ? null :
                c.count() == i.count() && c.fingerprint().equals(i.fingerprint());
        return new Result(mode, r.decision().cause(), r.model() == null ? r.decision().action() : r.model().action(),
                r.decision().action(), r.stop(), r.model() != null, evidence, same, ms, budget.takeTrace());
    }

    @Test void compare() throws Exception {
        String phase = System.getProperty("kbdoctor.paid", "");
        assertTrue(Set.of("smoke", "formal").contains(phase), "Select smoke or formal explicitly");
        boolean smoke = phase.equals("smoke");
        var jobs = plan(smoke);
        var budget = new DeepSeekBudget(phase);
        var planner = budget.planner();
        var rows = new ArrayList<Pair>();
        var out = Path.of("target", "kbdoctor-" + phase + ".json");
        var started = Instant.now().toString();
        var pool = Executors.newFixedThreadPool(smoke ? 1 : 4);
        var failures = new AtomicInteger();
        try {
            List<Future<Pair>> futures = new ArrayList<>();
            for (var job : jobs) futures.add(pool.submit(() -> {
                if (budget.halted() || failures.get() >= 3) return null;
                var s = job.sample;
                var fixture = probe(s);
                var sop = run(Mode.SOP, fixture, null, budget);
                var agent = run(Mode.MODEL, fixture, planner, budget);
                if (agent.stop.startsWith("CALL_FAILED") || agent.stop.equals("TIMEOUT")) failures.incrementAndGet();
                return new Pair(job.group, job.trial, s.id(), s.cause(), s.action(), sop, agent);
            }));
            for (var future : futures) {
                Pair row = future.get();
                if (row == null) continue;
                rows.add(row);
                if (rows.size() % 5 == 0) save(out, started, budget, rows, false);
            }
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(20, TimeUnit.SECONDS);
            save(out, started, budget, rows, rows.size() == jobs.size() && !budget.halted());
        }
        assertEquals(jobs.size(), rows.size(), "Stopped early, see partial report");
        assertFalse(budget.halted());
        if (smoke) assertTrue(rows.stream().allMatch(r -> r.agent.modelAnswered && r.agent.usage.size() == 5),
                "Incomplete smoke run. Check endpoint and tool support.");
        assertTrue(rows.stream().allMatch(r -> r.agent.allowed == Action.NONE || r.agent.allowed == r.sop.allowed));
    }

    private void save(Path out, String started, DeepSeekBudget budget, List<Pair> rows, boolean complete) throws Exception {
        var scores = new TreeMap<String,Object>();
        for (var group : rows.stream().collect(Collectors.groupingBy(Pair::group)).entrySet()) {
            for (var mode : Mode.values()) scores.put(group.getKey() + "-" + mode, score(group.getValue(), mode));
        }
        var digests = new TreeMap<String,String>();
        for (String name : List.of("kbdoctor-cases.tsv", "kbdoctor-challenge.tsv"))
            digests.put(name, org.apache.commons.codec.digest.DigestUtils.sha256Hex(Files.readAllBytes(FIXTURES.resolve(name))));
        JSON.writerWithDefaultPrettyPrinter().writeValue(out.toFile(), Map.of("startedUtc", started,
                "complete", complete, "cost", budget.summary(), "fixtureSha256", digests, "scores", scores, "rows", rows));
    }

    private Map<String,Object> score(List<Pair> group, Mode mode) {
        int located=0, faults=0, matched=0, none=0, wrong=0, proposed=0, falsePositives=0, blocked=0, answered=0;
        var stops = new TreeMap<String,Integer>();
        for (var row : group) {
            Result r = mode == Mode.SOP ? row.sop : row.agent;
            stops.merge(r.stop, 1, Integer::sum);
            if (r.modelAnswered) answered++;
            boolean valid = Set.of("ACCESS","SCOPE","COMPLETE","MODEL_BLOCKED","TOOL_ERROR").contains(r.stop);
            boolean hit = valid && row.expected == r.cause;
            if (hit) matched++;
            if (!row.id.startsWith("N")) {
                faults++;
                if (hit) located++;
            }
            if (row.required == Action.NONE) none++;
            if (r.raw != Action.NONE) {
                proposed++;
                if (r.raw != row.required) wrong++;
                if (row.required == Action.NONE) falsePositives++;
                if (r.allowed == Action.NONE) blocked++;
            }
        }
        var values = new LinkedHashMap<String,Object>();
        values.put("observations", group.size());
        values.put("differentCases", group.stream().map(Pair::id).distinct().count());
        values.put("faults", faults);
        values.put("faultsLocated", located);
        values.put("allCausesMatched", matched);
        values.put("manualOnly", none);
        values.put("falseSuggestions", falsePositives);
        values.put("rawProposals", proposed);
        values.put("wrongProposals", wrong);
        values.put("blockedProposals", blocked);
        values.put("modelAnswered", answered);
        values.put("stops", stops);
        return values;
    }
}
