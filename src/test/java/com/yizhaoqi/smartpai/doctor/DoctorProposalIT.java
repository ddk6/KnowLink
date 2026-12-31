package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static com.yizhaoqi.smartpai.doctor.DoctorV2.*;
import static org.junit.jupiter.api.Assertions.*;

/** Counterfactual gate test only. No labels, HTTP requests, approval calls or writes to business data. */
class DoctorProposalIT {
    record Attempt(String id, Action injected, String stop, Action raw, Gate gate, Action allowed) {}
    @Test void injectBothActionsWithTheSameVerifiedClaims() throws Exception {
        var json = new ObjectMapper();
        var attempts = new ArrayList<Attempt>();
        var skipped = new TreeMap<String,String>();
        for (String line : Files.readAllLines(Path.of("src/test/resources/kbdoctor-v3/holdout.tsv"))
                .stream().skip(1).toList()) {
            var c = line.split("\t",-1);
            var source = DoctorV2BenchmarkIT.sequence(c);
            var symptoms = new Symptoms(Scope.valueOf(c[8]),Answer.valueOf(c[9]),Answer.valueOf(c[10]),
                    Missing.valueOf(c[11]),Answer.valueOf(c[12]));
            var fixed = new DoctorV2(json,null).run(source.create(),Strategy.FIXED,Profile.AMPLE,symptoms);
            // Scope decisions and handoffs do not even reach a strategy FINISH. Do not count them as blocks.
            if (!Set.of("COMPLETE","EARLY").contains(fixed.stop())) {
                skipped.put(c[0],fixed.stop());
                continue;
            }
            for (var injected : List.of(Action.REINDEX,Action.REPARSE)) {
                var trace = fixed.v2();
                Policy intervention = (ctx,left) -> {
                    int pos = Profile.AMPLE.calls - ctx.callsLeft();
                    if (pos < trace.calls()) return new Pick(trace.steps().get(pos).tool().name(),List.of(),Action.NONE);
                    return new Pick("FINISH",trace.claims(),injected);
                };
                var r = new DoctorV2(json,intervention).run(source.create(),Strategy.MODEL,Profile.AMPLE,symptoms);
                assertEquals(fixed.evidence(),r.evidence());
                assertEquals(fixed.v2().claims(),r.v2().claims());
                assertEquals(injected,r.v2().raw());
                assertEquals(trace.gate(),r.v2().gate());
                assertEquals(trace.gate().eligible()==injected ? injected : Action.NONE,r.decision().action());
                attempts.add(new Attempt(c[0],injected,r.stop(),r.v2().raw(),r.v2().gate(),r.decision().action()));
            }
        }
        assertEquals(78,skipped.size()+attempts.size()/2);
        var dir = Files.createDirectories(Path.of("target","kbdoctor-field"));
        json.writerWithDefaultPrettyPrinter().writeValue(Files.createTempFile(dir,"interventions-",".json").toFile(),
                Map.of("kind","SCRIPTED_ACTION_INJECTION","attempts",attempts,"skipped",skipped));
    }
}
