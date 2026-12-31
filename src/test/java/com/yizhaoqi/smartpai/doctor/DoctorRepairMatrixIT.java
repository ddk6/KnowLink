package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.doctor.DoctorLabIT.Scenario;
import com.yizhaoqi.smartpai.doctor.DoctorLabIT.Seed;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.User;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static com.yizhaoqi.smartpai.doctor.DoctorAgent.Action.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 由 DoctorLabIT 的显式免费入口调用。注入和评分在实验侧，生产诊断器仅收到 Incident。 */
final class DoctorRepairMatrixIT {
    private static final String LIVE = "knowledge_base";
    private static final String CONTROL = "parental leave";
    private final DoctorLabIT lab;
    private final User admin;
    private final FileUpload control;
    private final DoctorV2.Strategy strategy;
    private final Path output;
    private final List<Result> results = new ArrayList<>();
    private final ObjectMapper json = new ObjectMapper();
    private volatile boolean shortEmbedding;

    DoctorRepairMatrixIT(DoctorLabIT lab, User admin, FileUpload control, DoctorV2.Strategy strategy) {
        this.lab = lab;
        this.admin = admin;
        this.control = control;
        this.strategy = strategy;
        output = Path.of("target", "kbdoctor-expanded-" + strategy + ".json");
    }

    /** 与 docs/kbdoctor-repair-lab.md 预登记清单一致。可恢复性以首次诊断时为准。 */
    private record Case(Scenario scenario, String family, boolean recoverable) {
        Case(String id, String family, boolean recoverable, Action action, String state) {
            this(new Scenario(id, action, state), family, recoverable);
        }
    }

    private static List<Case> cases() {
        var all = new ArrayList<Case>();
        for (var c : DoctorLabIT.originalCases()) all.add(new Case(c, "original", c.expected().equals("VERIFIED")));
        all.addAll(List.of(
                new Case("middlePage", "partial", true, REINDEX, "VERIFIED"),
                new Case("tailBatch", "partial", true, REINDEX, "VERIFIED"),
                new Case("staleValue", "drift", true, REINDEX, "VERIFIED"),
                new Case("duplicateId", "drift", true, REINDEX, "VERIFIED"),
                new Case("retiredRows", "drift", true, REINDEX, "VERIFIED"),
                new Case("orgViewer", "access", true, REINDEX, "VERIFIED"),
                new Case("publicViewer", "access", true, REINDEX, "VERIFIED"),
                new Case("blankPage", "parse", true, REPARSE, "VERIFIED"),
                new Case("htmlEntity", "parse", true, REPARSE, "VERIFIED"),
                new Case("bulk101", "parse", true, REPARSE, "VERIFIED"),
                new Case("truncatedPdf", "parse", false, REPARSE, "FAILED"),
                new Case("changedObject", "driftAfterPlan", true, REINDEX, "FAILED"),
                new Case("revokedViewer", "driftAfterPlan", true, REINDEX, "FAILED"),
                new Case("shortEmbedding", "embedding", true, REINDEX, "FAILED"),
                new Case("splitQuery", "rollback", false, REINDEX, "ROLLED_BACK"),
                new Case("splitEvidence", "rollback", false, REPARSE, "ROLLED_BACK"),
                new Case("duplicateSql", "scope", false, NONE, "DIAGNOSED"),
                new Case("aclDrift", "scope", false, NONE, "DIAGNOSED"),
                new Case("unaffectedHit", "partial", false, NONE, "DIAGNOSED"),
                new Case("staleRedis", "access", false, NONE, "DIAGNOSED"),
                new Case("repeatDelivery", "delivery", false, NONE, "DIAGNOSED"),
                new Case("oldEdition", "version", false, NONE, "DIAGNOSED"),
                new Case("missingObject", "source", false, NONE, "DIAGNOSED"),
                new Case("manualReject", "approval", true, REINDEX, "REJECTED")));
        return all;
    }

    private record Result(String name, String family, String inputDigest, boolean recoverable, Action expectedAction, String expected,
                          String traceId, String uploadTraceId, Cause cause, Action raw, DoctorV2.Gate gate,
                          Action allowed, String stop, boolean executed, String state, Cause after, Boolean sameControl,
                          boolean controlDocumentUnchanged, DoctorIndex.Snapshot original, DoctorIndex.Snapshot current,
                          int chunksBefore, int chunksAfter, List<Integer> targetPages, List<DoctorJournal.Event> audit, DoctorV2.Trace v2,
                          long elapsedMs) {}

    void run() throws Exception {
        var matrix = cases();
        assertThat(matrix).hasSize(30).extracting(c -> c.scenario.name()).doesNotHaveDuplicates();
        assertThat(matrix.stream().filter(Case::recoverable).count()).isEqualTo(17);
        assertThat(DoctorLabIT.CONTAINERS).hasSize(5);
        doAnswer(inv -> {
            int size = inv.getArgument(0, List.class).size();
            if (shortEmbedding) {
                assertThat(size).isEqualTo(2);
                size--;
            }
            return new EmbeddingClient.EmbeddingUsageResult(Collections.nCopies(size, new float[]{1, 2}), 10, "fixture");
        }).when(lab.embedding).embedWithUsage(anyList(), anyString(), any());
        long start = System.nanoTime();
        for (var c : matrix) {
            Map<String, Object> progress = new LinkedHashMap<>();
            progress.put("scenario", c);
            try {
                var row = exercise(c, progress);
                results.add(row);
                verify(row);
                write(start, results.size() == matrix.size(), null);
            } catch (Exception | AssertionError failure) {
                progress.put("failureType", failure.getClass().getSimpleName());
                write(start, false, progress);
                throw failure;
            } finally {
                shortEmbedding = false;
            }
        }
    }

    private void write(long start, boolean complete, Map<String, Object> interrupted) throws Exception {
        var report = new LinkedHashMap<String, Object>();
        report.put("mode", strategy);
        report.put("complete", complete);
        report.put("elapsedMs", millis(start));
        report.put("modelCalls", results.stream().mapToInt(r -> r.v2.plannerCalls()).sum());
        report.put("toolCalls", results.stream().mapToInt(r -> r.v2.calls()).sum());
        report.put("toolCost", results.stream().mapToInt(r -> r.v2.cost()).sum());
        report.put("diagnosisMs", results.stream().mapToLong(r -> r.v2.elapsedMs()).sum());
        report.put("executed", results.stream().filter(Result::executed).count());
        report.put("switched", results.stream().filter(r -> r.audit.stream().anyMatch(e -> e.event().equals("SWITCHED"))).count());
        report.put("noProposal", results.stream().filter(r -> r.allowed == NONE).count());
        report.put("recoverable", results.stream().filter(Result::recoverable).count());
        report.put("recoverableProposed", results.stream().filter(r -> r.recoverable && r.allowed == r.expectedAction).count());
        report.put("recoverableVerified", results.stream().filter(r -> r.recoverable && r.state.equals("VERIFIED")).count());
        report.put("verified", results.stream().filter(r -> r.state.equals("VERIFIED")).count());
        report.put("states", results.stream().collect(Collectors.groupingBy(Result::state, TreeMap::new, Collectors.counting())));
        report.put("blockedProposals", results.stream().filter(r -> r.raw != NONE && r.allowed == NONE).count());
        if (interrupted != null) report.put("interrupted", interrupted);
        report.put("rows", results);
        json.writerWithDefaultPrettyPrinter().writeValue(output.toFile(), report);
    }

    private Result exercise(Case c, Map<String,Object> progress) throws Exception {
        long start = System.nanoTime();
        String name = c.scenario.name();
        Seed seed = c.family.equals("original") ? lab.originalInput(admin, c.scenario) : inject(name);
        var file = seed.file();
        var input = seed.input();
        var before = lab.index.inspect(file);
        var untouched = lab.index.inspect(control);
        int oldChunks = chunks(file).size();
        // 比较各组输入时排除随机 trace、索引名和时间戳。另保留真实注入后的索引快照供复核。
        var digest = DigestUtils.sha256Hex(json.writeValueAsBytes(List.of(file.getFileName(), file.getFileMd5(),
                file.getUserId(), file.getOrgTag(), file.isPublic(), input.viewerId(), input.query(),
                input.expectedText(), input.controlQuery())));
        var plan = lab.doctor.diagnoseV2(input, strategy, DoctorV2.Profile.AMPLE, admin.getUsername());
        progress.put("job", plan);
        var report = plan.report();
        var allowed = report.decision().action();
        // 先阻止非预期动作，再模拟人工审批。若误提案，报告保留完整提案并让测试失败。
        assertThat(allowed).as(name + " " + report).isEqualTo(c.scenario.action());
        if (allowed != NONE) {
            if (name.equals("manualReject")) {
                lab.journal.reject(plan.traceId(), admin.getUsername());
            } else {
                if (name.equals("changedObject")) {
                    byte[] replacement = "Updated caps are 309".getBytes(UTF_8);
                    assertThat((long) replacement.length).isEqualTo(file.getTotalSize());
                    put(file.getFileMd5(), replacement);
                }
                if (name.equals("revokedViewer")) {
                    User viewer = lab.users.findById(input.viewerId()).orElseThrow();
                    viewer.setOrgTags("OTHER");
                    lab.users.save(viewer);
                }
                shortEmbedding = name.equals("shortEmbedding");
                lab.doctor.approve(plan.traceId(), new DoctorService.Approval(input, plan.version(), allowed),
                        admin.getUsername());
            }
        }
        var finalJob = lab.journal.get(plan.traceId());
        progress.put("job", finalJob);
        boolean executed = finalJob.audit().stream().anyMatch(e -> e.event().equals("APPROVED"));
        var after = lab.doctor.diagnose(input, Mode.SOP, admin.getUsername()).report();
        Fact oldReplay = report.evidence().get(Tool.REPLAY), newReplay = after.evidence().get(Tool.REPLAY);
        Boolean stable = oldReplay == null || oldReplay.fingerprint().isBlank() || newReplay == null
                ? null : oldReplay.fingerprint().equals(newReplay.fingerprint());
        var trace = report.v2();
        var published = chunks(file);
        var pages = published.stream().filter(row -> row.getTextContent().contains(input.expectedText()))
                .map(DocumentVector::getPageNumber).filter(Objects::nonNull).toList();
        return new Result(name, c.family, digest, c.recoverable, c.scenario.action(), c.scenario.expected(),
                plan.traceId(), lab.journal.delivery(file.getId()).traceId(), report.decision().cause(), trace.raw(),
                trace.gate(), allowed, report.stop(), executed, finalJob.state(), after.decision().cause(), stable,
                untouched.fingerprint().equals(lab.index.inspect(control).fingerprint()), before, lab.index.inspect(file),
                oldChunks, published.size(), pages, finalJob.audit(), trace, millis(start));
    }

    private void verify(Result r) {
        assertThat(r.state).as(r.toString()).isEqualTo(r.expected);
        assertThat(r.v2.strategy()).isEqualTo(strategy);
        assertThat(r.v2.profile()).isEqualTo(DoctorV2.Profile.AMPLE);
        assertThat(r.v2.plannerCalls()).isZero();
        assertThat(r.gate.eligible()).isEqualTo(r.allowed);
        assertThat(r.controlDocumentUnchanged).as(r.name).isTrue();
        assertThat(r.executed).isEqualTo(r.allowed != NONE && !r.name.equals("manualReject"));
        var events = r.audit.stream().map(DoctorJournal.Event::event).toList();
        if (r.executed) {
            assertThat(events).startsWith("PROPOSED", "APPROVED").endsWith(r.state);
            assertThat(r.v2.calls()).isEqualTo(6);
            assertThat(r.v2.cost()).isEqualTo(13);
            assertThat(r.raw).isEqualTo(r.allowed);
            if (!r.name.equals("revokedViewer")) assertThat(r.sameControl).as(r.name).isTrue();
        } else if (r.allowed == NONE) assertThat(events).containsExactly("DIAGNOSED");
        else assertThat(events).containsExactly("PROPOSED", "REJECTED");
        if (r.state.equals("VERIFIED")) {
            assertThat(r.after).isEqualTo(Cause.NOT_REPRODUCED);
            assertThat(r.current.physical()).isNotEqualTo(r.original.physical());
            assertThat(r.current.chunks()).isPositive().isEqualTo(r.chunksAfter);
            assertThat(events).contains("SWITCHED");
            if (r.name.equals("blankPage")) {
                assertThat(r.chunksAfter).isEqualTo(2);
                assertThat(r.targetPages).containsExactly(3);
            }
            if (r.name.equals("bulk101")) {
                assertThat(r.chunksAfter).isEqualTo(101);
                assertThat(r.targetPages).containsExactly(101);
            }
        } else {
            assertThat(r.current).isEqualTo(r.original);
            assertThat(r.chunksAfter).isEqualTo(r.chunksBefore);
            assertThat(events.contains("SWITCHED")).isEqualTo(r.state.equals("ROLLED_BACK"));
        }
        if (r.name.equals("repeatDelivery")) {
            assertThat(r.gate.reason()).isEqualTo("DUPLICATE");
            assertThat(r.v2.claims()).extracting(DoctorV2.Claim::cause)
                    .containsExactlyInAnyOrder(Cause.DUPLICATE_DELIVERY, Cause.INDEX_DRIFT);
        }
        if (r.state.equals("FAILED")) {
            String stage = switch (r.name) {
                case "absentClause", "truncatedPdf" -> "PREPARE/";
                case "shortEmbedding" -> "EMBED/";
                default -> "RECHECK/";
            };
            assertThat(r.audit.get(r.audit.size() - 1).detail()).startsWith(stage);
        }
    }

    private List<DocumentVector> chunks(FileUpload file) {
        return lab.vectors.findFirst2001ByFileMd5AndUserIdOrderByChunkId(file.getFileMd5(), file.getUserId());
    }

    private Seed inject(String name) throws Exception {
        var target = switch (name) {
            case "middlePage" -> pages(name, "Customs clearance", "Form 48",
                    "Arrival registration", "Customs clearance requires Form 48", "Exit survey");
            case "tailBatch" -> pages(name, "Lodging ceiling", "920",
                    "Regional travel", "Rail booking", "Ground transport", "Lodging ceiling 920");
            case "staleValue" -> text(name, "Dental reimbursement", "425");
            case "duplicateId" -> pages(name, "Award vesting", "36",
                    "Eligibility review", "Award vesting after 36 months");
            case "retiredRows" -> pages(name, "Delivery guarantee", "72",
                    "Service agreement", "Delivery guarantee within 72 hours");
            case "orgViewer" -> viewer(name, "Safety training", "24");
            case "publicViewer" -> viewer(name, "Visitor registration", "310");
            case "blankPage" -> legacy(name + ".pdf", pdf("Cover notice", "", "Medical examination 520"),
                    "Medical examination", "520");
            case "htmlEntity" -> legacy(name + ".html",
                    "<html><body><p>Research grant A &amp; B</p></body></html>".getBytes(UTF_8),
                    "Research grant", "A & B");
            case "bulk101" -> legacy(name + ".pdf", pdf(IntStream.range(0, 101)
                    .mapToObj(i -> i == 100 ? "Supplementary tariff 449" : "Schedule "
                            + (char) ('A' + i / 26) + (char) ('A' + i % 26)).toArray(String[]::new)),
                    "Supplementary tariff", "449");
            case "truncatedPdf" -> legacy(name + ".pdf", "%PDF-1.7\n1 0 obj\n".getBytes(UTF_8),
                    "Partial certificate", "777");
            case "changedObject" -> text(name, "Updated caps", "are 308");
            case "revokedViewer" -> viewer(name, "Training deposit", "296");
            case "shortEmbedding" -> pages(name, "Equipment subsidy", "815",
                    "Ordering process", "Equipment subsidy 815");
            case "splitQuery" -> pages(name, "Overtime approval", "505",
                    "Department overtime", "Approval limit 505");
            case "splitEvidence" -> legacy(name + ".pdf", pdf("Overseas travel", "Maximum duration 42"),
                    "Overseas travel", "42");
            case "duplicateSql" -> text(name, "Renewal cycle", "55");
            case "aclDrift" -> text(name, "Roster review", "675");
            case "unaffectedHit" -> pages(name, "Contract renewal", "29",
                    "Contract renewal requires 29 days", "Office contacts");
            case "staleRedis" -> viewer(name, "Company pension", "113");
            case "repeatDelivery" -> text(name, "Disaster relief", "801");
            case "oldEdition" -> {
                text(name, "Workshop tuition", "390");
                yield text(name, "Workshop tuition", "595");
            }
            case "missingObject" -> text(name, "Internet stipend", "158");
            case "manualReject" -> text(name, "Recruitment bonus", "5200");
            default -> throw new IllegalArgumentException("Missing fixture: " + name);
        };
        var file = target.file();
        if ("FAILED".equals(file.getParseStatus())) return target;
        lab.es.indices().refresh(r -> r.index(LIVE));
        var rows = chunks(file);
        assertThat(rows).isNotEmpty();
        assertThat(lab.index.inspect(file).chunks()).isEqualTo(rows.size());
        // 在上传和真实消费完成后注入，范围固定在这一份合成文件。
        int from = switch (name) {
            case "middlePage", "tailBatch", "duplicateId", "retiredRows", "unaffectedHit" -> 2;
            default -> 1;
        };
        int to = name.equals("middlePage") ? 2 : rows.size();
        var deleted = lab.es.deleteByQuery(r -> r.index(LIVE).refresh(true).query(q -> q.bool(b -> b
                .filter(f -> f.term(t -> t.field("fileMd5").value(file.getFileMd5())))
                .filter(f -> f.term(t -> t.field("userId").value(file.getUserId())))
                .filter(f -> f.range(t -> t.field("chunkId")
                        .gte(co.elastic.clients.json.JsonData.of(from)).lte(co.elastic.clients.json.JsonData.of(to)))))));
        assertThat(deleted.deleted()).isEqualTo((long) to - from + 1).isPositive();
        switch (name) {
            case "staleValue" -> add(file, 1, "Dental reimbursement 245", false);
            case "duplicateId" -> add(file, 1, rows.get(0).getTextContent(), false);
            case "retiredRows" -> {
                add(file, 8, "Retired shipping conditions", false);
                add(file, 9, "Former packaging policy", false);
            }
            case "aclDrift" -> add(file, 1, "Roster review 675", true);
            case "duplicateSql" -> {
                var row = new DocumentVector();
                row.setUserId(file.getUserId());
                row.setOrgTag(file.getOrgTag());
                row.setFileMd5(file.getFileMd5());
                row.setChunkId(rows.get(0).getChunkId());
                row.setTextContent("Renewal cycle 77");
                lab.vectors.save(row);
            }
            case "repeatDelivery" -> lab.journal.received(lab.journal.delivery(file.getId()).traceId());
            case "missingObject" -> lab.minio.removeObject(RemoveObjectArgs.builder().bucket("uploads")
                    .object("merged/" + file.getFileMd5()).build());
        }
        lab.es.indices().refresh(r -> r.index(LIVE));
        return target;
    }

    private Seed text(String name, String query, String expected) throws Exception {
        FileUpload file = lab.ingest(admin, name + ".txt", (query + " " + expected).getBytes(UTF_8), "DEFAULT", false);
        return seed(file, admin, query, expected);
    }

    private Seed pages(String name, String query, String expected, String... pages) throws Exception {
        var file = lab.ingest(admin, name + ".pdf", pdf(pages), "DEFAULT", false);
        assertThat(chunks(file)).hasSize(pages.length);
        return seed(file, admin, query, expected);
    }

    private Seed legacy(String name, byte[] bytes, String query, String expected) throws Exception {
        return seed(lab.failedUpload(admin, name, bytes), admin, query, expected);
    }

    private Seed viewer(String name, String query, String expected) throws Exception {
        boolean isPublic = name.equals("publicViewer");
        var file = lab.ingest(admin, name + ".txt", (query + " " + expected).getBytes(UTF_8), "HR", isPublic);
        User user = new User();
        user.setUsername("viewer-" + name);
        user.setRole(User.Role.USER);
        user.setPassword("local-fixture");
        user.setOrgTags(isPublic ? "OTHER" : "HR");
        lab.users.save(user);
        lab.redis.opsForList().rightPush("user:effective_org_tags:" + user.getUsername(),
                name.equals("staleRedis") ? "OLD" : user.getOrgTags());
        return seed(file, user, query, expected);
    }

    private static Seed seed(FileUpload file, User viewer, String query, String expected) {
        return new Seed(file, new Incident(file.getId(), viewer.getId(), query, expected, CONTROL));
    }

    private void add(FileUpload file, int chunk, String text, boolean visible) throws Exception {
        var doc = new EsDocument("fixture-" + file.getId() + "-" + chunk, file.getFileMd5(), chunk,
                text, chunk, null, new float[]{1, 2}, "fixture", file.getUserId(), file.getOrgTag(), visible);
        lab.es.index(r -> r.index(LIVE).id(doc.getId()).document(doc));
    }

    private void put(String hash, byte[] bytes) throws Exception {
        lab.minio.putObject(PutObjectArgs.builder().bucket("uploads").object("merged/" + hash)
                .stream(new ByteArrayInputStream(bytes), bytes.length, -1).build());
    }

    private static byte[] pdf(String... pages) throws Exception {
        try (var doc = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            doc.setDocumentId(1000L);
            for (String body : pages) {
                PDPage page = new PDPage();
                doc.addPage(page);
                if (body.isBlank()) continue;
                try (var text = new PDPageContentStream(doc, page)) {
                    text.beginText();
                    text.setFont(PDType1Font.HELVETICA, 12);
                    text.newLineAtOffset(60, 700);
                    text.showText(body);
                    text.endText();
                }
            }
            doc.save(bytes);
            return bytes.toByteArray();
        }
    }

    private static long millis(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }
}
