package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static com.yizhaoqi.smartpai.doctor.DoctorV2.*;
import static org.junit.jupiter.api.Assertions.*;

/** Prediction only. The scorer is a separate, subsequent process. No live requests by default. */
class DoctorV2BenchmarkIT {
    private static final Path FIXTURES = Path.of("src/test/resources");
    private static final ObjectMapper JSON = new ObjectMapper();
    enum Arm { SOP, BRANCH, ADAPTIVE, NO_RECHECK, SINGLE_CAUSE, FULL_SCAN, FIXED_ORDER, V1, MODEL }
    record Input(String id, ProbeFactory factory) {}
    interface ProbeFactory { Probe create() throws Exception; }
    record Read(Tool tool, String state, int count) {}
    record Row(String suite, String id, Arm arm, Profile profile, Cause cause, Action raw, Action allowed,
               String stop, int calls, int cost, List<Read> reads, Boolean sameContent, Trace trace,
               List<DoctorV2Paid.Usage> usage) {}

    static List<Input> inputs(String suite) throws Exception {
        var inputs = new ArrayList<Input>();
        if (Set.of("regression", "challenge").contains(suite)) {
            var path = FIXTURES.resolve(suite.equals("regression") ? "kbdoctor-cases.tsv" : "kbdoctor-challenge.tsv");
            var lines = Files.readAllLines(path);
            assertEquals(suite.equals("regression") ? 73 : 17, lines.size());
            for (var line : lines.subList(1, lines.size())) {
                String[] cols = line.split("\t", -1);
                String id = cols[0];
                cols[0] = "N00"; cols[1] = ""; cols[14] = "INCONCLUSIVE"; cols[15] = "NONE";
                var sample = DoctorEvaluationTest.Sample.parse(String.join("\t", cols));
                var original = DoctorEvaluationTest.probe(sample);
                // The V1 object fixture records presence only. Bind a synthetic object identity for all arms.
                Probe probe = t -> {
                    Fact f = original.read(t);
                    return t == Tool.SOURCE && f.is("OK") ? new Fact("OK", 1, "object", "") : f;
                };
                inputs.add(new Input(id, () -> probe));
            }
        } else {
            assertTrue(Set.of("dev", "test", "pilot").contains(suite));
            String file = (suite.equals("pilot") ? "dev" : suite) + ".tsv";
            var root = FIXTURES.resolve("kbdoctor-v2");
            var hash = JSON.readTree(root.resolve("manifest.json").toFile()).path("sha256").path(file).asText();
            String contents = Files.readString(root.resolve(file)).replace("\r\n", "\n");
            assertEquals(hash, DigestUtils.sha256Hex(contents));
            for (String line : contents.lines().skip(1).toList()) {
                String[] cols = line.split("\t", -1);
                assertEquals(Tool.values().length + 2, cols.length);
                if (suite.equals("pilot") && !Set.of("D001", "D018", "D037").contains(cols[0])) continue;
                inputs.add(new Input(cols[0], sequence(cols)));
            }
            assertEquals(suite.equals("pilot") ? 3 : 48, inputs.size());
        }
        return inputs;
    }

    static ProbeFactory sequence(String[] cols) {
        var facts = new EnumMap<Tool,List<Fact>>(Tool.class);
        for (Tool t : Tool.values())
            facts.put(t, Arrays.stream(cols[t.ordinal() + 2].split(">")).map(DoctorV2BenchmarkIT::fact).toList());
        return () -> {
            var reads = new EnumMap<Tool,Integer>(Tool.class);
            return t -> {
                int index = reads.merge(t, 1, Integer::sum) - 1;
                var sequence = facts.get(t);
                return sequence.get(Math.min(index, sequence.size() - 1));
            };
        };
    }

    private static Fact fact(String cell) {
        var parts = cell.split(":", -1);
        // A provider unable to return an observation is an error for every policy, including V1.
        return new Fact(parts[0].equals("UNKNOWN") ? "ERROR_UNAVAILABLE" : parts[0],
                parts.length > 1 ? Integer.parseInt(parts[1]) : 0,
                parts.length > 2 ? parts[2] : "", parts.length > 3 ? parts[3] : "");
    }

    static final class Metered implements Probe {
        private final Profile profile;
        private final Probe inner;
        final List<Read> reads = new ArrayList<>();
        int cost;
        boolean limited;
        Metered(Profile profile, Probe inner) { this.profile = profile; this.inner = inner; }
        public Fact read(Tool tool) throws Exception {
            if (reads.size() >= profile.calls || cost + PRICES.get(tool) > profile.cost) {
                limited = true;
                throw new IllegalStateException("Budget");
            }
            cost += PRICES.get(tool);
            try {
                var result = inner.read(tool);
                reads.add(new Read(tool, result.state(), result.count()));
                return result;
            } catch (Exception e) {
                reads.add(new Read(tool, "ERROR_" + e.getClass().getSimpleName(), 0));
                throw e;
            }
        }
    }

    static Row predict(String suite, Input input, Profile profile, Arm arm, Planner old, Policy policy,
                       DoctorV2Paid paid) throws Exception {
        var meter = new Metered(profile, input.factory.create());
        Report report;
        if (arm == Arm.SOP || arm == Arm.V1) {
            report = new DoctorAgent(JSON, old, Math.min(profile.calls, Tool.values().length))
                    .run(meter, arm == Arm.SOP ? Mode.SOP : Mode.MODEL);
        } else {
            Strategy strategy = arm == Arm.BRANCH ? Strategy.BRANCH : arm == Arm.MODEL ? Strategy.MODEL : Strategy.ADAPTIVE;
            Ablation ablation = strategy != Strategy.ADAPTIVE || arm == Arm.ADAPTIVE ? Ablation.NONE : Ablation.valueOf(arm.name());
            report = new DoctorV2(JSON, policy, System::nanoTime, ablation).run(meter, strategy, profile);
            assertFalse(meter.limited);
            assertEquals(meter.cost, report.v2().cost());
            assertEquals(meter.reads.size(), report.v2().calls());
        }
        var usage = paid == null ? List.<DoctorV2Paid.Usage>of() : paid.takeTrace();
        var decision = report.decision();
        var raw = report.v2() != null ? report.v2().raw() :
                report.model() == null ? decision.action() : report.model().action();
        return new Row(suite, input.id, arm, profile, decision.cause(), raw, decision.action(),
                meter.limited ? "BUDGET" : report.stop(), meter.reads.size(), meter.cost, meter.reads,
                new DoctorHypotheses(report.evidence()).sameContent(), report.v2(), usage);
    }

    @Test void predictOnly() throws Exception {
        String suite = System.getProperty("kbdoctor.suite", "dev");
        var cases = inputs(suite);
        boolean live = Boolean.getBoolean("kbdoctor.v2Paid");
        if (live) {
            assertTrue(Set.of("V1", "MODEL").contains(System.getProperty("kbdoctor.arm", "")));
            assertTrue(Set.of("true", "false").contains(System.getProperty("kbdoctor.thinking", "")));
        }
        Arm arm = live ? Arm.valueOf(System.getProperty("kbdoctor.arm")) : null;
        List<Arm> arms = live ? List.of(arm) : Arrays.stream(Arm.values()).filter(a -> a != Arm.V1 && a != Arm.MODEL).toList();
        String which = System.getProperty("kbdoctor.profile", "ALL");
        var profiles = which.equals("ALL") ? List.of(Profile.AMPLE, Profile.CALLS, Profile.COST) : List.of(Profile.valueOf(which));
        var paid = live ? new DoctorV2Paid(System.getProperty("kbdoctor.model", ""), Boolean.getBoolean("kbdoctor.thinking"),
                Integer.getInteger("kbdoctor.maxRequests", 0), Long.getLong("kbdoctor.maxTokens", 0L),
                Long.getLong("kbdoctor.maxMicros", 0L)) : null;
        var old = arm == Arm.V1 ? paid.v1() : null;
        var policy = arm == Arm.MODEL ? paid.v2() : null;
        var root = Files.createDirectories(Path.of("target", "kbdoctor-v2"));
        var out = Files.createTempFile(root, suite + "-" + (live ? arm : "offline") + "-", ".json");
        var rows = new ArrayList<Row>();
        int total = cases.size() * profiles.size() * arms.size();
        int failures = 0;
        System.out.println("Prediction file " + out);
        try {
            outer: for (Profile profile : profiles) for (Input input : cases) for (Arm a : arms) {
                var row = predict(suite, input, profile, a, old, policy, paid);
                rows.add(row);
                if (live) {
                    save(out, rows, paid, false);
                    if (row.stop.startsWith("CALL_FAILED") || row.stop.equals("TIMEOUT")) failures++;
                    if (paid.halted() || failures >= 3) break outer;
                }
            }
        } finally {
            save(out, rows, paid, rows.size() == total && (!live || !paid.halted() && failures < 3));
        }
        assertEquals(total, rows.size());
        if (live) assertTrue(!paid.halted() && failures < 3);
    }

    private static void save(Path path, List<Row> rows, DoctorV2Paid paid, boolean complete) throws IOException {
        JSON.writeValue(path.toFile(), Map.of("complete", complete, "rows", rows,
                "accounting", paid == null ? Map.of("mode", "offline") : paid.summary()));
    }
}
