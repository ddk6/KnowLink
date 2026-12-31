package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.service.ModelProviderConfigService;
import org.apache.commons.codec.digest.DigestUtils;

import java.util.*;

import static org.mockito.Mockito.*;

/** Opt-in, official endpoint only. Each phase has a fixed share of one 630-call experiment. */
final class DeepSeekBudget implements DoctorPlanner.Meter {
    static final String MODEL = "deepseek-flash";
    // Per request reserve 2400 input tokens and 320 completion tokens at ¥2/8 per million.
    private static final long RESERVE = 2400 * 2 + 320 * 8;
    private final int limit;
    private final ThreadLocal<List<Usage>> trace = ThreadLocal.withInitial(ArrayList::new);
    private int attempts, responses;
    private long input, output, estimatedMicros;
    private boolean halted;
    record Usage(String model, long input, long output) {}

    DeepSeekBudget(String phase) {
        limit = switch (phase) {
            case "smoke" -> 15;
            case "formal" -> 585;
            case "repairs" -> 30;
            default -> throw new IllegalArgumentException("Unknown evaluation phase");
        };
    }

    DoctorPlanner planner() {
        String key = System.getenv("KBDOCTOR_EVAL_KEY");
        if (!"1".equals(System.getenv("KBDOCTOR_LIVE_EVAL")) || key == null || key.isBlank())
            throw new IllegalStateException("Explicit live evaluation and key required");
        var providers = mock(ModelProviderConfigService.class);
        var provider = new ModelProviderConfigService.ActiveProviderView("eval", "eval", "openai",
                "https://api.deepseek.com", MODEL, key, null);
        when(providers.getActiveProvider(ModelProviderConfigService.SCOPE_LLM)).thenReturn(provider);
        return new DoctorPlanner(providers, new ObjectMapper(), this);
    }

    @Override public synchronized void reserve() {
        if (halted || attempts >= limit || estimatedMicros + RESERVE > limit * RESERVE)
            throw new IllegalStateException("Experiment budget exhausted");
        attempts++;
        estimatedMicros += RESERVE;
    }

    @Override public synchronized void record(JsonNode usage, String model) {
        long in = usage.path("prompt_tokens").asLong(-1), out = usage.path("completion_tokens").asLong(-1);
        if (in < 0 || out < 0 || in > 1_000_000 || out > 1_000_000 || model.isBlank()) {
            halted = true;
            throw new IllegalArgumentException("Missing usage or model");
        }
        input += in;
        output += out;
        responses++;
        estimatedMicros += in * 2 + out * 8 - RESERVE;
        trace.get().add(new Usage(model, in, out));
        if (in > 2400 || out > 320) halted = true;
    }

    List<Usage> takeTrace() {
        var list = List.copyOf(trace.get());
        trace.remove();
        return list;
    }

    synchronized boolean halted() { return halted; }

    synchronized Map<String,Object> summary() {
        return Map.of("attempts", attempts, "model", MODEL, "responsesWithUsage", responses,
                "promptTokens", input, "completionTokens", output, "estimatedCny", estimatedMicros / 1_000_000.0,
                "halted", halted, "limit", limit, "thinking", "disabled",
                "promptSha256", DigestUtils.sha256Hex(DoctorPlanner.PLAN + DoctorPlanner.DIAGNOSE));
    }
}
