package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.constraints.*;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;

import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;

/** 模型选择只读工具并给出带证据的判断。作用域、写入门槛及审批由服务端控制。 */
public final class DoctorAgent {
    public enum Tool {
        ACCESS("Check DB authorization and Redis visibility for this viewer"),
        TASK("Check upload completion, Kafka processing, duplicate deliveries and lag"),
        SOURCE("Check the merged object identity and size in MinIO"),
        CHUNKS("Compare parsed chunks, expected clause and parse result in MySQL"),
        INDEX("Inspect the active alias, chunk count and content fingerprint in Elasticsearch"),
        REPLAY("Replay the incident and an unrelated control query with permissions");
        final String description;
        Tool(String description) { this.description = description; }
    }
    public enum Mode { SOP, MODEL }
    public enum Action { NONE, REPARSE, REINDEX }
    public enum Scope { UNKNOWN, SELF, TEAM, ALL }
    public enum Missing { UNKNOWN, WHOLE, PARTIAL }
    public enum Answer { UNKNOWN, YES, NO }

    /** Optional user reports. These can change read order but cannot prove any diagnosis or permit a write. */
    public record Symptoms(Scope scope, Answer recentUpdate, Answer olderVisible, Missing missing, Answer peersNormal) {
        public static final Symptoms UNKNOWN = new Symptoms(null, null, null, null, null);
        public Symptoms {
            scope = Objects.requireNonNullElse(scope, Scope.UNKNOWN);
            recentUpdate = Objects.requireNonNullElse(recentUpdate, Answer.UNKNOWN);
            olderVisible = Objects.requireNonNullElse(olderVisible, Answer.UNKNOWN);
            missing = Objects.requireNonNullElse(missing, Missing.UNKNOWN);
            peersNormal = Objects.requireNonNullElse(peersNormal, Answer.UNKNOWN);
        }
    }
    public enum Cause {
        NO_ACCESS, CACHE_STALE, IN_PROGRESS, DELIVERY_DELAY, DUPLICATE_DELIVERY, AMBIGUOUS,
        SOURCE_MISSING, PARSE_GAP, INDEX_DRIFT, OLD_VERSION, COMBINED, NOT_REPRODUCED, INCONCLUSIVE
    }
    public record Incident(@Positive long fileId, @Positive long viewerId,
                           @NotBlank @Size(max=240) String query, @NotBlank @Size(max=300) String expectedText,
                           @NotBlank @Size(max=240) String controlQuery,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                           Symptoms symptoms) {
        // Preserve historical approval hashes for incidents without reported context.
        public Incident(long fileId, long viewerId, String query, String expectedText, String controlQuery) {
            this(fileId, viewerId, query, expectedText, controlQuery, null);
        }
    }
    public record Fact(String state, int count, String fingerprint, String reference) {
        static Fact state(String state) { return new Fact(state, 0, "", ""); }
        boolean is(String name) { return state.equals(name); }
    }
    public record Decision(Cause cause, Action action, String reason) {}
    public record Assessment(Cause cause, Action action, Map<Tool, String> evidence) {}
    public record Report(Mode mode, Map<Tool, Fact> evidence, Decision decision, String stop, Assessment model,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         DoctorV2.Trace v2) {
        public Report(Mode mode, Map<Tool, Fact> evidence, Decision decision, String stop, Assessment model) {
            this(mode, evidence, decision, stop, model, null);
        }
        public Report(Mode mode, Map<Tool, Fact> evidence, Decision decision, String stop) {
            this(mode, evidence, decision, stop, null);
        }
    }
    public interface Probe { Fact read(Tool tool) throws Exception; }
    public interface Planner {
        String next(Collection<ToolCallback> remaining, Map<Tool,Fact> evidence, Duration remainingTime) throws Exception;
        default Assessment conclude(Map<Tool, Fact> evidence, Duration remainingTime) throws Exception {
            throw new UnsupportedOperationException("Planner has no diagnostic output");
        }
    }
    private static final String NO_ARGS = """
            {"type":"object","properties":{},"additionalProperties":false}
            """;
    private final ObjectMapper json;
    private final Planner planner;
    private final int budget;

    public DoctorAgent(ObjectMapper json, Planner planner, int budget) {
        this.json = json;
        this.planner = planner;
        if (budget < 1 || budget > Tool.values().length) throw new IllegalArgumentException("invalid tool budget");
        this.budget = budget;
    }

    static Map<String, ToolCallback> callbacks(Probe probe) {
        Map<String, ToolCallback> remaining = new LinkedHashMap<>();
        for (Tool tool : Tool.values()) {
            Supplier<Fact> call = () -> {
                try {
                    return Objects.requireNonNull(probe.read(tool));
                } catch (Exception e) {
                    if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                    return Fact.state("ERROR_" + e.getClass().getSimpleName());
                }
            };
            remaining.put(tool.name(), FunctionToolCallback.builder(tool.name(), call)
                    .description(tool.description).inputSchema(NO_ARGS).build());
        }
        return remaining;
    }

    public Report run(Probe probe, Mode mode) {
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        Map<Tool, Fact> facts = new LinkedHashMap<>();
        var remaining = callbacks(probe);
        while (!remaining.isEmpty()) {
            if (facts.size() == budget) return stopped(mode, facts, "BUDGET");
            try {
                Duration left = Duration.ofNanos(deadline - System.nanoTime());
                if (left.isNegative() || Thread.currentThread().isInterrupted()) return stopped(mode, facts, "TIMEOUT");
                // Scope and ownership cannot depend on a model's tool order.
                String name = mode == Mode.MODEL && facts.size() >= 2
                        ? planner.next(remaining.values(), Collections.unmodifiableMap(facts), left)
                        : remaining.keySet().iterator().next();
                if (name == null) return stopped(mode, facts, "NO_NEW_EVIDENCE");
                ToolCallback callback = remaining.remove(name);
                if (callback == null) return stopped(mode, facts, "INVALID_OR_REPEATED_TOOL");
                if (System.nanoTime() > deadline) return stopped(mode, facts, "TIMEOUT");
                Fact fact = json.readValue(callback.call("{}"), Fact.class);
                facts.put(Tool.valueOf(name), fact);
                if (System.nanoTime() > deadline) return stopped(mode, facts, "TIMEOUT");
                if (fact.state().startsWith("ERROR_")) return stopped(mode, facts, "TOOL_ERROR");
                if (name.equals("ACCESS") && fact.is("DENIED"))
                    return new Report(mode, facts, manual(Cause.NO_ACCESS, "按数据库权限不可见，先核对授权"), "ACCESS");
                if (name.equals("TASK") && fact.is("AMBIGUOUS"))
                    return new Report(mode, facts, manual(Cause.AMBIGUOUS, "文档版本或归属不唯一"), "SCOPE");
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                return stopped(mode, facts, "CALL_FAILED_" + e.getClass().getSimpleName());
            }
        }
        if (mode == Mode.SOP) return new Report(mode, facts, decide(facts), "COMPLETE");
        try {
            Duration left = Duration.ofNanos(deadline - System.nanoTime());
            if (left.isNegative() || Thread.currentThread().isInterrupted()) return stopped(mode, facts, "TIMEOUT");
            Assessment proposal = planner.conclude(Collections.unmodifiableMap(facts), left);
            if (System.nanoTime() > deadline) return stopped(mode, facts, "TIMEOUT");
            if (proposal == null || proposal.cause() == null || proposal.action() == null
                    || proposal.evidence() == null || !facts.keySet().equals(proposal.evidence().keySet())
                    || facts.entrySet().stream().anyMatch(e -> !e.getValue().is(proposal.evidence().get(e.getKey()))))
                return stopped(mode, facts, "INVALID_EVIDENCE");
            if (proposal.action() == Action.NONE)
                return new Report(mode, facts, manual(proposal.cause(), "模型未建议写入，请结合证据人工核验"),
                        "COMPLETE", proposal);
            Decision allowed = decide(facts);
            if (proposal.action() != allowed.action() || proposal.cause() != allowed.cause())
                return new Report(mode, facts, manual(proposal.cause(), "模型建议未通过服务端写入检查，转人工"),
                        "MODEL_BLOCKED", proposal);
            return new Report(mode, facts, allowed, "COMPLETE", proposal);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return stopped(mode, facts, "CALL_FAILED_" + e.getClass().getSimpleName());
        }
    }

    private static Report stopped(Mode mode, Map<Tool, Fact> facts, String reason) {
        return new Report(mode, facts, manual(Cause.INCONCLUSIVE, "证据不足，保留现场并转人工"), reason);
    }
    private static Decision manual(Cause cause, String reason) { return new Decision(cause, Action.NONE, reason); }

    static Decision decide(Map<Tool, Fact> evidence) {
        Fact task = evidence.get(Tool.TASK), source = evidence.get(Tool.SOURCE);
        Fact chunks = evidence.get(Tool.CHUNKS), index = evidence.get(Tool.INDEX);
        Fact replay = evidence.get(Tool.REPLAY), access = evidence.get(Tool.ACCESS);
        if (task.is("DELAY")) return manual(Cause.DELIVERY_DELAY, "超时未完成，核验发送确认、消费进度及解析耗时");
        if (task.is("PENDING")) return manual(Cause.IN_PROGRESS, "上传或消费尚未完成");
        if (task.is("DUPLICATE")) return manual(Cause.DUPLICATE_DELIVERY, "存在多次消费记录，需排除重试和重复写入");
        if (!source.is("OK")) return manual(Cause.SOURCE_MISSING, "核对合并对象和文件长度");
        if (chunks.is("AMBIGUOUS") || index.is("UNSAFE"))
            return manual(Cause.AMBIGUOUS, "分块、权限或索引范围不可靠");
        boolean parse = !chunks.is("OK");
        boolean drift = chunks.count() != index.count() || !chunks.fingerprint().equals(index.fingerprint());
        boolean stale = access.is("STALE");
        if ((stale && (parse || drift)) || (parse && drift && index.count() > 0))
            return manual(Cause.COMBINED, "多处证据冲突，逐项核对后重新诊断");
        if (stale) return manual(Cause.CACHE_STALE, "权限缓存与数据库不一致，核验用户组织标签");
        if (replay.is("OLD")) return manual(Cause.OLD_VERSION, "同名更早文件排名靠前，请先确认生效范围");
        if (!parse && !drift) {
            if (replay.is("HIT") && task.is("DONE")) return manual(Cause.NOT_REPRODUCED, "当前权限下命中目标条款");
            return manual(Cause.INCONCLUSIVE, "未定位到写入故障，检查查询方式或任务状态");
        }
        Cause cause = parse ? Cause.PARSE_GAP : Cause.INDEX_DRIFT;
        if (!index.is("ALIAS")) return manual(cause, "只读索引，需先准备单目标普通别名");
        if (!replay.is("MISS") || replay.fingerprint().isBlank())
            return manual(cause, "目标已命中或未找到独立的正常对照，拒绝自动修复");
        if (parse) {
            if (!chunks.is("EMPTY") || index.count() != 0 || !task.is("FAILED"))
                return manual(cause, "已有部分切片或未确认解析失败，需人工核对原文");
            return new Decision(cause, Action.REPARSE, "Tika/PDFBox 重解析本文件并调用向量服务。克隆索引期间全库暂停写入，验证失败尝试回切，期间有新写入则转人工");
        }
        if (!task.is("DONE")) return manual(cause, "任务状态不明确，拒绝据此覆盖索引");
        return new Decision(cause, Action.REINDEX, "从本文件数据库切片重新生成向量。克隆索引期间全库暂停写入，验证失败尝试回切，期间有新写入则转人工");
    }
}
