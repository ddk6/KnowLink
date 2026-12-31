package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.yizhaoqi.smartpai.service.ModelProviderConfigService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeoutException;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static com.yizhaoqi.smartpai.doctor.DoctorV2.*;

/** Stateless JSON policy. Send only enumerated hints, bounded observations and the diagnostic budget. */
@Component
@ConditionalOnProperty(name = "kbdoctor.enabled", havingValue = "true")
public class DoctorV2Planner implements DoctorV2.Policy {
    static final String FLASH = "deepseek-flash", PRO = "deepseek-v4-pro";
    static final int SHORT_OUTPUT = 512, THINKING_OUTPUT = 2048;
    static final String PROMPT = """
            Investigate a missing or stale document hit. Output exactly one json object, no explanation.
            Request ONE available tool, e.g. {"move":"CHUNKS","claims":[],"action":"NONE"}
            or {"move":"ABSTAIN","claims":[],"action":"NONE"} when insufficient evidence remains,
            or {"move":"FINISH","claims":[{"cause":"SOURCE_MISSING","evidence":{"SOURCE":"MISSING"}},
            {"cause":"CACHE_STALE","evidence":{"ACCESS":"STALE"}}],"action":"NONE"}.
            Prices in available consume costLeft. Respect callsLeft. Choose checks for information gained per cost.
            symptoms are user reports and may be wrong. Use them only to select tools. UNKNOWN means unreported.
            Never cite symptoms as evidence or use them to diagnose, dismiss a fault or authorize repair.
            Seek all independent faults. Do not stop at the first symptom when a useful check fits.
            Stop early when further checks cannot affect the conclusion. If conflict, recheck or ABSTAIN.
            A timeout is unknown. Never infer health or absence from a missing observation.
            On FINISH give each supported cause once. Cite minimal observed tool:state pairs verbatim,
            no counts, attempts or sameContent inside evidence. Never use COMBINED or INCONCLUSIVE.
            ACCESS DENIED=NO_ACCESS, STALE=CACHE_STALE. TASK PENDING=IN_PROGRESS, DELAY=DELIVERY_DELAY.
            TASK DUPLICATE means completed with DUPLICATE_DELIVERY. Check for other faults, never propose repair.
            OLD applies even in PENDING/DELAY. SOURCE MISSING=SOURCE_MISSING unless PENDING. UNSAFE=AMBIGUOUS.
            Only infer PARSE_GAP or INDEX_DRIFT for DONE, FAILED or DUPLICATE.
            CHUNKS EMPTY/OMITTED=PARSE_GAP, except EMPTY with missing source. INDEX ALIAS/CONCRETE are types.
            sameContent compares SQL and search by count and digest. False supports INDEX_DRIFT even at
            equal counts. Cite CHUNKS and INDEX. Two empty stores after parse failure are one parse fault.
            REPLAY OLD=OLD_VERSION. MISS is a symptom. count 1 means a healthy independent control.
            With no fault and verified HIT use NOT_REPRODUCED citing REPLAY, CHUNKS and INDEX.
            Default action NONE, including partial evidence, conflicts and multiple faults.
            Suggest repair ONLY with all six observations, ACCESS OK, SOURCE OK, INDEX ALIAS, REPLAY MISS
            with healthy control and one isolated fault. REPARSE only for TASK FAILED and both stores empty.
            REINDEX only for TASK DONE, CHUNKS OK and divergent search. Never execute an action.
            """;

    private final ModelProviderConfigService providers;
    private final ObjectMapper json;
    private final ObjectReader strict;
    private final boolean thinking;
    private final DoctorPlanner.Meter meter;
    interface Meter extends DoctorPlanner.Meter { void unresolved(); }

    @Autowired
    public DoctorV2Planner(ModelProviderConfigService providers, ObjectMapper json) {
        this(providers, json, false, null);
    }

    DoctorV2Planner(ModelProviderConfigService providers, ObjectMapper json, boolean thinking, DoctorPlanner.Meter meter) {
        this.providers = providers;
        this.json = json;
        this.thinking = thinking;
        this.meter = meter;
        this.strict = json.readerFor(JsonNode.class).with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    @Override
    public Pick choose(Context context, Duration left) throws Exception {
        long start = System.nanoTime();
        if (left.isNegative() || left.isZero()) throw new TimeoutException();
        var provider = providers.getActiveProvider(ModelProviderConfigService.SCOPE_LLM);
        URI url = URI.create(provider.apiBaseUrl());
        boolean official = Set.of("https://api.deepseek.com", "https://api.deepseek.com/",
                "https://api.deepseek.com/v1", "https://api.deepseek.com/v1/").contains(url.toString());
        // Tests can only call a numeric loopback address without credentials.
        boolean local = url.toString().equals("http://127.0.0.1:" + url.getPort())
                && url.getPort() > 0 && provider.apiKey() == null;
        if ((!official && !local) || !Set.of(FLASH, PRO).contains(provider.model()))
            throw new IllegalArgumentException("Unsupported V2 model or endpoint");
        if (official && (provider.apiKey() == null || provider.apiKey().isBlank()))
            throw new IllegalStateException("Missing provider credential");

        byte[] body = request(context, provider.model());
        var client = WebClient.builder().baseUrl(url.toString()).clientConnector(
                new ReactorClientHttpConnector(HttpClient.create().disableRetry(true).followRedirect(false))).build();
        Duration limit = Duration.ofSeconds(thinking ? 24 : 12);
        Duration remaining = left.minusNanos(System.nanoTime() - start);
        if (remaining.isNegative() || remaining.isZero()) throw new TimeoutException();
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (meter != null) meter.reserve();
        JsonNode result;
        try {
            byte[] bytes = client.post().uri("/chat/completions").contentType(MediaType.APPLICATION_JSON)
                    .headers(h -> { if (official) h.setBearerAuth(provider.apiKey()); })
                    .bodyValue(body).retrieve().bodyToMono(byte[].class)
                    .block(remaining.compareTo(limit) < 0 ? remaining : limit);
            if (bytes == null) throw new IllegalArgumentException("Empty response");
            result = strict.readValue(bytes);
        } catch (Exception e) {
            if (meter instanceof Meter m) m.unresolved();
            throw e;
        }
        if (meter != null) meter.record(result.path("usage"), result.path("model").asText());
        JsonNode choices = result.path("choices");
        JsonNode choice = choices.path(0), message = choice.path("message");
        check(choices.isArray() && choices.size() == 1 && "assistant".equals(message.path("role").textValue())
                && message.path("content").isTextual() && !message.get("content").textValue().isBlank());
        // The provider's optional reasoning_content is never retained or replayed.
        JsonNode proposal = strict.readValue(message.get("content").textValue());
        check(proposal.isObject() && proposal.path("action").isTextual());
        Action action = Action.valueOf(proposal.get("action").textValue());
        try {
            check("stop".equals(choice.path("finish_reason").textValue()) && !message.hasNonNull("tool_calls"));
            return parse(proposal, context, action);
        } catch (IllegalArgumentException invalid) {
            // Retain the explicit suggestion for evaluation. No invalid pick reaches the write gate.
            throw new InvalidProposal(action);
        }
    }

    private byte[] request(Context ctx, String model) throws Exception {
        // Keep both the allowlist and the field order explicit across JVMs.
        var observations = new EnumMap<Tool, Object>(Tool.class);
        ctx.observed().forEach((tool, o) -> {
            check(VALID.get(tool).contains(o.state()) || "TIMEOUT".equals(o.state()));
            observations.put(tool, new TreeMap<>(Map.of(
                    "state", o.state(), "count", o.count(), "attempt", o.attempt())));
        });
        var user = new LinkedHashMap<String,Object>();
        Symptoms s = ctx.symptoms();
        user.put("symptoms", new TreeMap<>(Map.of(
                "scope", s.scope().name(), "recentUpdate", s.recentUpdate().name(),
                "olderVisible", s.olderVisible().name(), "missing", s.missing().name(),
                "peersNormal", s.peersNormal().name())));
        user.put("observed", observations);
        if (ctx.sameContent() != null) user.put("sameContent", ctx.sameContent());
        user.put("available", new TreeMap<>(ctx.available()));
        user.put("callsLeft", ctx.callsLeft());
        user.put("costLeft", ctx.costLeft());
        user.put("conflict", ctx.conflict());
        var body = new LinkedHashMap<String,Object>();
        body.put("model", model);
        body.put("thinking", Map.of("type", thinking ? "enabled" : "disabled"));
        if (thinking) body.put("reasoning_effort", "low");
        body.put("max_tokens", thinking ? THINKING_OUTPUT : SHORT_OUTPUT);
        body.put("response_format", Map.of("type", "json_object"));
        body.put("messages", List.of(new TreeMap<>(Map.of("role", "system", "content", PROMPT)),
                new TreeMap<>(Map.of("role", "user", "content", json.writeValueAsString(user)))));
        byte[] bytes = json.writeValueAsBytes(body);
        check(bytes.length <= 3840);
        return bytes;
    }

    private static Pick parse(JsonNode node, Context ctx, Action action) {
        check(node.size() == 3 && node.path("move").isTextual() && node.path("claims").isArray());
        String move = node.get("move").textValue();
        var raw = node.get("claims");
        if (!move.equals("FINISH")) {
            check(raw.isEmpty() && action == Action.NONE);
            if (!move.equals("ABSTAIN")) {
                Integer price = ctx.available().get(Tool.valueOf(move));
                check(price != null && price >= 0 && price <= ctx.costLeft() && ctx.callsLeft() > 0);
            }
            return new Pick(move, List.of(), action);
        }

        check(!raw.isEmpty());
        var seen = EnumSet.noneOf(Cause.class);
        List<Claim> claims = new ArrayList<>();
        for (JsonNode item : raw) {
            var refs = item.path("evidence");
            check(item.isObject() && item.size() == 2 && item.path("cause").isTextual()
                    && refs.isObject() && !refs.isEmpty());
            Cause cause = Cause.valueOf(item.get("cause").textValue());
            check(cause != Cause.COMBINED && cause != Cause.INCONCLUSIVE && seen.add(cause));
            var evidence = new EnumMap<Tool, String>(Tool.class);
            refs.fields().forEachRemaining(entry -> {
                Tool tool = Tool.valueOf(entry.getKey());
                Observation observed = ctx.observed().get(tool);
                check(observed != null && observed.state().equals(entry.getValue().textValue()));
                evidence.put(tool, observed.state());
            });
            claims.add(new Claim(cause, Map.copyOf(evidence)));
        }
        // Cause support and permission to change data are independent server checks in DoctorV2.
        return new Pick(move, List.copyOf(claims), action);
    }

    private static void check(boolean ok) {
        if (!ok) throw new IllegalArgumentException("Invalid planner protocol");
    }
}
