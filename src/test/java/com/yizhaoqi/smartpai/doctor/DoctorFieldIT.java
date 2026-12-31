package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static com.yizhaoqi.smartpai.doctor.DoctorV2.*;
import static com.yizhaoqi.smartpai.doctor.DoctorV2BenchmarkIT.*;
import static org.junit.jupiter.api.Assertions.*;

/** Prediction process. A case is only a factory of scoped reads and an unverified report. */
class DoctorFieldIT {
    private static final ObjectMapper JSON = new ObjectMapper();
    record Ticket(String id, ProbeFactory factory, Symptoms symptoms) {}
    record Prediction(String id, String arm, Profile profile, String stop, Cause cause,
                      Action raw, Gate gate, Action allowed, String execution, Trace trace,
                      List<Read> reads, Boolean sameContent, List<DoctorV2Paid.Usage> usage) {}

    private static List<Ticket> tickets(String suite) throws Exception {
        if (suite.equals("holdout") || suite.equals("confirm")) {
            boolean confirm = suite.equals("confirm");
            var root = Path.of("src/test/resources", confirm ? "kbdoctor-confirm" : "kbdoctor-v3");
            String text = Files.readString(root.resolve(suite+".tsv")).replace("\r\n","\n");
            // Pin the inputs without reading any labels, groups, scenario descriptions or output-derived metadata.
            assertEquals(confirm ? "d564147ac887514a490d505ed07460e58397c41f8010084caa3dfda3b002ca35"
                            : "146d282a04d685ce7b516d53530a7683075781dc679e4a200a8c9cdf8f2af363",
                    DigestUtils.sha256Hex(text));
            var rows = text.lines().skip(1).map(line -> {
                String[] c = line.split("\t", -1);
                assertEquals(13, c.length);
                return new Ticket(c[0], sequence(c), new Symptoms(Scope.valueOf(c[8]), Answer.valueOf(c[9]),
                        Answer.valueOf(c[10]), Missing.valueOf(c[11]), Answer.valueOf(c[12])));
            }).toList();
            assertEquals(confirm ? 30 : 78, rows.size());
            return rows;
        }
        assertTrue(Set.of("test","dev","pilot","regression","challenge").contains(suite));
        // An identical synthetic report for the pre-existing three smoke inputs tests transport only.
        var symptoms = suite.equals("pilot") ? new Symptoms(Scope.TEAM, Answer.YES, Answer.UNKNOWN,
                Missing.PARTIAL, Answer.UNKNOWN) : Symptoms.UNKNOWN;
        return inputs(suite).stream().map(i -> new Ticket(i.id(), i.factory(), symptoms)).toList();
    }

    static Prediction predict(Ticket ticket, String arm, Profile profile, Policy planner, DoctorV2Paid paid) throws Exception {
        boolean blind = arm.endsWith("_BLIND");
        var strategy = Strategy.valueOf(arm.replace("_BLIND", ""));
        var symptoms = blind ? Symptoms.UNKNOWN : ticket.symptoms();
        var meter = new Metered(profile, ticket.factory().create());
        var report = new DoctorV2(JSON, planner).run(meter, strategy, profile, symptoms);
        var trace = report.v2();
        var usage = paid == null ? List.<DoctorV2Paid.Usage>of() : paid.takeTrace();
        assertFalse(meter.limited);
        assertEquals(meter.reads.size(), trace.calls());
        assertEquals(meter.cost, trace.cost());
        assertEquals(symptoms, trace.symptoms());
        assertNotNull(trace.gate());
        if (report.decision().action() != Action.NONE) {
            assertEquals(report.decision().action(), trace.raw());
            assertEquals(trace.raw(), trace.gate().eligible());
            assertEquals(6, report.evidence().size());
        }
        return new Prediction(ticket.id(), arm, profile, report.stop(), report.decision().cause(),
                trace.raw(), trace.gate(), report.decision().action(), "NOT_EXECUTED", trace,
                meter.reads, new DoctorHypotheses(report.evidence()).sameContent(), usage);
    }

    @Test void runField() throws Exception {
        String suite = System.getProperty("kbdoctor.field", "test");
        var cases = tickets(suite);
        boolean live = Boolean.getBoolean("kbdoctor.v2Paid");
        String which = System.getProperty("kbdoctor.profile", "ALL");
        var profiles = which.equals("ALL") ? List.of(Profile.AMPLE, Profile.CALLS, Profile.TRIAGE, Profile.ONE_PASS)
                : List.of(Profile.valueOf(which));
        var arms = Set.of("holdout","confirm").contains(suite) ? List.of("FIXED","BRANCH","ADAPTIVE","BRANCH_BLIND","ADAPTIVE_BLIND")
                : List.of("FIXED","BRANCH","ADAPTIVE");
        if (live) {
            assertTrue(Set.of("true","false").contains(System.getProperty("kbdoctor.thinking","")));
            String modelArm = System.getProperty("kbdoctor.arm", "");
            assertTrue(Set.of("MODEL","MODEL_BLIND").contains(modelArm));
            arms = List.of(modelArm);
        }
        var paid = live ? new DoctorV2Paid(System.getProperty("kbdoctor.model",""),
                Boolean.getBoolean("kbdoctor.thinking"), Integer.getInteger("kbdoctor.maxRequests",0),
                Long.getLong("kbdoctor.maxTokens",0L), Long.getLong("kbdoctor.maxMicros",0L)) : null;
        var planner = live ? paid.v2() : null;
        var directory = Files.createDirectories(Path.of("target","kbdoctor-field"));
        var path = Files.createTempFile(directory, suite + "-" + (live ? arms.get(0) : "offline") + "-", ".json");
        System.out.println("Prediction file " + path);
        List<Prediction> rows = new ArrayList<>();
        int failures = 0, total = cases.size() * profiles.size() * arms.size();
        try {
            batch: for (var p : profiles) for (var c : cases) for (String arm : arms) {
                var row = predict(c,arm,p,planner,paid);
                rows.add(row);
                if (live) {
                    save(path,suite,rows,paid,false);
                    if (row.stop.startsWith("CALL_FAILED") || row.stop.equals("TIMEOUT")) failures++;
                    if (paid.halted() || failures >= 3) break batch;
                }
            }
        } finally {
            save(path,suite,rows,paid,rows.size()==total && (!live || !paid.halted() && failures < 3));
        }
        assertEquals(total,rows.size());
        if (live) assertTrue(!paid.halted() && failures < 3);
    }

    private static void save(Path path, String suite, List<Prediction> rows, DoctorV2Paid paid,
                             boolean complete) throws IOException {
        JSON.writeValue(path.toFile(), Map.of("suite",suite,"rows",rows,"complete",complete,
                "accounting",paid == null ? Map.of("mode","offline") : paid.summary()));
    }
}
