package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.yizhaoqi.smartpai.service.ModelProviderConfigService;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import java.net.URI;
import java.time.Duration;
import java.util.*;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;

/** Each call is stateless. Never send the question, identifiers, references, hashes or document text. */
@Component
@ConditionalOnProperty(name = "kbdoctor.enabled", havingValue = "true")
public class DoctorPlanner implements Planner {
    interface Meter {
        void reserve();
        void record(JsonNode usage, String model);
    }

    static final String PLAN = """
            Investigate a missing or outdated knowledge-base result. Call exactly one remaining read-only
            function without arguments. Select the most informative check given observations so far.
            This round has room for ONE function only. No parallel calls. Do not batch tools.
            Other tools can be requested in a later round.
            """;
    static final String DIAGNOSE = """
            Investigate a missing knowledge-base hit. Return only one JSON object with these exact keys:
            {"cause":"<CAUSE>","action":"<ACTION>","evidence":{"ACCESS":"...","TASK":"...","SOURCE":"...",
            "CHUNKS":"...","INDEX":"...","REPLAY":"..."}}. Copy all six state strings verbatim into evidence.
            Do not put sameContent, counts or other fields inside evidence.
            Pick ONE uppercase cause from %s. Pick ONE action from %s. Never invent labels.
            Interpret the observations as follows:
            ACCESS STALE means CACHE_STALE (Redis disagrees with SQL). It alone can explain a miss.
            TASK count is attempts. PENDING means IN_PROGRESS, DELAY means DELIVERY_DELAY,
            DUPLICATE means DUPLICATE_DELIVERY. A missing original after processing means SOURCE_MISSING.
            CHUNKS describes parsed SQL text. EMPTY or OMITTED indicates PARSE_GAP for settled documents.
            INDEX ALIAS or CONCRETE is a storage type, not a fault. UNSAFE means AMBIGUOUS.
            sameContent compares SQL and search by ordered digest AND count. False indicates INDEX_DRIFT
            even when counts match. Two empty stores after parser failure have just one parse fault.
            REPLAY MISS is a symptom. Count=1 means the independent control is healthy, 0 means unavailable.
            OLD means OLD_VERSION. A healthy current HIT means NOT_REPRODUCED. Use COMBINED only for
            multiple independent defects. Use INCONCLUSIVE for unexplained misses.
            Action NONE unless the original is intact, access OK, index ALIAS, independent control healthy,
            reproducible MISS and one isolated fault. REPARSE only for FAILED with both stores empty.
            REINDEX only for DONE with complete SQL chunks and mismatched search. Never write on uncertainty.
            """.formatted(Arrays.toString(Cause.values()), Arrays.toString(Action.values()));
    private final ModelProviderConfigService providers;
    private final ObjectMapper json;
    private final ObjectReader assessment;
    private final Meter meter;

    @Autowired
    public DoctorPlanner(ModelProviderConfigService providers, ObjectMapper json) {
        this(providers, json, null);
    }

    DoctorPlanner(ModelProviderConfigService providers, ObjectMapper json, Meter meter) {
        this.providers = providers;
        this.json = json;
        this.meter = meter;
        this.assessment = json.readerFor(Assessment.class)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                        DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS, DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                        DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES);
    }

    @Override
    public String next(Collection<ToolCallback> remaining, Map<Tool, Fact> facts, Duration left) throws Exception {
        List<Object> tools = new ArrayList<>();
        for (ToolCallback callback : remaining) {
            var d = callback.getToolDefinition();
            tools.add(Map.of("type", "function", "function", Map.of("name", d.name(),
                    "description", d.description(), "parameters", json.readTree(d.inputSchema()))));
        }
        JsonNode calls = invoke(facts, tools, left).path("tool_calls");
        if (calls.isMissingNode() || calls.isEmpty()) return null;
        if (!calls.isArray() || calls.size() != 1 || !"function".equals(calls.get(0).path("type").asText()))
            throw new IllegalArgumentException("expected one function");
        JsonNode function = calls.get(0).path("function");
        if (!"{}".equals(function.path("arguments").asText().replaceAll("\\s", "")))
            throw new IllegalArgumentException("unexpected arguments");
        return function.path("name").asText();
    }

    @Override
    public Assessment conclude(Map<Tool, Fact> facts, Duration left) throws Exception {
        JsonNode message = invoke(facts, List.of(), left);
        if (message.hasNonNull("tool_calls") || !message.path("content").isTextual())
            throw new IllegalArgumentException("expected diagnostic JSON");
        return assessment.readValue(message.path("content").textValue());
    }

    private JsonNode invoke(Map<Tool, Fact> facts, List<Object> tools, Duration left) throws Exception {
        var provider = providers.getActiveProvider(ModelProviderConfigService.SCOPE_LLM);
        Map<String, Object> summary = new LinkedHashMap<>();
        facts.forEach((t, f) -> summary.put(t.name(), Map.of("state", f.state(), "count", f.count())));
        Fact chunks = facts.get(Tool.CHUNKS), index = facts.get(Tool.INDEX);
        if (chunks != null && index != null)
            summary.put("sameContent", chunks.count() == index.count() && chunks.fingerprint().equals(index.fingerprint()));
        var body = new LinkedHashMap<String, Object>();
        body.put("model", provider.model());
        body.put("messages", List.of(Map.of("role", "system", "content", tools.isEmpty() ? DIAGNOSE : PLAN),
                Map.of("role", "user", "content", json.writeValueAsString(summary))));
        body.put("max_tokens", tools.isEmpty() ? 320 : 96);
        boolean deepseek = "api.deepseek.com".equalsIgnoreCase(URI.create(provider.apiBaseUrl()).getHost());
        if (deepseek) body.put("thinking", Map.of("type", "disabled"));
        else body.put("temperature", 0);
        if (tools.isEmpty()) body.put("response_format", Map.of("type", "json_object"));
        else {
            body.put("tools", tools);
            if (deepseek) {
                body.put("tool_choice", "required");
                body.put("parallel_tool_calls", false);
            }
        }
        var client = WebClient.builder().baseUrl(provider.apiBaseUrl())
                .clientConnector(new ReactorClientHttpConnector(HttpClient.create().disableRetry(true))).build();
        if (meter != null) meter.reserve();
        JsonNode result = client.post().uri("/chat/completions")
                .headers(h -> { if (provider.apiKey() != null && !provider.apiKey().isBlank()) h.setBearerAuth(provider.apiKey()); })
                .bodyValue(body).retrieve().bodyToMono(JsonNode.class)
                .block(left.compareTo(Duration.ofSeconds(12)) < 0 ? left : Duration.ofSeconds(12));
        if (meter != null) meter.record(Objects.requireNonNull(result).path("usage"), result.path("model").asText());
        JsonNode choice = Objects.requireNonNull(result).path("choices").path(0);
        if ("length".equals(choice.path("finish_reason").asText())) throw new IllegalArgumentException("truncated");
        return choice.path("message");
    }
}
