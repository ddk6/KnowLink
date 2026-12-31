package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.service.ModelProviderConfigService;
import org.apache.commons.codec.digest.DigestUtils;

import java.math.BigDecimal;
import java.util.*;
import java.util.function.Function;

import static com.yizhaoqi.smartpai.doctor.DoctorV2Planner.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Per-run opt-in only. Reserve in integer micro-CNY at peak, uncached prices before sending.
 * Source: https://api-docs.deepseek.com/zh-cn/quick_start/pricing/ (2026-12-30).
 * Local accounting limits cannot replace a provider-side spending limit.
 */
final class DoctorV2Paid implements DoctorV2Planner.Meter {
    private static final int INPUT_RESERVE = 4096;
    private final String model;
    private final boolean thinking;
    private final int maxRequests;
    private final long maxTokens, maxMicros;
    private final Function<String,String> environment;
    private final ThreadLocal<List<Usage>> trace = ThreadLocal.withInitial(ArrayList::new);
    private final ThreadLocal<Boolean> pending = new ThreadLocal<>();
    private int attempts, responses;
    private long input, output, reasoning, settledMicros;
    private boolean halted, v1, v2;

    record Usage(String model, long input, long output, long reasoning, long estimatedMicros) {}

    DoctorV2Paid(String model, boolean thinking, int maxRequests, long maxTokens, long maxMicros) {
        this(model, thinking, maxRequests, maxTokens, maxMicros, System::getenv);
    }

    DoctorV2Paid(String model, boolean thinking, int maxRequests, long maxTokens, long maxMicros,
                 Function<String,String> environment) {
        if (!Set.of(FLASH, PRO).contains(model) || maxRequests <= 0 || maxTokens <= 0 || maxMicros <= 0)
            throw new IllegalArgumentException("Explicit model and positive run limits required");
        this.model = model;
        this.thinking = thinking;
        this.maxRequests = maxRequests;
        this.maxTokens = maxTokens;
        this.maxMicros = maxMicros;
        this.environment = environment;
    }

    synchronized DoctorPlanner v1() {
        if (thinking || !FLASH.equals(model) || attempts > 0 || v2) throw new IllegalStateException("V1 requires fresh non-thinking Flash budget");
        var providers = providers();
        v1 = true;
        return new DoctorPlanner(providers, new ObjectMapper(), this);
    }

    synchronized DoctorV2Planner v2() {
        if (v1) throw new IllegalStateException("Use one budget per experiment arm");
        var providers = providers();
        v2 = true;
        return new DoctorV2Planner(providers, new ObjectMapper(), thinking, this);
    }

    private ModelProviderConfigService providers() {
        if (!"1".equals(environment.apply("KBDOCTOR_LIVE_EVAL")) || !"1".equals(environment.apply("KBDOCTOR_V2_ALLOW_PAID")))
            throw new IllegalStateException("Both live evaluation and paid V2 flags required");
        String key = environment.apply("KBDOCTOR_EVAL_KEY");
        if (key == null || key.isBlank()) throw new IllegalStateException("Evaluation credential missing");
        var providers = mock(ModelProviderConfigService.class);
        var provider = new ModelProviderConfigService.ActiveProviderView("eval", "eval", "openai",
                "https://api.deepseek.com", model, key, null);
        when(providers.getActiveProvider(ModelProviderConfigService.SCOPE_LLM)).thenReturn(provider);
        return providers;
    }

    private int outputLimit() { return v1 ? 320 : thinking ? THINKING_OUTPUT : SHORT_OUTPUT; }
    private long cost(long in, long out) { return FLASH.equals(model) ? in * 2 + out * 8 : in * 9 + out * 27; }
    private long reservedMicros() { return (attempts - responses) * cost(INPUT_RESERVE, outputLimit()); }
    private long reservedTokens() { return (attempts - responses) * (INPUT_RESERVE + (long) outputLimit()); }

    @Override public synchronized void reserve() {
        // The legacy V1 meter lacks an error callback. A second request on this worker
        // before receiving usage, or takeTrace() after a failed call, stops the run.
        if (pending.get() != null || halted || attempts >= maxRequests
                || input + output + reservedTokens() + INPUT_RESERVE + outputLimit() > maxTokens
                || settledMicros + reservedMicros() + cost(INPUT_RESERVE, outputLimit()) > maxMicros) {
            halted = true;
            throw new IllegalStateException("Run budget exhausted or previous usage unknown");
        }
        pending.set(true);
        attempts++;
    }

    private static long count(JsonNode field) {
        if (!field.isIntegralNumber() || !field.canConvertToInt() || field.intValue() < 0 || field.intValue() > 2_000_000)
            throw new IllegalArgumentException("Missing or invalid usage");
        return field.longValue();
    }

    @Override public synchronized void record(JsonNode usage, String returnedModel) {
        try {
            if (pending.get() == null) throw new IllegalStateException("No matching request");
            if (!model.equals(returnedModel)) throw new IllegalArgumentException("Model changed during experiment");
            long in = count(usage.path("prompt_tokens"));
            long out = count(usage.path("completion_tokens"));
            var detail = usage.path("completion_tokens_details").path("reasoning_tokens");
            long thought = detail.isMissingNode() ? 0 : count(detail);
            if (in == 0 || thought > out || (!thinking && thought > 0)
                    || (usage.has("total_tokens") && count(usage.path("total_tokens")) != in + out))
                throw new IllegalArgumentException("Inconsistent usage");
            long micros = cost(in, out); // reasoning_tokens are already included in completion_tokens.
            trace.get().add(new Usage(returnedModel, in, out, thought, micros));
            responses++;
            input += in;
            output += out;
            reasoning += thought;
            settledMicros += micros;
            if (in > INPUT_RESERVE || out > outputLimit())
                throw new IllegalStateException("Provider usage exceeded reservation");
        } catch (RuntimeException failure) {
            halted = true;
            throw failure;
        } finally {
            pending.remove();
        }
    }

    @Override public synchronized void unresolved() {
        halted = true;
        pending.remove();
    }

    synchronized List<Usage> takeTrace() {
        if (pending.get() != null) unresolved();
        var calls = List.copyOf(trace.get());
        trace.remove();
        return calls;
    }

    synchronized boolean halted() { return halted; }

    synchronized Map<String,Object> summary() {
        var result = new LinkedHashMap<String,Object>();
        result.put("model", model);
        result.put("thinking", thinking ? "enabled" : "disabled");
        result.put("effort", thinking ? "low" : "none");
        result.put("limit", maxRequests);
        result.put("maxTokens", maxTokens);
        result.put("maxMicros", maxMicros);
        result.put("inputReserve", INPUT_RESERVE);
        result.put("outputReserve", outputLimit());
        result.put("attempts", attempts);
        result.put("responsesWithUsage", responses);
        result.put("promptTokens", input);
        result.put("completionTokens", output);
        result.put("reasoningTokens", reasoning);
        result.put("reservedTokens", reservedTokens());
        result.put("reservedMicros", reservedMicros());
        result.put("estimatedMicros", settledMicros + reservedMicros());
        result.put("estimatedCny", BigDecimal.valueOf(settledMicros + reservedMicros(), 6));
        result.put("halted", halted);
        result.put("promptSha256", DigestUtils.sha256Hex(v1 ? DoctorPlanner.PLAN + DoctorPlanner.DIAGNOSE : PROMPT));
        return result;
    }
}
