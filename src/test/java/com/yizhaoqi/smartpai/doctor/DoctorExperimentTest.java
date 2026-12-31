package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static org.junit.jupiter.api.Assertions.*;

class DoctorExperimentTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void reservesForUnansweredRequestsAndStopsOnAnomalousUsage() throws Exception {
        DeepSeekBudget meter = new DeepSeekBudget("smoke");
        for (int i = 0; i < 15; i++) meter.reserve();
        assertThrows(IllegalStateException.class, meter::reserve);
        assertEquals(0.1104, (double) meter.summary().get("estimatedCny"), 0.000001);
        DeepSeekBudget incomplete = new DeepSeekBudget("formal");
        incomplete.reserve();
        assertThrows(IllegalArgumentException.class, () -> incomplete.record(JSON.createObjectNode(), "model"));
        assertThrows(IllegalStateException.class, incomplete::reserve);
        var unusual = new DeepSeekBudget("repairs");
        unusual.reserve();
        unusual.record(JSON.readTree("{\"prompt_tokens\":2401,\"completion_tokens\":100}"), "model");
        assertThrows(IllegalStateException.class, unusual::reserve);
        assertEquals(1, unusual.takeTrace().size());
        assertTrue(unusual.takeTrace().isEmpty());
    }

    @Test void challengeHasDistinctIdsAndAllObservationsAreReadableWithoutUsingLabels() throws Exception {
        Set<String> ids = new HashSet<>();
        for (var c : DoctorEvaluationTest.cases()) ids.add(c.id());
        var rows = Files.readAllLines(Path.of("src/test/resources/kbdoctor-challenge.tsv"));
        assertEquals(17, rows.size());
        for (String line : rows.subList(1, rows.size())) {
            var c = DoctorEvaluationTest.Sample.parse(line);
            assertTrue(ids.add(c.id()), c.id());
            var probe = DoctorEvaluationTest.probe(c);
            var changed = DoctorEvaluationTest.Sample.parse(line.substring(0, line.lastIndexOf('\t',
                    line.lastIndexOf('\t') - 1)) + "\tNO_ACCESS\tREINDEX");
            var other = DoctorEvaluationTest.probe(changed);
            for (var tool : Tool.values()) {
                Fact fact = probe.read(tool);
                assertFalse(fact.state().startsWith("ERROR_"));
                assertEquals(fact, other.read(tool), "A scoring label changed a tool result: " + c.id());
            }
        }
    }
}
