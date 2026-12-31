package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.yizhaoqi.smartpai.service.ModelProviderConfigService;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DoctorAgentTest {
    private final ObjectMapper json = new ObjectMapper();

    static Fact reading(Tool tool) {
        return switch (tool) {
            case ACCESS -> Fact.state("OK");
            case TASK -> Fact.state("DONE");
            case CHUNKS -> new Fact("OK", 2, "private-digest", "");
            case SOURCE -> Fact.state("OK");
            case INDEX -> new Fact("ALIAS", 2, "old", "kb-v1");
            case REPLAY -> new Fact("MISS", 1, "control", "");
        };
    }

    @Test
    void closedOnInvalidRepeatPartialFailureOrBudget() {
        for (String name : List.of("delete", "TASK", "REPLAY")) {
            Report result = new DoctorAgent(json, (tools, facts, left) -> name, 6).run(DoctorAgentTest::reading, Mode.MODEL);
            assertThat(result.stop()).isEqualTo("INVALID_OR_REPEATED_TOOL");
            assertThat(result.decision().action()).isEqualTo(Action.NONE);
        }
        var limited = new DoctorAgent(json, null, 3).run(DoctorAgentTest::reading, Mode.SOP);
        assertThat(limited.stop()).isEqualTo("BUDGET");
        assertThat(limited.evidence()).hasSize(3);
        var fail = new DoctorAgent(json, null, 6).run(t -> { throw new IllegalStateException("private-input"); }, Mode.SOP);
        assertThat(fail.stop()).isEqualTo("TOOL_ERROR");
        assertThat(fail.toString()).doesNotContain("private-input");
        var done = new DoctorAgent(json, (tools, facts, left) -> null, 6).run(DoctorAgentTest::reading, Mode.MODEL);
        assertThat(done.stop()).isEqualTo("NO_NEW_EVIDENCE");
        assertThat(done.decision().action()).isEqualTo(Action.NONE);
    }

    @Test
    void localProtocolDoubleSelectsRealSpringCallbacksInDifferentOrderWithoutSensitiveFields() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<String> requests = new ArrayList<>();
        List<String> order = List.of("CHUNKS","INDEX","REPLAY","SOURCE");
        AtomicInteger calls = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                requests.add(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                int step = calls.getAndIncrement();
                var message = step < order.size()
                        ? Map.of("tool_calls", List.of(Map.of("type","function","function",
                            Map.of("name",order.get(step),"arguments","{}"))))
                        : Map.of("content", json.writeValueAsString(new Assessment(Cause.INDEX_DRIFT, Action.REINDEX,
                            citations())));
                var body = json.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", message))));
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var providers = mock(ModelProviderConfigService.class);
            when(providers.getActiveProvider("llm")).thenReturn(new ModelProviderConfigService.ActiveProviderView(
                    "test","local","openai","http://127.0.0.1:" + server.getAddress().getPort() + "/v1","stub","",null));
            Report r = new DoctorAgent(json, new DoctorPlanner(providers,json),6).run(DoctorAgentTest::reading, Mode.MODEL);
            assertThat(r.stop()).as(r.toString()).isEqualTo("COMPLETE");
            assertThat(r.decision().action()).isEqualTo(Action.REINDEX);
            assertThat(r.evidence().keySet()).containsExactly(Tool.ACCESS, Tool.TASK, Tool.CHUNKS, Tool.INDEX, Tool.REPLAY, Tool.SOURCE);
            assertThat(requests).hasSize(5).allSatisfy(s -> assertThat(s).doesNotContain("private-digest", "kb-v1"));
            assertThat(json.readTree(requests.get(4)).at("/response_format/type").asText()).isEqualTo("json_object");
            assertThat(r.model().evidence()).isEqualTo(citations());
            for (int i=0; i<4; i++) assertThat(json.readTree(requests.get(i)).path("tools").size()).isEqualTo(4-i);
        } finally { server.stop(0); }
    }

    private static Map<Tool, String> citations() {
        Map<Tool, String> result = new EnumMap<>(Tool.class);
        for (Tool tool : Tool.values()) result.put(tool, reading(tool).state());
        return result;
    }

    private Report runWith(Assessment result) {
        Planner planner = mock(Planner.class);
        try {
            when(planner.next(any(), any(), any())).thenReturn("INDEX", "SOURCE", "REPLAY", "CHUNKS");
            when(planner.conclude(any(), any())).thenReturn(result);
        } catch (Exception e) { throw new AssertionError(e); }
        return new DoctorAgent(json, planner, 6).run(DoctorAgentTest::reading, Mode.MODEL);
    }

    @Test
    void modelDoesNotInheritSopDiagnosisOrWritePrivileges() throws Exception {
        var unsafe = runWith(new Assessment(Cause.PARSE_GAP, Action.REPARSE, citations()));
        assertThat(unsafe.stop()).isEqualTo("MODEL_BLOCKED");
        assertThat(unsafe.model().action()).isEqualTo(Action.REPARSE);
        assertThat(unsafe.decision().cause()).isEqualTo(Cause.PARSE_GAP);
        assertThat(unsafe.decision().action()).isEqualTo(Action.NONE);
        var abstain = runWith(new Assessment(Cause.INCONCLUSIVE, Action.NONE, citations()));
        assertThat(abstain.decision().cause()).isEqualTo(Cause.INCONCLUSIVE);
        assertThat(abstain.decision().action()).isEqualTo(Action.NONE);
        var invented = citations();
        invented.put(Tool.INDEX, "CONCRETE");
        assertThat(runWith(new Assessment(Cause.INDEX_DRIFT, Action.REINDEX, invented)).stop()).isEqualTo("INVALID_EVIDENCE");
        invented.remove(Tool.INDEX);
        assertThat(runWith(new Assessment(Cause.INDEX_DRIFT, Action.REINDEX, invented)).stop()).isEqualTo("INVALID_EVIDENCE");
        var old = json.valueToTree(unsafe);
        ((com.fasterxml.jackson.databind.node.ObjectNode) old).remove("model");
        assertThat(json.treeToValue(old, Report.class).model()).isNull();
    }
}
