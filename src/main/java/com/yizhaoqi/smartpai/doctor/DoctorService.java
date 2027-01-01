package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.service.ParseService;
import com.yizhaoqi.smartpai.service.UploadService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.*;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static org.springframework.http.HttpStatus.*;

@Service
@Slf4j
@ConditionalOnProperty(name = "kbdoctor.enabled", havingValue = "true")
public class DoctorService {
    private final DoctorEvidence evidence;
    private final DoctorJournal journal;
    private final DoctorIndex index;
    private final DoctorAgent agent;
    private final DoctorV2 v2;
    private final ObjectMapper json;
    private final ParseService parser;
    private final UploadService storage;
    private final EmbeddingClient embedding;
    private final UserRepository users;
    private final DocumentVectorRepository vectors;
    private final FileUploadRepository files;
    private final TransactionTemplate transaction;

    @Value("${kbdoctor.model-enabled:false}") private boolean modelEnabled;
    @Value("${kbdoctor.repair-enabled:false}") private boolean repairEnabled;

    public DoctorService(DoctorEvidence evidence, DoctorJournal journal, DoctorIndex index, DoctorPlanner planner,
                         ObjectMapper json, ParseService parser, UploadService storage, EmbeddingClient embedding,
                         UserRepository users, DocumentVectorRepository vectors, FileUploadRepository files,
                         TransactionTemplate transaction, DoctorV2Planner plannerV2) {
        this.evidence = evidence;
        this.journal = journal;
        this.index = index;
        this.json = json;
        this.agent = new DoctorAgent(json, planner, Tool.values().length);
        this.v2 = new DoctorV2(json, plannerV2);
        this.parser = parser;
        this.storage = storage;
        this.embedding = embedding;
        this.users = users;
        this.vectors = vectors;
        this.files = files;
        this.transaction = transaction;
    }

    public record Approval(@NotNull @Valid Incident incident, @NotBlank String version, @NotNull Action action) {}

    public record RepairPlan(String traceId, long fileId, String version, long expiresAt, boolean enabled,
                             Action action, String currentIndex, String candidateIndex, int previousChunks,
                             Integer plannedChunks, String writeImpact, String rollback, String verification) {}

    public RepairPlan plan(String id) {
        var job = journal.get(id);
        var action = job.report().decision().action();
        if (!job.state().equals("PROPOSED") || action == Action.NONE)
            throw new ResponseStatusException(CONFLICT, "当前没有待审批的修复");
        Fact old = job.report().evidence().get(Tool.INDEX);
        return new RepairPlan(id, job.fileId(), job.version(), job.created() + DoctorJournal.APPROVAL_MS, repairEnabled,
                action, old.reference(), DoctorIndex.candidateName(id), old.count(),
                action == Action.REINDEX ? job.report().evidence().get(Tool.CHUNKS).count() : null,
                "只替换目标文档，克隆期间冻结整个源索引的写入，需协调其他写入任务",
                "仅在旧索引受保护且两侧版本未变化时尝试回切，否则保留现场转人工",
                "切换前校验候选索引，切换后核对目标条款、独立对照摘要与数据版本");
    }

    public record Recovery(String traceId, String state, String original, String expectedCandidate,
                           boolean switchRecorded, String observation, long approvedAt) {}

    public List<Recovery> recovery() {
        return journal.activeRepairs().stream().map(job -> {
            String old = job.report().evidence().get(Tool.INDEX).reference();
            String observation;
            try {
                observation = index.recoveryObservation(old, job.traceId());
            } catch (java.io.IOException | RuntimeException unavailable) {
                observation = "UNAVAILABLE";
            }
            long approved = job.audit().stream().filter(e -> "APPROVED".equals(e.event()))
                    .mapToLong(DoctorJournal.Event::at).max().orElse(0);
            return new Recovery(job.traceId(), job.state(), old, DoctorIndex.candidateName(job.traceId()),
                    job.candidate() != null, observation, approved);
        }).toList();
    }

    public DoctorJournal.Job diagnoseV2(Incident input, DoctorV2.Strategy strategy, DoctorV2.Profile profile, String actor) {
        if (strategy == DoctorV2.Strategy.MODEL && !modelEnabled)
            throw new ResponseStatusException(FORBIDDEN, "未启用模型调用");
        if (input.controlQuery().strip().equals(input.query().strip()))
            throw new ResponseStatusException(BAD_REQUEST, "对照问题必须独立");
        FileUpload file = evidence.load(input.fileId());
        var seen = EnumSet.noneOf(Tool.class);
        Report report = v2.run(t -> {
            if (seen.add(t)) return evidence.read(file, input, t);
            FileUpload fresh = evidence.load(input.fileId());
            // FileUpload is a scalar @Data entity. Never mix different file versions after a retry.
            if (!file.equals(fresh)) throw new IllegalStateException("Document changed");
            return evidence.read(fresh, input, t);
        }, strategy, profile, input.symptoms());
        String id = journal.record(file.getId(), version(input, report), report, actor);
        log.info("KBDoctor traceId={} strategy={} calls={} cost={} stop={}", id, strategy,
                report.v2().calls(), report.v2().cost(), report.stop());
        return journal.get(id);
    }

    public DoctorJournal.Job diagnose(Incident incident, Mode mode, String actor) {
        if (mode == Mode.MODEL && !modelEnabled) throw new ResponseStatusException(FORBIDDEN, "未启用模型调用");
        if (incident.controlQuery().strip().equals(incident.query().strip()))
            throw new ResponseStatusException(BAD_REQUEST, "对照问题必须独立");
        FileUpload file = evidence.load(incident.fileId());
        Report report = agent.run(t -> evidence.read(file, incident, t), mode);
        String id = journal.record(file.getId(), version(incident, report), report, actor);
        log.info("KBDoctor traceId={} tools={} stop={}", id, report.evidence().keySet(), report.stop());
        return journal.get(id);
    }

    String version(Incident input, Report report) {
        try {
            return DigestUtils.sha256Hex(json.writeValueAsBytes(List.of(input, new TreeMap<>(report.evidence()),
                    report.decision().action())));
        } catch (Exception e) {
            throw new IllegalStateException("无法绑定诊断版本", e);
        }
    }

    public DoctorJournal.Job approve(String id, Approval approval, String actor) {
        if (!repairEnabled) throw new ResponseStatusException(FORBIDDEN, "未启用修复");
        var job = journal.get(id);
        var input = approval.incident();
        if (!"PROPOSED".equals(job.state()) || approval.action() == Action.NONE
                || approval.action() != job.report().decision().action() || !job.version().equals(approval.version())
                || !job.version().equals(version(input, job.report())))
            throw new ResponseStatusException(CONFLICT, "请求、动作、审批状态或版本不匹配");
        var original = job.report().evidence();
        String key = DigestUtils.sha256Hex(job.fileId() + "/" + original.get(Tool.TASK).fingerprint()
                + "/" + original.get(Tool.SOURCE).fingerprint() + "/" + original.get(Tool.INDEX).reference()
                + "/" + approval.action());
        journal.claim(id, actor, key);
        Fact old = original.get(Tool.INDEX);
        String current = null;
        String stage = "RECHECK";
        try {
            FileUpload file = recheck(input, job);
            stage = "PREPARE";
            var rows = prepare(file, approval.action(), input.expectedText());
            stage = "EMBED";
            String requester = users.findByUsername(actor).orElseThrow().getId().toString();
            var result = embedding.embedWithUsage(rows.stream().map(DocumentVector::getTextContent).toList(),
                    requester, EmbeddingClient.UsageType.UPLOAD);
            var docs = build(file, rows, result);
            stage = "RECHECK";
            recheck(input, job); // 外部模型调用耗时，切换前再次检查版本、权限、任务和对照。
            stage = "SWITCH";
            current = index.rebuild(file, docs, new DoctorIndex.Snapshot(old.reference(), true,
                    old.count(), old.fingerprint()), id);
            journal.switched(id, actor, current);
            stage = "VERIFY";
            verify(file, input, original, current, docs);
            // DB 切片和 VERIFIED 必须一起提交。执行过程不持有跨网络的数据库事务。
            stage = "PUBLISH";
            transaction.executeWithoutResult(status -> {
                FileUpload fresh = evidence.locked(job.fileId());
                if (!Objects.equals(file.getMergedAt(), fresh.getMergedAt())
                        || !file.getFileMd5().equals(fresh.getFileMd5())
                        || !Objects.equals(file.getOrgTag(), fresh.getOrgTag())
                        || !Objects.equals(file.getUserId(), fresh.getUserId()) || file.isPublic() != fresh.isPublic())
                    throw new IllegalStateException("文档已变更");
                if (approval.action() == Action.REPARSE) {
                    if (!evidence.chunks(fresh).isEmpty()) throw new IllegalStateException("消费者已写入");
                    vectors.saveAll(rows);
                    fresh.setActualChunkCount(rows.size());
                    fresh.setActualEmbeddingTokens((long) result.totalTokens());
                    fresh.setParseStatus("COMPLETED");
                    fresh.setParseMethod("TIKA");
                    fresh.setParsedAt(LocalDateTime.now());
                    files.save(fresh);
                }
                journal.finish(id, actor, "VERIFIED", "目标条款已命中，对照摘要不变，切片数=" + rows.size());
            });
        } catch (Exception failure) {
            String reason = stage + "/" + failure.getClass().getSimpleName();
            String state = stage.equals("SWITCH") || current != null ? "REVIEW" : "FAILED";
            // 事务提交时若连接中断，先独立回读。无法确认时保留 RUNNING 和锁供人工核查。
            if (stage.equals("PUBLISH")) {
                var recorded = journal.get(id);
                if (!recorded.state().equals("RUNNING")) return recorded;
            }
            if (current != null) {
                try {
                    index.rollback(old.reference(), current);
                    state = "ROLLED_BACK";
                } catch (Exception rollback) {
                    reason += "/rollback:" + rollback.getClass().getSimpleName();
                }
            }
            log.warn("KBDoctor traceId={} state={} failure={}", id, state, reason);
            journal.finish(id, actor, state, reason);
        }
        return journal.get(id);
    }

    private FileUpload recheck(Incident input, DoctorJournal.Job job) {
        FileUpload fresh = evidence.load(input.fileId());
        var actual = agent.run(t -> evidence.read(fresh, input, t), Mode.SOP);
        if (!"COMPLETE".equals(actual.stop()) || !job.version().equals(version(input, actual)))
            throw new IllegalStateException("诊断已过期，请重新诊断");
        return fresh;
    }

    private List<DocumentVector> prepare(FileUpload file, Action action, String expected) throws Exception {
        if (action == Action.REINDEX) return evidence.chunks(file);
        if (file.getTotalSize() > 32L * 1024 * 1024) throw new IllegalArgumentException("原件过大，需离线处理");
        List<DocumentVector> rows = new ArrayList<>();
        try (var stream = storage.getMergedFileStream(file.getFileMd5())) {
            parser.parseTo(file.getFileMd5(), stream, file.getUserId(), file.getOrgTag(), file.isPublic(), row -> {
                if (rows.size() >= 2000) throw new IllegalArgumentException("切片超限");
                rows.add(row);
            });
        }
        if (rows.stream().noneMatch(r -> r.getTextContent().contains(expected)))
            throw new IllegalStateException("重解析未提取目标条款");
        return rows;
    }

    private static List<EsDocument> build(FileUpload file, List<DocumentVector> rows, EmbeddingClient.EmbeddingUsageResult result) {
        if (rows.isEmpty() || rows.size() > 2000 || result.vectors().size() != rows.size())
            throw new IllegalStateException("向量数量异常");
        List<EsDocument> docs = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            String id = "kb-" + DigestUtils.sha256Hex(file.getUserId() + "/" + file.getFileMd5() + "/" + row.getChunkId());
            docs.add(new EsDocument(id, file.getFileMd5(), row.getChunkId(), row.getTextContent(),
                    row.getPageNumber(), row.getAnchorText(), result.vectors().get(i), result.modelVersion(),
                    file.getUserId(), file.getOrgTag(), file.isPublic(), row.getSectionPath(), row.getChunkType(),
                    row.isKeyClause(), row.getTokenCount()));
        }
        DoctorIndex.validate(file, docs);
        return docs;
    }

    private void verify(FileUpload file, Incident input, Map<Tool,Fact> original, String current,
                        List<EsDocument> docs) throws Exception {
        var fresh = evidence.load(file.getId());
        for (Tool t : List.of(Tool.ACCESS, Tool.TASK, Tool.SOURCE, Tool.CHUNKS)) {
            if (!original.get(t).equals(evidence.read(fresh, input, t))) throw new IllegalStateException("数据源发生变化");
        }
        Fact live = evidence.read(fresh, input, Tool.INDEX);
        Fact hit = evidence.read(fresh, input, Tool.REPLAY);
        if (!live.is("ALIAS") || !live.reference().equals(current)
                || !DoctorIndex.validate(file, docs).equals(live.fingerprint())
                || !hit.is("HIT") || !hit.fingerprint().equals(original.get(Tool.REPLAY).fingerprint()))
            throw new IllegalStateException("修复回放不通过");
    }
}
