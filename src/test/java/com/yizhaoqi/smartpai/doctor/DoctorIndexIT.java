package com.yizhaoqi.smartpai.doctor;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.yizhaoqi.smartpai.entity.EsDocument;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.yizhaoqi.smartpai.doctor.DoctorIndexTest.doc;
import static com.yizhaoqi.smartpai.doctor.DoctorIndexTest.file;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** mvn -Dtest=DoctorIndexIT test。仅使用 Docker 本地镜像和新建的临时容器，不接受外部 ES 地址。 */
class DoctorIndexIT {
    private static final String LIVE = "knowledge_base";
    private static final String OLD = "kb-v1";

    @Test
    void cloneVerifySwitchAndRefuseStaleRollback() throws Exception {
        withElasticsearch(this::exercise);
    }

    @FunctionalInterface
    interface Scenario {
        void run(ElasticsearchClient es) throws Exception;
    }

    static void withElasticsearch(Scenario scenario) throws Exception {
        String id = docker("run", "--rm", "--detach", "--pull=never", "--memory=1450m", "--cpus=1.5",
                "-p", "127.0.0.1::9200", "-e", "discovery.type=single-node", "-e", "xpack.security.enabled=false",
                "-e", "xpack.ml.enabled=false", "-e", "ES_JAVA_OPTS=-Xms512m -Xmx512m", "elasticsearch:8.10.4");
        assertThat(id).matches("[0-9a-f]{64}");
        try {
            int port = Integer.parseInt(docker("port", id, "9200").split(":")[1]);
            var host = new HttpHost("127.0.0.1", port, "http");
            try (var transport = new RestClientTransport(RestClient.builder(host).build(), new JacksonJsonpMapper())) {
                var es = new ElasticsearchClient(transport);
                awaitStartup(es);
                scenario.run(es);
            }
        } finally {
            docker("stop", "-t", "5", id);
        }
    }

    private void exercise(ElasticsearchClient es) throws Exception {
        var index = new DoctorIndex(es);
        es.indices().create(c -> c.index(OLD).aliases(LIVE, a -> a.isWriteIndex(true))
                .settings(s -> s.numberOfShards("2").numberOfReplicas("0"))
                .mappings(m -> m.properties("fileMd5", p -> p.keyword(k -> k))
                        .properties("userId", p -> p.keyword(k -> k))
                        .properties("vector", p -> p.denseVector(v -> v.dims(2).index(true).similarity("cosine")))));
        var file = file();
        put(es, doc("old", "1", 1, "旧条款"));
        put(es, doc("other", "2", 1, "同内容文件，另一位用户"));
        var unrelated = doc("same-owner", "1", 1, "同一用户，另一份文件");
        unrelated.setFileMd5("b".repeat(32));
        put(es, unrelated);
        var before = index.inspect(file);
        assertThat(before).isEqualTo(new DoctorIndex.Snapshot(OLD, true, 1, DoctorIndex.fingerprint(Map.of(1, "旧条款"))));
        file.setOrgTag("other");
        assertThat(index.inspect(file).switchable()).isFalse();
        file.setOrgTag("finance");

        // 候选索引中的 _id 冲突必须终止切换，原索引仍可写。
        assertThatThrownBy(() -> index.rebuild(file, List.of(doc("other", "1", 1, "冲突")), before, trace()))
                .hasMessageContaining("批量写入失败");
        assertThat(index.inspect(file)).isEqualTo(before);
        put(es, doc("old-duplicate", "1", 1, "旧条款"));
        var duplicate = index.inspect(file);
        assertThat(duplicate.fingerprint()).isEqualTo("INVALID_CHUNKS:" +
                DoctorIndex.fingerprint(Map.of(0, "1:\"旧条款\"", 1, "1:\"旧条款\"")));
        put(es, doc("old-duplicate", "1", 1, "新内容，重复块数量不变"));
        assertThat(index.inspect(file).fingerprint()).isNotEqualTo(duplicate.fingerprint());

        var docs = List.of(doc("new", "1", 1, "新条款"), doc("page2", "1", 2, "补充"));
        assertThatThrownBy(() -> index.rebuild(file, docs, before, trace())).hasMessageContaining("快照");
        assertThatThrownBy(() -> index.rebuild(file, docs, duplicate, trace())).hasMessageContaining("快照");
        assertThat(index.inspect(file).switchable()).isTrue();
        String first = index.rebuild(file, docs, index.inspect(file), trace());
        assertThat(index.inspect(file)).isEqualTo(new DoctorIndex.Snapshot(first, true, 2,
                DoctorIndex.fingerprint(Map.of(1, "新条款", 2, "补充"))));
        assertThat(body(es, "other")).isEqualTo("同内容文件，另一位用户");
        assertThat(body(es, "same-owner")).isEqualTo("同一用户，另一份文件");
        assertThatThrownBy(() -> index.rebuild(file, docs, before, trace())).hasMessageContaining("别名");

        index.rollback(OLD, first);
        assertThat(index.inspect(file).physical()).isEqualTo(OLD);
        assertThat(body(es, "old")).isEqualTo("旧条款");

        var missing = file();
        missing.setUserId("3");
        var empty = index.inspect(missing);
        assertThat(empty.chunks()).isZero();
        String restored = index.rebuild(missing, List.of(doc("reparse", "3", 1, "补回")), empty, trace());
        assertThat(body(es, "reparse")).isEqualTo("补回");
        index.rollback(OLD, restored);
        assertThat(index.inspect(missing).chunks()).isZero();
        String repairId = trace();
        assertThat(index.recoveryObservation(OLD, repairId)).isEqualTo("ORIGINAL_ACTIVE");
        String second = index.rebuild(file, docs, index.inspect(file), repairId);
        assertThat(index.recoveryObservation(OLD, repairId)).isEqualTo("CANDIDATE_AT_MARKER");
        put(es, doc("other", "2", 1, "切换后同 ID 更新，文档总数不变"));
        assertThatThrownBy(() -> index.rollback(OLD, second)).hasMessageContaining("新写入");
        assertThat(index.recoveryObservation(OLD, repairId)).isEqualTo("VERSIONS_CHANGED");
        assertThat(index.inspect(file).switchable()).isTrue();
        assertThat(body(es, "other")).isEqualTo("切换后同 ID 更新，文档总数不变");

        es.indices().putAlias(p -> p.index(second).name(LIVE).filter(q -> q.term(t -> t.field("userId").value("2"))));
        assertThat(index.inspect(file).switchable()).isFalse();
        assertThat(index.inspect(file).chunks()).isZero();
        es.indices().deleteAlias(d -> d.index(second).name(LIVE));
        es.indices().create(c -> c.index(LIVE));
        assertThat(index.inspect(file).switchable()).isFalse();
    }

    private static void put(ElasticsearchClient es, EsDocument doc) throws IOException {
        es.index(i -> i.index(LIVE).id(doc.getId()).document(doc).refresh(Refresh.True));
    }

    private static String body(ElasticsearchClient es, String id) throws IOException {
        return es.get(g -> g.index(LIVE).id(id), EsDocument.class).source().getTextContent();
    }

    private static String trace() {
        return UUID.randomUUID().toString();
    }

    private static void awaitStartup(ElasticsearchClient es) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < deadline) {
            try {
                if (es.ping().value()) return;
            } catch (IOException starting) {
                if (System.nanoTime() >= deadline) throw starting;
            }
            Thread.sleep(1_000);
        }
        throw new IllegalStateException("ES 启动超时");
    }

    static String docker(String... args) throws Exception {
        var command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("Docker 命令超时");
        }
        assertThat(process.exitValue()).isZero();
        return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
    }
}
