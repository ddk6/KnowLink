package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.model.*;
import com.yizhaoqi.smartpai.repository.*;
import com.yizhaoqi.smartpai.service.UploadService;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import io.minio.StatObjectResponse;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"kbdoctor.enabled=true", "kbdoctor.repair-enabled=true",
        "spring.datasource.url=jdbc:h2:mem:doctor;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=false"})
@AutoConfigureMockMvc
class DoctorFlowTest {
    static final String PATH = "/api/v1/admin/kbdoctor";
    @Autowired MockMvc mvc;
    @Autowired DoctorJournal journal;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired UserRepository users;
    @Autowired FileUploadRepository files;
    @Autowired DocumentVectorRepository vectors;
    @MockitoBean KafkaAdmin kafka;
    @MockitoBean MinioClient minio;
    @MockitoBean DoctorReplay replay;
    @MockitoBean DoctorIndex index;
    @MockitoBean EmbeddingClient embeddings;
    @MockitoBean UploadService storage;
    private final AtomicBoolean changedControl = new AtomicBoolean();
    private final AtomicReference<DoctorIndex.Snapshot> live = new AtomicReference<>();
    private Incident input;
    private FileUpload file;
    private String actor;
    private static final String BODY = "Business travel limit 600 per day";

    @BeforeEach void setup() throws Exception {
        User user = new User();
        actor = "admin-" + UUID.randomUUID();
        user.setUsername(actor);
        user.setPassword("fixture");
        user.setRole(User.Role.ADMIN);
        users.save(user);
        file = new FileUpload();
        file.setUserId(user.getId().toString());
        file.setFileMd5(UUID.randomUUID().toString().replace("-", ""));
        file.setTotalSize(BODY.length());
        file.setStatus(FileUpload.STATUS_COMPLETED);
        file.setFileName("policy.txt");
        file.setParseStatus("COMPLETED");
        files.save(file);
        input = new Incident(file.getId(), user.getId(), "travel limit", "600", "parental leave");
        when(replay.access(any(), anyLong())).thenReturn(new DoctorReplay.Access(true, false, "scope"));
        var stat = mock(StatObjectResponse.class);
        when(stat.size()).thenReturn(file.getTotalSize());
        when(stat.etag()).thenReturn("version1");
        when(minio.statObject(any())).thenReturn(stat);
        live.set(new DoctorIndex.Snapshot("kb-v1", true, 0, DoctorIndex.fingerprint(Map.of())));
        when(index.inspect(any())).thenAnswer(i -> live.get());
        when(index.rebuild(any(), anyList(), any(DoctorIndex.Snapshot.class), anyString())).thenAnswer(i -> {
            assertThat(live.get()).isEqualTo(i.getArgument(2, DoctorIndex.Snapshot.class));
            List<EsDocument> docs = i.getArgument(1);
            var map = docs.stream().collect(Collectors.toMap(EsDocument::getChunkId, EsDocument::getTextContent));
            live.set(new DoctorIndex.Snapshot("kb-v2", true, docs.size(), DoctorIndex.fingerprint(map)));
            return "kb-v2";
        });
        when(replay.replay(any(), anyLong(), anyString(), anyString(), anyString())).thenAnswer(i ->
                new DoctorReplay.Replay(live.get().chunks() != 0, false, true,
                        changedControl.get() && live.get().chunks() > 0 ? "changed" : "stable"));
        when(embeddings.embedWithUsage(anyList(), anyString(), any())).thenReturn(
                new EmbeddingClient.EmbeddingUsageResult(List.of(new float[]{1,2}), 10, "mock-v1"));
    }

    @Test void checkAnchorsAgainstAnActualSourceAndBoundParseArtifact() throws Exception {
        byte[] source = BODY.getBytes(StandardCharsets.UTF_8);
        file.setFileMd5(DigestUtils.md5Hex(source));
        file.setParseMethod("MINERU");
        files.save(file);
        db.update("INSERT INTO mineru_parse_result(file_md5,full_md,parse_status) VALUES (?,?,?)",
                file.getFileMd5(), BODY, "SUCCESS");
        saveChunk();
        var job = diagnoseV2(DoctorV2.Strategy.ADAPTIVE, DoctorV2.Profile.AMPLE);
        String path = PATH + "/" + job.traceId() + "/content-check";
        mvc.perform(post(path).with(user(actor).roles("USER")).contentType("application/json")
                .content(json.writeValueAsBytes(input))).andExpect(status().isForbidden());
        request(path,new Incident(file.getId(),input.viewerId(),"different","600","control"),409);
        verifyNoInteractions(storage);
        when(storage.getMergedFileStream(file.getFileMd5())).thenReturn(new GetObjectResponse(
                new okhttp3.Headers.Builder().build(), "uploads", "us-east-1", "merged/key",
                new ByteArrayInputStream(source)));
        var response = mvc.perform(post(path).with(user(actor).roles("ADMIN")).contentType("application/json")
                .content(json.writeValueAsBytes(input))).andExpect(status().isOk()).andReturn().getResponse();
        var check = json.readValue(response.getContentAsByteArray(), DoctorContent.Result.class);
        assertThat(check.finding()).isEqualTo(DoctorContent.Finding.PRESENT_IN_CHUNK);
        assertThat(check.markdownMatch()).isTrue();
        assertThat(check.chunkIds()).containsExactly(1);
        assertThat(journal.get(job.traceId()).audit()).extracting(DoctorJournal.Event::event).contains("CONTENT_CHECK");
        when(replay.access(any(), anyLong())).thenReturn(new DoctorReplay.Access(false, false, "revoked"));
        request(path,input,403);
        verify(storage,times(1)).getMergedFileStream(anyString());
        verifyNoInteractions(embeddings);
    }

    @Test void previewAndInspectUnfinishedSwitchWithoutChangingStateOrReleasingLock() throws Exception {
        saveChunk();
        var job = diagnoseV2(DoctorV2.Strategy.ADAPTIVE, DoctorV2.Profile.AMPLE);
        String path = PATH + "/" + job.traceId() + "/plan";
        mvc.perform(get(path).with(user("viewer").roles("USER"))).andExpect(status().isForbidden());
        var response = mvc.perform(get(path).with(user(actor).roles("ADMIN")))
                .andExpect(status().isOk()).andReturn().getResponse();
        var plan = json.readValue(response.getContentAsByteArray(), DoctorService.RepairPlan.class);
        assertThat(plan.plannedChunks()).isOne();
        assertThat(plan.currentIndex()).isEqualTo("kb-v1");
        assertThat(plan.candidateIndex()).isEqualTo("kbdoctor-" + job.traceId());
        assertThat(plan.version()).isEqualTo(job.version());
        journal.claim(job.traceId(), actor, "example-" + job.traceId());
        try {
            when(index.recoveryObservation(plan.currentIndex(), job.traceId())).thenReturn("CANDIDATE_AT_MARKER");
            var observation = mvc.perform(get(PATH + "/recovery").with(user(actor).roles("ADMIN")))
                    .andExpect(status().isOk()).andReturn().getResponse();
            var recovery = json.readValue(observation.getContentAsByteArray(), DoctorService.Recovery[].class);
            assertThat(recovery).hasSize(1);
            assertThat(recovery[0].switchRecorded()).isFalse();
            assertThat(recovery[0].observation()).isEqualTo("CANDIDATE_AT_MARKER");
            assertThat(journal.get(job.traceId()).state()).isEqualTo("RUNNING");
            mvc.perform(get(path).with(user(actor).roles("ADMIN"))).andExpect(status().isConflict());
            verify(index,never()).rollback(anyString(),anyString());
        } finally {
            journal.finish(job.traceId(),actor,"FAILED","end test");
        }
    }

    private void saveChunk() {
        var row = new DocumentVector();
        row.setChunkId(1);
        row.setTextContent(BODY);
        row.setUserId(file.getUserId());
        row.setFileMd5(file.getFileMd5());
        vectors.save(row);
    }

    private DoctorJournal.Job request(String url, Object body, int expected) throws Exception {
        var response = mvc.perform(post(url).with(user(actor).roles("ADMIN")).contentType("application/json")
                        .content(json.writeValueAsBytes(body))).andExpect(status().is(expected)).andReturn().getResponse();
        return expected == 200 ? json.readValue(response.getContentAsByteArray(), DoctorJournal.Job.class) : null;
    }

    private DoctorJournal.Job execute(DoctorJournal.Job plan, int expected) throws Exception {
        return request(PATH + "/" + plan.traceId() + "/approve",
                new DoctorService.Approval(input, plan.version(), plan.report().decision().action()), expected);
    }

    private DoctorJournal.Job diagnoseV2(DoctorV2.Strategy strategy, DoctorV2.Profile profile) throws Exception {
        var job = request(PATH + "/v2?strategy=" + strategy + "&profile=" + profile, input, 200);
        var trace = job.report().v2();
        assertThat(trace.strategy()).isEqualTo(strategy);
        assertThat(trace.calls()).isEqualTo(job.report().evidence().size());
        assertThat(json.writeValueAsString(job)).doesNotContain(input.query(), input.controlQuery(), BODY);
        return job;
    }

    @ParameterizedTest
    @EnumSource(value = DoctorV2.Strategy.class, names = {"ADAPTIVE", "BRANCH"})
    void v2ChecksBothAdminRoleAndViewerAccessBeforeReadingContent(DoctorV2.Strategy strategy) throws Exception {
        mvc.perform(post(PATH + "/v2?strategy=" + strategy + "&profile=AMPLE")
                        .with(user("guest").roles("USER")).contentType("application/json")
                        .content(json.writeValueAsBytes(input))).andExpect(status().isForbidden());
        verifyNoInteractions(replay);
        when(replay.access(any(), anyLong())).thenReturn(new DoctorReplay.Access(false, false, "revoked"));
        var denied = diagnoseV2(strategy, DoctorV2.Profile.AMPLE);
        assertThat(denied.report().decision().cause()).isEqualTo(Cause.NO_ACCESS);
        assertThat(denied.report().decision().action()).isEqualTo(Action.NONE);
        assertThat(denied.report().evidence()).containsOnlyKeys(Tool.ACCESS);
        assertThat(denied.report().v2().cost()).isOne();
        execute(denied, 409);
        verify(replay, never()).replay(any(), anyLong(), anyString(), anyString(), anyString());
        verifyNoInteractions(minio, index, storage, embeddings);
    }

    @ParameterizedTest
    @EnumSource(value = DoctorV2.Strategy.class, names = {"ADAPTIVE", "BRANCH"})
    void v2InsufficientBudgetOrMissingControlNeverAuthorizesAWrite(DoctorV2.Strategy strategy) throws Exception {
        saveChunk();
        for (var profile : List.of(DoctorV2.Profile.CALLS, DoctorV2.Profile.COST)) {
            var job = diagnoseV2(strategy, profile);
            var trace = job.report().v2();
            if (profile == DoctorV2.Profile.CALLS) assertThat(trace.calls()).isBetween(1, 4);
            if (profile == DoctorV2.Profile.COST) assertThat(trace.cost()).isBetween(1, 7);
            assertThat(trace.calls()).isLessThan(6);
            assertThat(job.report().decision().action()).isEqualTo(Action.NONE);
            assertThat(job.state()).isEqualTo("DIAGNOSED");
            request(PATH + "/" + job.traceId() + "/approve",
                    new DoctorService.Approval(input, job.version(), Action.REINDEX), 409);
        }
        when(replay.replay(any(), anyLong(), anyString(), anyString(), anyString()))
                .thenReturn(new DoctorReplay.Replay(false, false, false, ""));
        var job = diagnoseV2(strategy, DoctorV2.Profile.AMPLE);
        assertThat(job.report().decision().action()).isEqualTo(Action.NONE);
        assertThat(job.audit()).extracting(DoctorJournal.Event::event).containsExactly("DIAGNOSED");
        execute(job, 409);
        verifyNoInteractions(embeddings);
        verify(index, never()).rebuild(any(), anyList(), any(), anyString());
    }

    @ParameterizedTest
    @EnumSource(value = DoctorV2.Strategy.class, names = {"ADAPTIVE", "BRANCH"})
    void v2ApprovesCompleteEvidenceOnceAndPreservesTrace(DoctorV2.Strategy strategy) throws Exception {
        saveChunk();
        var plan = diagnoseV2(strategy, DoctorV2.Profile.AMPLE);
        assertThat(plan.report().decision().action()).isEqualTo(Action.REINDEX);
        assertThat(plan.report().evidence()).containsOnlyKeys(Tool.values());
        assertThat(plan.report().v2().cost()).isEqualTo(13);
        verifyNoInteractions(embeddings);
        var done = execute(plan, 200);
        assertThat(done.state()).as(done.toString()).isEqualTo("VERIFIED");
        assertThat(done.report().v2()).isEqualTo(plan.report().v2());
        assertThat(done.audit()).extracting(DoctorJournal.Event::event)
                .containsExactly("PROPOSED", "APPROVED", "SWITCHED", "VERIFIED");
        execute(plan, 409);
        verify(index, times(1)).rebuild(any(), anyList(), any(), eq(plan.traceId()));
        var healthy = diagnoseV2(strategy, DoctorV2.Profile.AMPLE).report();
        assertThat(healthy.decision().cause()).isEqualTo(Cause.NOT_REPRODUCED);
        assertThat(healthy.decision().action()).isEqualTo(Action.NONE);
        if (strategy == DoctorV2.Strategy.ADAPTIVE) {
            assertThat(healthy.stop()).isEqualTo("EARLY");
            assertThat(healthy.evidence()).doesNotContainKey(Tool.SOURCE);
        }
    }

    @Test void v2CountsTimeoutAndRetryButBindsOnlyRecoveredEvidenceToApproval() throws Exception {
        saveChunk();
        when(index.inspect(any())).thenThrow(new java.net.SocketTimeoutException()).thenAnswer(i -> live.get());
        var plan = request(PATH + "/v2?strategy=ADAPTIVE&profile=AMPLE", input, 200);
        var trace = plan.report().v2();
        assertThat(trace.calls()).isEqualTo(7);
        assertThat(trace.cost()).isEqualTo(16);
        assertThat(trace.steps()).filteredOn(step -> step.tool() == Tool.INDEX)
                .extracting(DoctorV2.Step::state).containsExactly("TIMEOUT", "ALIAS");
        assertThat(plan.report().evidence().get(Tool.INDEX).state()).isEqualTo("ALIAS");
        assertThat(execute(plan, 200).state()).isEqualTo("VERIFIED");
    }

    @Test void v2PersistentReplayConflictIsNotARepairProposal() throws Exception {
        saveChunk();
        when(replay.replay(any(), anyLong(), anyString(), anyString(), anyString()))
                .thenReturn(new DoctorReplay.Replay(true, false, true, "stable"));
        var job = request(PATH + "/v2?strategy=ADAPTIVE&profile=AMPLE", input, 200);
        assertThat(job.report().stop()).isEqualTo("CONFLICT");
        assertThat(job.report().decision().action()).isEqualTo(Action.NONE);
        verify(index, times(2)).inspect(any());
        verifyNoInteractions(embeddings);
        execute(job, 409);
    }

    @Test void v2RechecksAccessBeforeEmbeddingAndChecksIndexAgainAfterEmbedding() throws Exception {
        saveChunk();
        var first = diagnoseV2(DoctorV2.Strategy.ADAPTIVE, DoctorV2.Profile.AMPLE);
        when(replay.access(any(), anyLong())).thenReturn(new DoctorReplay.Access(false, false, "revoked"));
        assertThat(execute(first, 200).state()).isEqualTo("FAILED");
        verifyNoInteractions(embeddings);

        when(replay.access(any(), anyLong())).thenReturn(new DoctorReplay.Access(true, false, "new-grant"));
        var second = diagnoseV2(DoctorV2.Strategy.ADAPTIVE, DoctorV2.Profile.AMPLE);
        when(embeddings.embedWithUsage(anyList(), anyString(), any())).thenAnswer(invocation -> {
            live.set(new DoctorIndex.Snapshot("new-alias-target", true, 0, DoctorIndex.fingerprint(Map.of())));
            return new EmbeddingClient.EmbeddingUsageResult(List.of(new float[]{1, 2}), 10, "mock-v1");
        });
        var stopped = execute(second, 200);
        assertThat(stopped.state()).isEqualTo("FAILED");
        assertThat(stopped.audit()).extracting(DoctorJournal.Event::event).containsExactly("PROPOSED", "APPROVED", "FAILED");
        verify(embeddings, times(1)).embedWithUsage(anyList(), anyString(), any());
        verify(index, never()).rebuild(any(), anyList(), any(), anyString());
    }

    @Test void optionalReportsAreValidatedAndBoundToTheApprovedRequest() throws Exception {
        assertThat(json.valueToTree(input).has("symptoms")).isFalse();
        saveChunk();
        ObjectNode body = json.valueToTree(input);
        ObjectNode hints = body.putObject("symptoms");
        hints.put("olderVisible", "paste-private-document-here");
        request(PATH + "/v2", body, 400);
        hints.put("olderVisible","YES").put("scope","SELF").put("peersNormal","YES");
        var job = request(PATH + "/v2?strategy=BRANCH", body, 200);
        var report = job.report();
        assertThat(report.v2().symptoms().missing()).isEqualTo(Missing.UNKNOWN);
        assertThat(report.v2().symptoms().olderVisible()).isEqualTo(Answer.YES);
        assertThat(report.v2().steps().get(2).tool()).isEqualTo(Tool.REPLAY);
        assertThat(report.decision().cause()).isEqualTo(Cause.INDEX_DRIFT);
        assertThat(report.v2().gate().eligible()).isEqualTo(Action.REINDEX);
        execute(job,409);
        verifyNoInteractions(embeddings);
        input = json.treeToValue(body,Incident.class);
        assertThat(execute(job,200).state()).isEqualTo("VERIFIED");
    }

    @Test void historicalProposalsWithoutModelOrV2FieldsRemainReadableAndApprovable() throws Exception {
        saveChunk();
        var plan = request(PATH, input, 200);
        ObjectNode legacy = json.valueToTree(plan.report());
        legacy.remove(List.of("v2", "model"));
        // 按历史算法独立重算版本，避免只覆盖新代码写入后自行读取的路径。
        String version = DigestUtils.sha256Hex(json.writeValueAsBytes(List.of(input,
                new TreeMap<>(plan.report().evidence()), plan.report().decision().action())));
        assertThat(db.update("UPDATE kbdoctor_job SET report_json=?,version_hash=? WHERE trace_id=?",
                legacy.toString(), version, plan.traceId())).isOne();
        var response = mvc.perform(get(PATH + "/" + plan.traceId()).with(user(actor).roles("ADMIN")))
                .andExpect(status().isOk()).andReturn().getResponse();
        var loaded = json.readValue(response.getContentAsByteArray(), DoctorJournal.Job.class);
        assertThat(loaded.report().v2()).isNull();
        assertThat(loaded.report().model()).isNull();
        assertThat(execute(loaded, 200).state()).isEqualTo("VERIFIED");
    }

    @Test void onlyApprovedScopedPlanMayExecuteOnce() throws Exception {
        saveChunk();
        mvc.perform(post(PATH).with(user("guest").roles("USER")).contentType("application/json")
                .content(json.writeValueAsBytes(input))).andExpect(status().isForbidden());
        request(PATH + "?mode=MODEL", input, 403);
        var trace = journal.created(file.getId());
        var task = new FileProcessingTask(file.getFileMd5(), "unused", file.getFileName(), file.getUserId(), null, false);
        task.setTraceId(trace);
        journal.sent(trace);
        journal.received(json.readValue(json.writeValueAsBytes(task), FileProcessingTask.class).getTraceId());
        var plan = request(PATH, input, 200);
        assertThat(plan.report().evidence().get(Tool.TASK).reference()).isEqualTo(trace);
        assertThat(plan.report().decision().action()).isEqualTo(Action.REINDEX);
        assertThat(json.writeValueAsString(plan)).doesNotContain("travel limit", "parental leave");
        String approve = PATH + "/" + plan.traceId() + "/approve";
        request(approve, new DoctorService.Approval(input, plan.version(), Action.REPARSE), 409);
        request(approve, new DoctorService.Approval(new Incident(input.fileId(), input.viewerId(), "other", "600",
                "parental leave"), plan.version(), Action.REINDEX), 409);
        verifyNoInteractions(embeddings);
        var done = execute(plan, 200);
        assertThat(done.state()).as(done.toString()).isEqualTo("VERIFIED");
        assertThat(done.audit()).extracting(DoctorJournal.Event::event)
                .containsExactly("PROPOSED", "APPROVED", "SWITCHED", "VERIFIED");
        execute(plan, 409);
        verify(embeddings, times(1)).embedWithUsage(anyList(), anyString(), any());
        var followup = request(PATH, input, 200);
        assertThat(followup.report().decision().cause()).isEqualTo(Cause.NOT_REPRODUCED);
    }

    @Test void changedControlCompensatesAndPersistsFailure() throws Exception {
        saveChunk();
        changedControl.set(true);
        var plan = request(PATH, input, 200);
        var done = execute(plan, 200);
        assertThat(done.state()).isEqualTo("ROLLED_BACK");
        verify(index).rollback("kb-v1", "kb-v2");
        assertThat(journal.get(plan.traceId()).audit().get(3).event()).isEqualTo("ROLLED_BACK");
    }

    @Test void emptyFailedParseUsesRealParserAndPublishesAfterVerification() throws Exception {
        db.update("UPDATE file_upload SET parse_status='FAILED',merged_at=? WHERE id=?",
                java.time.LocalDateTime.now().minusHours(2), file.getId());
        var stream = new GetObjectResponse(new okhttp3.Headers.Builder().build(), "uploads", "us-east-1", "merged/key",
                new ByteArrayInputStream(BODY.getBytes(StandardCharsets.UTF_8)));
        when(storage.getMergedFileStream(file.getFileMd5())).thenReturn(stream);
        var plan = request(PATH, input, 200);
        assertThat(plan.report().decision().action()).as(plan.toString()).isEqualTo(Action.REPARSE);
        assertThat(vectors.countByFileMd5(file.getFileMd5())).isZero();
        var done = execute(plan, 200);
        assertThat(done.state()).as(done.toString()).isEqualTo("VERIFIED");
        assertThat(files.findById(file.getId()).orElseThrow().getParseStatus()).isEqualTo("COMPLETED");
        assertThat(vectors.findByFileMd5(file.getFileMd5())).singleElement()
                .satisfies(row -> assertThat(row.getTextContent()).contains("600"));
    }

    @Test void rejectionExpiryAndEvidenceDriftBlockWrites() throws Exception {
        saveChunk();
        var first = request(PATH, input, 200);
        var denied = request(PATH + "/" + first.traceId() + "/reject", Map.of(), 200);
        assertThat(denied.state()).isEqualTo("REJECTED");
        execute(first, 409);
        var second = request(PATH, input, 200);
        db.update("UPDATE kbdoctor_job SET created_ms=0 WHERE trace_id=?", second.traceId());
        execute(second, 409);
        var third = request(PATH, input, 200);
        when(replay.access(any(), anyLong())).thenReturn(new DoctorReplay.Access(false, false, "new"));
        assertThat(execute(third, 200).state()).isEqualTo("FAILED");
        verifyNoInteractions(embeddings);
    }

    @Test void concurrentApprovalsHaveOneWinnerAndSuccessfulKeysCannotBeReused() throws Exception {
        saveChunk();
        var job = request(PATH, input, 200);
        var gate = new java.util.concurrent.CyclicBarrier(6);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(6);
        try {
            List<java.util.concurrent.Future<Integer>> results = new ArrayList<>();
            for (int i=0; i<6; i++) {
                results.add(pool.submit(() -> {
                    gate.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    try {
                        journal.claim(job.traceId(), actor, job.version());
                        return 1;
                    } catch (org.springframework.web.server.ResponseStatusException e) {
                        assertThat(e.getStatusCode().value()).isEqualTo(409);
                        return 0;
                    }
                }));
            }
            int count = 0;
            for (var result : results) count += result.get(20, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(count).isOne();
            journal.finish(job.traceId(), actor, "VERIFIED", "test");
            var next = request(PATH, input, 200);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> journal.claim(next.traceId(), actor, job.version()))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
            assertThat(journal.get(next.traceId()).state()).isEqualTo("PROPOSED");
        } finally {
            pool.shutdownNow();
        }
    }
}
