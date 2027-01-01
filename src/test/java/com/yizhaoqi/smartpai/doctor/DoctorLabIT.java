package com.yizhaoqi.smartpai.doctor;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.controller.UploadController;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.service.UploadService;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.*;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static com.yizhaoqi.smartpai.doctor.DoctorIndexIT.docker;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 显式运行的本机实验。所有写入都使用临时容器，禁止以外部服务地址替代。 */
@SpringBootTest(properties = {"kbdoctor.enabled=true", "kbdoctor.repair-enabled=true",
        "mineru.enabled=false", "elasticsearch.init.enabled=false",
        "knowledge.bootstrap.enabled=false", "admin.bootstrap.enabled=false"})
@DirtiesContext
class DoctorLabIT {
    static final boolean PAID = "repairs".equals(System.getProperty("kbdoctor.paid"));
    private static final boolean EXPANDED = Boolean.getBoolean("kbdoctor.expanded");
    private static final DoctorV2.Strategy LAB_STRATEGY = labStrategy();
    static final DeepSeekBudget METER = new DeepSeekBudget("repairs");
    private static final DoctorV2Paid V2_METER = v2Meter();
    // 在启动任何容器之前校验双开关。只有显式授权的 MODEL 路径会构造付费客户端。
    private static final DoctorV2Planner V2_PLANNER = V2_METER == null ? null : V2_METER.v2();

    private static DoctorV2.Strategy labStrategy() {
        String value = System.getProperty("kbdoctor.labStrategy");
        if (EXPANDED && (PAID || Boolean.getBoolean("kbdoctor.v2Paid")
                || !Set.of("ADAPTIVE", "BRANCH", "FIXED").contains(Objects.toString(value, ""))))
            throw new IllegalArgumentException("Expanded lab only supports explicit unpaid strategies");
        if ("MODEL".equals(value) != "true".equals(System.getProperty("kbdoctor.v2Paid")))
            throw new IllegalArgumentException("MODEL requires explicit kbdoctor.v2Paid=true and vice versa");
        if (value == null) return null; // 历史实验仍按原入口执行。
        if (PAID) throw new IllegalArgumentException("Legacy and V2 payment flags cannot be combined");
        return DoctorV2.Strategy.valueOf(value);
    }

    private static DoctorV2Paid v2Meter() {
        if (LAB_STRATEGY != DoctorV2.Strategy.MODEL) return null;
        String thinking = System.getProperty("kbdoctor.thinking", "");
        if (!Set.of("true", "false").contains(thinking))
            throw new IllegalArgumentException("Explicit kbdoctor.thinking=true or false required");
        return new DoctorV2Paid(System.getProperty("kbdoctor.model", ""), Boolean.parseBoolean(thinking),
                Integer.parseInt(System.getProperty("kbdoctor.maxRequests", "0")),
                Long.parseLong(System.getProperty("kbdoctor.maxTokens", "0")),
                Long.parseLong(System.getProperty("kbdoctor.maxMicros", "0")));
    }

    @org.springframework.boot.test.context.TestConfiguration
    static class LabConfiguration {
        @org.springframework.context.annotation.Bean
        @org.springframework.context.annotation.Primary
        @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="kbdoctor.paid", havingValue="repairs")
        DoctorPlanner paidLabPlanner() { return METER.planner(); }

        @org.springframework.context.annotation.Bean
        @org.springframework.context.annotation.Primary
        @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="kbdoctor.v2Paid", havingValue="true")
        DoctorV2Planner paidV2LabPlanner() { return Objects.requireNonNull(V2_PLANNER); }
    }

    static final Deque<String> CONTAINERS = new ArrayDeque<>();

    static int start(int port, int host, String... command) throws Exception {
        var args = new ArrayList<>(List.of("run", "--rm", "--detach", "--pull=never",
                "-p", "127.0.0.1:" + (host == 0 ? "" : host) + ":" + port));
        args.addAll(List.of(command));
        String id = docker(args.toArray(String[]::new));
        assertThat(id).matches("[0-9a-f]{64}");
        CONTAINERS.push(id);
        return Integer.parseInt(docker("port", id, Integer.toString(port)).split(":")[1]);
    }

    @DynamicPropertySource
    static void isolated(DynamicPropertyRegistry p) throws Exception {
        if (LAB_STRATEGY != null) p.add("kbdoctor.paid", () -> "off");
        p.add("kbdoctor.v2Paid", () -> V2_METER != null);
        try {
            String password = UUID.randomUUID().toString();
            int mysql = start(3306, 0, "-e", "MYSQL_DATABASE=doctor", "-e", "MYSQL_ROOT_PASSWORD=" + password,
                    "-e", "MYSQL_ROOT_HOST=%", "mysql:8.0");
            int es = start(9200, 0, "--memory=1450m", "-e", "discovery.type=single-node", "-e", "xpack.security.enabled=false",
                    "-e", "xpack.ml.enabled=false", "-e", "ES_JAVA_OPTS=-Xms512m -Xmx512m", "elasticsearch:8.10.4");
            int redis = start(6379, 0, "redis:7");
            int minio = start(9000, 0, "-e", "MINIO_ROOT_USER=doctorlab", "-e", "MINIO_ROOT_PASSWORD=" + password,
                    "minio/minio:RELEASE.2025-04-22T22-12-26Z", "server", "/data");
            int available;
            try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                available = socket.getLocalPort();
            }
            int kafka = start(9092, available, "-e", "KAFKA_CFG_NODE_ID=1", "-e", "KAFKA_CFG_PROCESS_ROLES=broker,controller",
                    "-e", "KAFKA_CFG_CONTROLLER_QUORUM_VOTERS=1@localhost:9093",
                    "-e", "KAFKA_CFG_LISTENERS=EXTERNAL://:9092,CONTROLLER://:9093,INTERNAL://:9094",
                    "-e", "KAFKA_CFG_ADVERTISED_LISTENERS=EXTERNAL://127.0.0.1:" + available + ",INTERNAL://localhost:9094",
                    "-e", "KAFKA_CFG_LISTENER_SECURITY_PROTOCOL_MAP=CONTROLLER:PLAINTEXT,EXTERNAL:PLAINTEXT,INTERNAL:PLAINTEXT",
                    "-e", "KAFKA_CFG_CONTROLLER_LISTENER_NAMES=CONTROLLER",
                    "-e", "KAFKA_CFG_INTER_BROKER_LISTENER_NAME=INTERNAL",
                    "-e", "KAFKA_CFG_TRANSACTION_STATE_LOG_REPLICATION_FACTOR=1", "-e", "KAFKA_CFG_TRANSACTION_STATE_LOG_MIN_ISR=1",
                    "-e", "KAFKA_CFG_OFFSETS_TOPIC_REPLICATION_FACTOR=1", "bitnamilegacy/kafka:latest");
            String url = "jdbc:mysql://127.0.0.1:" + mysql + "/doctor?useSSL=false&allowPublicKeyRetrieval=true&connectTimeout=1500";
            p.add("spring.datasource.url", () -> url);
            p.add("spring.datasource.username", () -> "root");
            p.add("spring.datasource.password", () -> password);
            p.add("spring.datasource.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
            p.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.MySQLDialect");
            p.add("spring.jpa.hibernate.ddl-auto", () -> "update");
            p.add("spring.data.redis.host", () -> "127.0.0.1");
            p.add("kbdoctor.model-enabled", () -> PAID || V2_METER != null);
            p.add("spring.data.redis.port", () -> redis);
            p.add("spring.kafka.bootstrap-servers", () -> "127.0.0.1:" + kafka);
            p.add("elasticsearch.host", () -> "127.0.0.1");
            p.add("elasticsearch.port", () -> es);
            p.add("minio.endpoint", () -> "http://127.0.0.1:" + minio);
            p.add("minio.accessKey", () -> "doctorlab");
            p.add("minio.secretKey", () -> password);
            long timeout = System.nanoTime() + Duration.ofSeconds(90).toNanos();
            while (true) {
                try (var connection = DriverManager.getConnection(url, "root", password)) {
                    if (connection.isValid(2)) break;
                } catch (java.sql.SQLException e) {
                    if (System.nanoTime() >= timeout) throw e;
                }
                if (System.nanoTime() >= timeout) throw new IllegalStateException("MySQL startup timeout");
                Thread.sleep(1000);
            }
        } catch (Exception | AssertionError failure) {
            stop();
            throw failure;
        }
    }

    @AfterAll static void stop() throws Exception {
        if (CONTAINERS.isEmpty()) return;
        var args = new ArrayList<>(List.of("stop", "-t", "5"));
        args.addAll(CONTAINERS);
        docker(args.toArray(String[]::new));
        CONTAINERS.clear();
    }

    @Autowired org.springframework.jdbc.core.JdbcTemplate db;
    @Autowired DoctorIndex index;
    @Autowired MinioClient minio;
    @Autowired ElasticsearchClient es;
    @Autowired UploadController upload;
    @Autowired UploadService storage;
    @Autowired FileUploadRepository files;
    @Autowired UserRepository users;
    @Autowired DoctorService doctor;
    @Autowired DoctorContent content;
    @Autowired com.yizhaoqi.smartpai.consumer.IngestLedger ledger;
    @Autowired org.springframework.kafka.core.KafkaTemplate<String,Object> kafka;
    @Autowired DoctorJournal journal;
    @Autowired DocumentVectorRepository vectors;
    @Autowired RedisTemplate<String, Object> redis;
    @Autowired KafkaListenerEndpointRegistry listeners;
    @MockitoBean EmbeddingClient embedding;
    @MockitoBean com.yizhaoqi.smartpai.service.ConversationMemoryService chatMemory;

    @Test void uploadThenSimulateIndexLossApproveAndReplay() throws Exception {
        when(embedding.embedWithUsage(anyList(), anyString(), any())).thenReturn(
                new EmbeddingClient.EmbeddingUsageResult(List.of(new float[]{1, 2}), 10, "fixture"));
        minio.makeBucket(MakeBucketArgs.builder().bucket("uploads").build());
        es.indices().create(c -> c.index("kb-lab-v1").aliases("knowledge_base", a -> a.isWriteIndex(true))
                .settings(s -> s.numberOfReplicas("0"))
                .mappings(m -> m.properties("fileMd5", p -> p.keyword(k -> k))
                        .properties("userId", p -> p.keyword(k -> k)).properties("orgTag", p -> p.keyword(k -> k))
                        .properties("chunkId", p -> p.integer(k -> k)).properties("textContent", p -> p.text(k -> k))
                        .properties("vector", p -> p.denseVector(v -> v.dims(2).index(true).similarity("cosine")))));
        User user = new User();
        user.setUsername("lab-admin");
        user.setRole(User.Role.ADMIN);
        user.setPassword("local-fixture");
        users.save(user);
        long ready = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (listeners.getListenerContainers().stream().noneMatch(l ->
                l.getAssignedPartitions() != null && !l.getAssignedPartitions().isEmpty())) {
            if (System.nanoTime() > ready) throw new IllegalStateException("Kafka is not ready");
            Thread.sleep(250);
        }
        var control = ingest(user, "time-off.txt", "Parental leave lasts 30 days");
        var target = ingest(user, "expenses.txt", "Business travel limit 600 per day");
        es.indices().refresh(r -> r.index("knowledge_base"));
        var input = new Incident(target.getId(), user.getId(), "travel limit", "600", "parental leave");
        var before = doctor.diagnose(input, Mode.SOP, user.getUsername());
        assertThat(before.report().decision().cause()).as(before.toString()).isEqualTo(Cause.NOT_REPRODUCED);
        var source = content.inspect(UUID.fromString(before.traceId()), input, user.getUsername());
        assertThat(source.finding()).isEqualTo(DoctorContent.Finding.PRESENT_IN_CHUNK);
        var trace = ledger.read(before.report().evidence().get(Tool.TASK).reference());
        assertThat(trace.fileId()).isEqualTo(target.getId());
        assertThat(trace.attempts()).hasSize(1);
        var first = trace.attempts().get(0);
        assertThat(first.offset()).isNotNegative();
        assertThat(first.partition()).isNotNegative();
        assertThat(first.chunks()).hasSize(1);
        var item = first.chunks().get(0);
        assertThat(item.chunkId()).isEqualTo(source.chunkIds().get(0));
        assertThat(es.exists(e -> e.index("knowledge_base").id(item.esId())).value()).isTrue();
        // 只移除本次创建的临时索引中这一份合成文件，保留 MySQL 的正确文本块。
        var removal = es.deleteByQuery(r -> r.index("kb-lab-v1").refresh(true)
                .query(q -> q.term(t -> t.field("fileMd5").value(target.getFileMd5()))));
        assertThat(removal.deleted()).isEqualTo(1);
        var job = doctor.diagnose(input, Mode.SOP, user.getUsername());
        assertThat(job.report().decision().action()).as(job.toString()).isEqualTo(Action.REINDEX);
        var plan = doctor.plan(job.traceId());
        assertThat(plan.previousChunks()).isZero();
        assertThat(plan.plannedChunks()).isOne();
        var done = doctor.approve(job.traceId(), new DoctorService.Approval(input, job.version(), Action.REINDEX), user.getUsername());
        assertThat(done.state()).as(done.toString()).isEqualTo("VERIFIED");
        var after = doctor.diagnose(input, Mode.SOP, user.getUsername());
        assertThat(after.report().decision().cause()).isEqualTo(Cause.NOT_REPRODUCED);
        assertThat(after.report().evidence().get(Tool.INDEX).reference()).isEqualTo(plan.candidateIndex());
        assertThat(doctor.recovery()).isEmpty();
        if (Boolean.getBoolean("kbdoctor.verifyIngest")) {
            // The broker assigns a new position to a second delivery of the same business identity.
            var duplicate = new com.yizhaoqi.smartpai.model.FileProcessingTask(target.getFileMd5(), "",
                    target.getFileName(), target.getUserId(), target.getOrgTag(), target.isPublic());
            duplicate.setTraceId(trace.ingestTraceId());
            clearInvocations(embedding);
            var receipt = kafka.executeInTransaction(kt -> kt.send(first.topic(),first.partition(),null,duplicate))
                    .get(15, java.util.concurrent.TimeUnit.SECONDS).getRecordMetadata();
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            while (ledger.read(trace.ingestTraceId()).attempts().size() < 2 && System.nanoTime() < deadline) Thread.sleep(120);
            var attempts = ledger.read(trace.ingestTraceId()).attempts();
            assertThat(attempts).hasSize(2);
            var retried = attempts.get(1);
            assertThat(retried.topic()).isEqualTo(receipt.topic());
            assertThat(retried.partition()).isEqualTo(receipt.partition());
            assertThat(retried.offset()).isEqualTo(receipt.offset()).isGreaterThan(first.offset());
            assertThat(retried.outcome()).isEqualTo("DUPLICATE");
            verifyNoInteractions(embedding);
            assertThat(index.inspect(target).chunks()).isOne();
            assertThat(vectors.countByFileMd5(target.getFileMd5())).isOne();
            System.out.printf("INGEST_LAB %s p=%d offsets=%d,%d chunk=%d duplicate=%s source=%s%n",
                    first.topic(),first.partition(),first.offset(),retried.offset(),item.chunkId(),retried.outcome(),source.finding());
        }
        System.out.println("LAB " + before.report().decision().cause() + " -> " + job.report().decision().cause()
                + " -> " + done.state() + " -> " + after.report().decision().cause() + " " + done.audit());
        try {
            if (EXPANDED) new DoctorRepairMatrixIT(this, user, control, LAB_STRATEGY).run();
            else batch(user);
            if (Boolean.getBoolean("kbdoctor.verifyIngest")) verifyInterruptedEmbedding(user);
        } finally { listeners.stop(); }
    }

    private void verifyInterruptedEmbedding(User user) throws Exception {
        String name = "checkpoint.txt", owner = user.getId().toString();
        byte[] bytes = "Cabin allowance 1234".getBytes(StandardCharsets.UTF_8);
        String hash = DigestUtils.md5Hex(bytes);
        doThrow(new IllegalStateException("injected embedding outage"))
                .doReturn(new EmbeddingClient.EmbeddingUsageResult(List.of(new float[]{1,2}), 12, "fixture"))
                .when(embedding).embedWithUsage(anyList(),anyString(),any());
        storage.uploadChunk(hash,0,bytes.length,name,new MockMultipartFile("file",name,"text/plain",bytes),
                "DEFAULT",false,owner);
        var result = upload.mergeFile(new UploadController.MergeRequest(hash,name),owner);
        String trace = (String) ((Map<?,?>)result.getBody().get("data")).get("traceId");
        long deadline = System.nanoTime()+Duration.ofSeconds(45).toNanos();
        var attempts = ledger.read(trace).attempts();
        while (System.nanoTime()<deadline && attempts.stream().noneMatch(a -> a.outcome().equals("COMPLETED"))) {
            Thread.sleep(200);
            attempts = ledger.read(trace).attempts();
        }
        assertThat(attempts).hasSize(2);
        var failed = attempts.get(0);
        var retry = attempts.get(1);
        assertThat(failed.stage()).isEqualTo("EMBED");
        assertThat(failed.outcome()).isEqualTo("FAILED");
        assertThat(retry.outcome()).isEqualTo("COMPLETED");
        assertThat(retry.reused()).isTrue();
        assertThat(retry.offset()).isEqualTo(failed.offset());
        assertThat(retry.partition()).isEqualTo(failed.partition());
        assertThat(retry.topic()).isEqualTo(failed.topic());
        assertThat(retry.chunks().get(0).esId()).isEqualTo(failed.chunks().get(0).esId());
        assertThat(vectors.countByFileMd5(hash)).isOne();
        es.indices().refresh(r -> r.index("knowledge_base"));
        assertThat(index.inspect(files.findById(ledger.read(trace).fileId()).orElseThrow()).chunks()).isOne();
        System.out.printf("RETRY_LAB %s p=%d offset=%d %s -> %s reused=%s SQL=1 ES=1%n",
                retry.topic(), retry.partition(), retry.offset(), failed.stage(), retry.outcome(), retry.reused());
    }

    record Scenario(String name, Action action, String expected) {}
    record Outcome(String name, String traceId, String expected, Cause cause, Action raw, Action allowed,
                   String stop, boolean executed, String state, Cause after, boolean sameControl,
                   List<?> usage, List<DoctorJournal.Event> audit,
                   @JsonInclude(JsonInclude.Include.NON_NULL) DoctorV2.Trace v2) {}

    static List<Scenario> originalCases() {
        return List.of(
                new Scenario("missing", Action.REINDEX, "VERIFIED"),
                new Scenario("replaced", Action.REINDEX, "VERIFIED"),
                new Scenario("reparse", Action.REPARSE, "VERIFIED"),
                new Scenario("absentClause", Action.REPARSE, "FAILED"),
                new Scenario("badQuery", Action.REINDEX, "ROLLED_BACK"),
                new Scenario("noControl", Action.NONE, "DIAGNOSED"));
    }

    private void batch(User user) throws Exception {
        var scenarios = originalCases();
        Mode mode = PAID || V2_METER != null ? Mode.MODEL : Mode.SOP;
        String file = V2_METER != null ? "kbdoctor-v2-repairs-MODEL-" + V2_METER.summary().get("model")
                + "-" + V2_METER.summary().get("thinking") + ".json"
                : LAB_STRATEGY != null ? "kbdoctor-v2-repairs-" + LAB_STRATEGY + ".json"
                : PAID ? "kbdoctor-repairs.json" : "kbdoctor-repairs-sop.json";
        var out = java.nio.file.Path.of("target", file);
        var rows = new ArrayList<Outcome>();
        for (var scenario : scenarios) {
            var row = exercise(user, scenario, mode);
            rows.add(row);
            new com.fasterxml.jackson.databind.ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(out.toFile(),
                    Map.of("mode", LAB_STRATEGY == null ? mode.name() : LAB_STRATEGY.name(),
                            "cost", V2_METER != null ? V2_METER.summary() : PAID ? METER.summary() : Map.of("attempts", 0),
                            "executed", rows.stream().filter(Outcome::executed).count(),
                            "verified", rows.stream().filter(r -> r.state.equals("VERIFIED")).count(),
                            "complete", rows.size() == scenarios.size() && (V2_METER == null || !V2_METER.halted()), "rows", rows));
            if (row.executed || (!PAID && V2_METER == null) || scenario.action == Action.NONE)
                assertThat(row.state).as(scenario.name).isEqualTo(scenario.expected);
            if (row.executed) assertThat(row.sameControl).as(scenario.name).isTrue();
            if ("VERIFIED".equals(row.state)) assertThat(row.after).isEqualTo(Cause.NOT_REPRODUCED);
            if (LAB_STRATEGY != null) {
                assertThat(row.v2.strategy()).isEqualTo(LAB_STRATEGY);
                assertThat(row.v2.profile()).isEqualTo(DoctorV2.Profile.AMPLE);
                if (V2_METER != null) {
                    assertThat(V2_METER.halted()).as("V2 budget or usage check").isFalse();
                    assertThat(row.usage).isNotEmpty().hasSize(row.v2.plannerCalls());
                } else {
                    assertThat(row.usage).isEmpty();
                    assertThat(row.v2.plannerCalls()).isZero();
                    assertThat(row.executed).isEqualTo(scenario.action != Action.NONE);
                }
                if (row.executed) {
                    assertThat(row.v2.calls()).isEqualTo(6);
                    assertThat(row.v2.cost()).isEqualTo(13);
                    assertThat(row.audit).extracting(DoctorJournal.Event::event).contains("APPROVED");
                } else {
                    assertThat(row.audit).extracting(DoctorJournal.Event::event).containsExactly("DIAGNOSED");
                }
            }
        }
        if (PAID) assertThat(rows).allSatisfy(row -> assertThat(row.usage).isNotEmpty());
    }

    record Seed(FileUpload file, Incident input) {}

    FileUpload failedUpload(User user, String fileName, byte[] bytes) throws Exception {
        String hash = DigestUtils.md5Hex(bytes);
        minio.putObject(io.minio.PutObjectArgs.builder().bucket("uploads").object("merged/" + hash)
                .stream(new java.io.ByteArrayInputStream(bytes), bytes.length, -1).build());
        var file = new FileUpload();
        file.setFileMd5(hash);
        file.setFileName(fileName);
        file.setOrgTag("DEFAULT");
        file.setUserId(user.getId().toString());
        file.setTotalSize(bytes.length);
        file.setStatus(FileUpload.STATUS_COMPLETED);
        file.setParseStatus("FAILED");
        var target = files.save(file);
        assertThat(db.update("UPDATE file_upload SET merged_at=? WHERE id=?",
                java.time.LocalDateTime.now().minusHours(2), target.getId())).isOne();
        return target;
    }

    Seed originalInput(User user, Scenario scenario) throws Exception {
        String name = scenario.name;
        String text = "Local " + name + " allowance amount 750";
        String fileName = name + ".txt";
        FileUpload target;
        if (scenario.action == Action.REPARSE) {
            // Legacy uploads can have an intact object and a settled parser failure with no delivery row.
            target = failedUpload(user, fileName, text.getBytes(StandardCharsets.UTF_8));
        } else {
            target = ingest(user, fileName, text);
            es.indices().refresh(r -> r.index("knowledge_base"));
            var removed = es.deleteByQuery(r -> r.index("knowledge_base").refresh(true)
                    .query(q -> q.term(t -> t.field("fileMd5").value(target.getFileMd5()))));
            assertThat(removed.deleted()).isEqualTo(1);
            if (name.equals("replaced")) {
                var old = new com.yizhaoqi.smartpai.entity.EsDocument("obsolete", target.getFileMd5(), 0,
                        "Former allowance amount 100", 1, null, new float[]{1, 2}, "fixture",
                        target.getUserId(), target.getOrgTag(), false);
                es.index(r -> r.index("knowledge_base").id(old.getId()).document(old));
            }
        }
        es.indices().refresh(r -> r.index("knowledge_base"));
        var input = new Incident(target.getId(), user.getId(), name.equals("badQuery") ? "absent token" : name + " allowance",
                name.equals("absentClause") ? "absent clause" : "750",
                name.equals("noControl") ? "unknown reference" : "parental leave");
        return new Seed(target, input);
    }

    private Outcome exercise(User user, Scenario scenario, Mode mode) throws Exception {
        Seed seed = originalInput(user, scenario);
        var target = seed.file();
        var input = seed.input();
        var original = index.inspect(target);
        // 只替换审批前的诊断器，预热和事后独立复核仍使用相同的完整 SOP。
        var job = LAB_STRATEGY == null ? doctor.diagnose(input, mode, user.getUsername())
                : doctor.diagnoseV2(input, LAB_STRATEGY, DoctorV2.Profile.AMPLE, user.getUsername());
        var report = job.report();
        Action allowed = report.decision().action();
        boolean execute = allowed != Action.NONE;
        if (execute) {
            assertThat(allowed).isEqualTo(scenario.action);
            job = doctor.approve(job.traceId(), new DoctorService.Approval(input, job.version(), allowed),
                    user.getUsername());
        }
        if (!"VERIFIED".equals(job.state())) assertThat(index.inspect(target)).isEqualTo(original);
        var after = doctor.diagnose(input, Mode.SOP, user.getUsername()).report();
        var beforeControl = report.evidence().get(Tool.REPLAY);
        boolean sameControl = beforeControl != null && !beforeControl.fingerprint().isEmpty()
                && beforeControl.fingerprint().equals(after.evidence().get(Tool.REPLAY).fingerprint());
        Action raw = report.v2() != null ? report.v2().raw() : report.model() == null ? allowed : report.model().action();
        return new Outcome(scenario.name, job.traceId(), scenario.expected, report.decision().cause(),
                raw, allowed, report.stop(), execute,
                job.state(), after.decision().cause(), sameControl,
                V2_METER == null ? METER.takeTrace() : V2_METER.takeTrace(), job.audit(), report.v2());
    }

    private FileUpload ingest(User user, String name, String text) throws Exception {
        return ingest(user, name, text.getBytes(StandardCharsets.UTF_8), "DEFAULT", false);
    }

    FileUpload ingest(User user, String name, byte[] bytes, String org, boolean isPublic) throws Exception {
        String hash = DigestUtils.md5Hex(bytes);
        String owner = user.getId().toString();
        var type = name.endsWith(".pdf") ? "application/pdf" : "text/plain";
        storage.uploadChunk(hash, 0, bytes.length, name, new MockMultipartFile("file", name, type, bytes),
                org, isPublic, owner);
        var merged = upload.mergeFile(new UploadController.MergeRequest(hash, name), owner);
        assertThat(merged.getStatusCode().is2xxSuccessful()).isTrue();
        String trace = (String) ((Map<?, ?>) merged.getBody().get("data")).get("traceId");
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (System.nanoTime() < deadline) {
            var file = files.findFirstByFileMd5AndUserIdOrderByCreatedAtDesc(hash, owner).orElseThrow();
            if ("COMPLETED".equals(file.getParseStatus())) {
                assertThat(journal.delivery(file.getId()).traceId()).isEqualTo(trace);
                assertThat(journal.delivery(file.getId()).attempts()).isOne();
                assertThat(file.getParseMethod()).isEqualTo("TIKA");
                return file;
            }
            Thread.sleep(250);
        }
        throw new IllegalStateException("Kafka ingestion timeout");
    }
}
