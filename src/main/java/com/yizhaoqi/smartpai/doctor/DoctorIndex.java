package com.yizhaoqi.smartpai.doctor;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.Level;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.bulk.BulkOperation;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import co.elastic.clients.elasticsearch.indices.Alias;
import co.elastic.clients.elasticsearch.indices.IndexState;
import co.elastic.clients.elasticsearch.indices.add_block.IndicesBlockOptions;
import co.elastic.clients.json.JsonData;
import com.fasterxml.jackson.databind.JsonNode;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.model.FileUpload;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/** 只操作现有的单一普通别名。由调用方串行化所有修复，并记录审批和切换结果。 */
@Service
@ConditionalOnProperty(name = "kbdoctor.enabled", havingValue = "true")
public class DoctorIndex {
    private static final String LIVE = "knowledge_base";
    private static final String PREFIX = "kbdoctor-";
    private static final String MARKER = "kbdoctor_rollback";
    private static final int MAX_CHUNKS = 2_000;
    private final ElasticsearchClient es;

    public DoctorIndex(ElasticsearchClient es) {
        this.es = es;
    }

    public record Snapshot(String physical, boolean switchable, int chunks, String fingerprint) {}

    public Snapshot inspect(FileUpload file) throws IOException {
        var indices = es.indices().get(g -> g.index(LIVE)).result();
        if (indices.size() != 1) return read(LIVE, file, "", false);
        var index = indices.entrySet().iterator().next();
        // 查询仍走别名，避免绕开过滤条件或路由。
        return read(LIVE, file, index.getKey(), eligible(index.getKey(), index.getValue()));
    }

    private static boolean plain(IndexState state) {
        Alias alias = state.aliases().get(LIVE);
        if (state.mappings() == null || state.settings().index() == null) return false;
        var fields = state.mappings().properties();
        var settings = state.settings().index();
        return state.aliases().size() == 1 && alias != null && alias.filter() == null
                && alias.routing() == null && alias.searchRouting() == null && alias.indexRouting() == null
                && !Boolean.TRUE.equals(alias.isHidden()) && !Boolean.FALSE.equals(alias.isWriteIndex())
                && settings.lifecycle() == null && settings.defaultPipeline() == null && settings.finalPipeline() == null
                && fields.containsKey("fileMd5") && fields.get("fileMd5").isKeyword()
                && fields.containsKey("userId") && fields.get("userId").isKeyword();
    }

    private static boolean eligible(String name, IndexState state) {
        if (!name.matches("[a-z0-9][a-z0-9._-]*") || !plain(state) || blocked(state)) return false;
        var blocks = state.settings().index().blocks();
        return blocks == null || (!Boolean.TRUE.equals(blocks.readOnly()) && !Boolean.TRUE.equals(blocks.readOnlyAllowDelete()));
    }

    private static boolean blocked(IndexState state) {
        var blocks = state.settings().index().blocks();
        return blocks != null && Boolean.TRUE.equals(blocks.write());
    }

    private static Query scope(FileUpload file) {
        return Query.of(q -> q.bool(b -> b
                .filter(f -> f.term(t -> t.field("fileMd5").value(file.getFileMd5())))
                .filter(f -> f.term(t -> t.field("userId").value(file.getUserId())))));
    }

    private Snapshot read(String index, FileUpload file, String physical, boolean switchable) throws IOException {
        var result = es.search(s -> s.index(index).query(scope(file)).size(MAX_CHUNKS).timeout("5s")
                .trackTotalHits(t -> t.enabled(true)).allowPartialSearchResults(false)
                .source(f -> f.filter(a -> a.includes("chunkId", "textContent", "orgTag", "public", "isPublic"))),
                JsonNode.class);
        check(!result.timedOut() && !Boolean.TRUE.equals(result.terminatedEarly())
                && result.shards().failed().intValue() == 0 && result.shards().total().intValue() > 0
                && result.shards().successful().intValue() == result.shards().total().intValue()
                && result.hits().total() != null && result.hits().total().relation() == TotalHitsRelation.Eq,
                "索引查询不完整");
        int count = Math.toIntExact(result.hits().total().value());
        if (count > MAX_CHUNKS) return new Snapshot(physical, false, count, "TOO_LARGE");
        check(count == result.hits().hits().size(), "分块结果不完整");
        Map<Integer, String> chunks = new HashMap<>();
        boolean malformed = false;
        for (var hit : result.hits().hits()) {
            JsonNode doc = Objects.requireNonNull(hit.source());
            // Lombok 的 isPublic() 默认序列化为 public，旧 mapping 另有 isPublic。
            JsonNode visible = doc.has("public") ? doc.get("public") : doc.path("isPublic");
            if (!visible.isBoolean() || visible.booleanValue() != file.isPublic()
                    || (doc.has("isPublic") && !visible.equals(doc.get("isPublic")))
                    || !Objects.equals(doc.path("orgTag").asText(null), file.getOrgTag())) {
                return new Snapshot(physical, false, count, "ACL_MISMATCH");
            }
            JsonNode id = doc.path("chunkId");
            String text = doc.path("textContent").textValue();
            if (!id.isInt() || text == null || chunks.put(id.intValue(), text) != null) malformed = true;
        }
        if (malformed) {
            // 重复块也须绑定到审批快照。按 JSON 编码排序并保留每一次出现，避免 Map 覆盖同 ID 的旧正文。
            var ordered = result.hits().hits().stream()
                    .map(h -> h.source().path("chunkId") + ":" + h.source().path("textContent"))
                    .sorted().toList();
            Map<Integer, String> raw = new HashMap<>();
            for (int i = 0; i < ordered.size(); i++) raw.put(i, ordered.get(i));
            return new Snapshot(physical, switchable, count, "INVALID_CHUNKS:" + fingerprint(raw));
        }
        return new Snapshot(physical, switchable, count, fingerprint(chunks));
    }

    /** 使用长度前缀区分正文内的任意分隔符，忽略数据库和 ES 的返回顺序。 */
    public static String fingerprint(Map<Integer, String> chunks) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            new TreeMap<>(chunks).forEach((id, text) -> {
                byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(8).putInt(id).putInt(bytes.length).array());
                digest.update(bytes);
            });
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String candidateName(String traceId) { return PREFIX + UUID.fromString(traceId); }

    /** Advisory only. The live writer is never frozen here, so no observation authorizes a rollback. */
    public String recoveryObservation(String previous, String traceId) throws IOException {
        String candidate = candidateName(traceId);
        var targets = es.indices().get(g -> g.index(LIVE)).result();
        if (targets.size() != 1) return "ALIAS_AMBIGUOUS";
        var entry = targets.entrySet().iterator().next();
        if (!plain(entry.getValue())) return "ALIAS_CHANGED";
        if (previous.equals(entry.getKey())) return blocked(entry.getValue()) ? "ORIGINAL_BLOCKED" : "ORIGINAL_ACTIVE";
        if (!candidate.equals(entry.getKey())) return "UNEXPECTED_TARGET";
        if (blocked(entry.getValue())) return "CANDIDATE_BLOCKED";
        JsonData marker = entry.getValue().mappings().meta().get(MARKER);
        if (marker == null || !previous.matches("[a-z0-9][a-z0-9._-]*")) return "BACKUP_UNVERIFIED";
        var backup = es.indices().get(g -> g.index(previous)).result().get(previous);
        if (backup == null || !backup.aliases().isEmpty() || !blocked(backup)) return "BACKUP_UNVERIFIED";
        return marker.to(String.class).equals(previous + "|" + version(previous) + "|" + version(candidate))
                ? "CANDIDATE_AT_MARKER" : "VERSIONS_CHANGED";
    }

    public String rebuild(FileUpload file, List<EsDocument> docs, Snapshot expected, String traceId)
            throws IOException {
        String candidate = candidateName(traceId);
        String expectedHash = validate(file, docs);
        String expectedPhysical = expected.physical();
        check(expected.switchable(), "不可切换或权限已变化");
        IndexState source = active(expectedPhysical);
        try {
            freeze(expectedPhysical);
            refresh(expectedPhysical);
            check(expected.equals(read(expectedPhysical, file, expectedPhysical, true)), "冻结后文档与审批快照不符");
            long original = count(expectedPhysical);
            String baseline = version(expectedPhysical);

            // 克隆保留其他用户同内容文件、原映射和分析器。只在候选索引中删除目标分块。
            var clone = es.indices().clone(c -> c.index(expectedPhysical).target(candidate)
                    .settings("index.blocks.write", JsonData.of(false))
                    .settings("index.number_of_replicas", JsonData.of(source.settings().index().numberOfReplicas()))
                    .waitForActiveShards(w -> w.count(1)));
            check(clone.acknowledged() && clone.shardsAcknowledged() && count(candidate) == original,
                    "索引克隆不完整");
            replace(candidate, file, docs, expected.chunks());
            Snapshot after = read(candidate, file, candidate, true);
            check(after.switchable() && after.chunks() == docs.size() && expectedHash.equals(after.fingerprint())
                    && count(candidate) == original - expected.chunks() + docs.size(), "候选索引校验失败");

            var meta = new HashMap<>(source.mappings().meta());
            meta.put(MARKER, JsonData.of(expectedPhysical + "|" + baseline + "|" + version(candidate)));
            check(es.indices().putMapping(p -> p.index(candidate).meta(meta)).acknowledged(), "写入回滚标记失败");
            check(baseline.equals(version(expectedPhysical)), "重建期间源索引发生变化");
            swap(expectedPhysical, candidate);
            return candidate;
        } catch (IOException | RuntimeException ex) {
            recoverWriter(expectedPhysical, candidate, ex);
            throw ex;
        }
    }

    static String validate(FileUpload file, List<EsDocument> docs) {
        check(!docs.isEmpty() && docs.size() <= MAX_CHUNKS, "分块数量超出范围");
        var ids = new HashSet<String>();
        Map<Integer, String> chunks = new HashMap<>();
        for (EsDocument doc : docs) {
            check(file.getFileMd5().equals(doc.getFileMd5()) && file.getUserId().equals(doc.getUserId())
                    && Objects.equals(file.getOrgTag(), doc.getOrgTag()) && file.isPublic() == doc.isPublic(),
                    "候选文档权限不一致");
            check(doc.getId() != null && !doc.getId().isBlank() && ids.add(doc.getId())
                    && doc.getVector() != null && doc.getVector().length > 0 && doc.getChunkId() != null
                    && doc.getTextContent() != null && !doc.getTextContent().isBlank()
                    && chunks.put(doc.getChunkId(), doc.getTextContent()) == null, "候选分块无效或重复");
        }
        return fingerprint(chunks);
    }

    private void replace(String candidate, FileUpload file, List<EsDocument> docs, int oldCount) throws IOException {
        var deleted = es.deleteByQuery(d -> d.index(candidate).query(scope(file)).refresh(true));
        check(Boolean.FALSE.equals(deleted.timedOut()) && deleted.failures().isEmpty()
                && deleted.deleted() == oldCount, "候选索引删除数量不符");
        for (int start = 0; start < docs.size(); start += 100) {
            var batch = docs.subList(start, Math.min(start + 100, docs.size()));
            // 使用 create，不允许覆盖恰好拥有同一 ES _id 的其他文档。
            var ops = batch.stream().map(doc -> BulkOperation.of(op -> op.create(c ->
                    c.index(candidate).id(doc.getId()).document(doc)))).toList();
            var response = es.bulk(b -> b.operations(ops));
            check(!response.errors() && response.items().size() == batch.size(), "候选索引批量写入失败");
        }
        refresh(candidate);
    }

    public void rollback(String previous, String current) throws IOException {
        check(current.startsWith(PREFIX) && previous.matches("[a-z0-9][a-z0-9._-]*"), "索引名无效");
        IndexState live = active(current);
        JsonData marker = live.mappings().meta().get(MARKER);
        check(marker != null && marker.to(String.class).startsWith(previous + "|"), "未找到对应回滚标记");
        try {
            freeze(current);
            var backup = es.indices().get(g -> g.index(previous)).result().get(previous);
            check(backup != null && backup.aliases().isEmpty() && blocked(backup), "备份索引不再受保护");
            check(marker.to(String.class).equals(previous + "|" + version(previous) + "|" + version(current)),
                    "索引切换后存在新写入或索引已被替换，禁止覆盖");
            swap(current, previous);
            unfreeze(previous);
        } catch (IOException | RuntimeException ex) {
            recoverWriter(current, previous, ex);
            throw ex;
        }
    }

    // 仅比较文档总数无法发现覆盖更新。按主分片保存 max_seq_no，并校验索引 UUID 防止同名重建。
    private String version(String index) throws IOException {
        var stats = es.indices().stats(s -> s.index(index).metric("docs").level(Level.Shards));
        var info = stats.indices().get(index);
        check(stats.shards().failed().intValue() == 0 && !info.shards().isEmpty(), "分片状态不可用");
        Map<String, Long> positions = new TreeMap<>();
        info.shards().forEach((id, copies) -> positions.put(id, copies.stream()
                .filter(shard -> shard.routing().primary()).findFirst().orElseThrow().seqNo().maxSeqNo()));
        return info.uuid() + positions;
    }

    private void freeze(String index) throws IOException {
        // add_block 会等待各分片完成已在途写入，单纯改 settings 不提供同样的屏障。
        var block = es.indices().addBlock(b -> b.index(index).block(IndicesBlockOptions.Write));
        check(block.acknowledged() && block.shardsAcknowledged(), "写入冻结未确认");
    }

    private void unfreeze(String index) throws IOException {
        check(es.indices().putSettings(p -> p.index(index).settings(s -> s.blocks(b -> b.write(false))))
                .acknowledged(), "恢复索引写入失败");
    }

    private IndexState active(String expected) throws IOException {
        var indices = es.indices().get(g -> g.index(LIVE)).result();
        IndexState state = indices.get(expected);
        check(indices.size() == 1 && state != null && eligible(expected, state), "别名已变化或不可写");
        return state;
    }

    private void swap(String from, String to) throws IOException {
        var indices = es.indices().get(g -> g.index(LIVE)).result();
        var state = indices.get(from);
        check(indices.size() == 1 && state != null && plain(state) && blocked(state), "切换前别名状态已变化");
        var response = es.indices().updateAliases(a -> a
                .actions(r -> r.remove(x -> x.index(from).alias(LIVE).mustExist(true)))
                .actions(r -> r.add(x -> x.index(to).alias(LIVE).isWriteIndex(state.aliases().get(LIVE).isWriteIndex()))));
        check(response.acknowledged(), "别名切换未确认");
        var targets = es.indices().get(g -> g.index(LIVE)).result();
        check(targets.size() == 1 && targets.containsKey(to) && plain(targets.get(to)), "切换后别名目标异常");
    }

    // 请求超时时，切换可能实际上已生效。只恢复仍持有别名的那一侧，保留另一侧用于排查。
    private void recoverWriter(String from, String to, Exception cause) {
        try {
            var indices = es.indices().get(g -> g.index(LIVE)).result();
            if (indices.size() != 1) return;
            var entry = indices.entrySet().iterator().next();
            if ((entry.getKey().equals(from) || entry.getKey().equals(to))
                    && plain(entry.getValue()) && blocked(entry.getValue())) unfreeze(entry.getKey());
        } catch (IOException | RuntimeException failure) {
            cause.addSuppressed(failure);
        }
    }

    private void refresh(String index) throws IOException {
        check(es.indices().refresh(r -> r.index(index)).shards().failed().intValue() == 0, "刷新索引失败");
    }

    private long count(String index) throws IOException {
        var result = es.count(c -> c.index(index));
        check(result.shards().failed().intValue() == 0 && result.shards().total().intValue() > 0
                && result.shards().successful().intValue() == result.shards().total().intValue(), "索引计数不完整");
        return result.count();
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new IllegalStateException(message);
    }
}
