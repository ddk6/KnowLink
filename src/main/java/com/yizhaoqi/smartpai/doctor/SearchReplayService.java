package com.yizhaoqi.smartpai.doctor;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.client.RerankClient;
import com.yizhaoqi.smartpai.config.RerankProperties;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.service.HybridSearchService;
import com.yizhaoqi.smartpai.service.QueryRewriteService;
import jakarta.validation.constraints.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.*;

import static org.springframework.http.HttpStatus.*;

/** 与短语验证独立。任何降级均不判定为完整链路命中，也不提供写入资格。 */
@Service
@ConditionalOnProperty(name = "kbdoctor.enabled", havingValue = "true")
public class SearchReplayService {
    public record Input(@Positive long fileId, @Positive long viewerId,
                        @NotBlank @Size(max = 240) String query,
                        @NotBlank @Size(max = 300) String expectedText,
                        @Min(1) @Max(20) int topK, boolean allowExternal,
                        @Size(max = 32) String clause, @Size(max = 32) String region) {}
    public enum Outcome { HIT, MISS, TEXT_ONLY, DEGRADED }
    public enum Status { OK, SKIPPED, EXTERNAL_OFF, EMBEDDING_FAILED, DISABLED, FAILED, INVALID_RESPONSE }
    public record Stage(Status status, int count, Integer targetRank) {}
    public record Report(Outcome outcome, boolean rewriteChanged, int expansions, Stage bm25, Stage vector,
                         Stage fusion, Stage candidates, Stage rerank, Stage topK, Stage exactProbe) {
        /** Describe the observed boundary, without guessing why the model or analyzer ranked it there. */
        @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public String finding() {
            if (outcome == Outcome.TEXT_ONLY) return "TEXT_ONLY";
            if (outcome == Outcome.DEGRADED) return "RERANK_UNAVAILABLE";
            if (outcome == Outcome.HIT) return "IN_TOP_K";
            if (fusion.targetRank() == null) return "NOT_RECALLED";
            if (candidates.targetRank() == null) return "OUTSIDE_RERANK_WINDOW";
            return candidates.targetRank() <= topK.count() && rerank.targetRank() != null
                    && rerank.targetRank() > topK.count() ? "RERANK_DEMOTED" : "BELOW_TOP_K";
        }
    }

    private record Key(String owner, String hash) {}
    private record Doc(String id, Key key, int chunk, String text, String org, boolean visible) {}
    private record Context(Input input, FileUpload target, DoctorReplay.Scope scope, Query visibility) {}

    private final DoctorEvidence evidence;
    private final DoctorReplay permissions;
    private final FileUploadRepository files;
    private final UserRepository users;
    private final ElasticsearchClient es;
    private final QueryRewriteService rewrite;
    private final EmbeddingClient embeddings;
    private final RerankClient reranker;
    private final RerankProperties config;
    private final boolean externalEnabled;
    private final boolean exactEnabled;

    public SearchReplayService(DoctorEvidence evidence, DoctorReplay permissions, FileUploadRepository files,
                               UserRepository users, ElasticsearchClient es, QueryRewriteService rewrite,
                               EmbeddingClient embeddings, RerankClient reranker, RerankProperties config,
                               @Value("${kbdoctor.search.external-enabled:false}") boolean externalEnabled,
                               @Value("${kbdoctor.search.exact-enabled:false}") boolean exactEnabled) {
        this.evidence = evidence;
        this.permissions = permissions;
        this.files = files;
        this.users = users;
        this.es = es;
        this.rewrite = rewrite;
        this.embeddings = embeddings;
        this.reranker = reranker;
        this.config = config;
        this.externalEnabled = externalEnabled;
        this.exactEnabled = exactEnabled;
    }

    public Report replay(Input input, String actor) {
        if (input.allowExternal() && !externalEnabled) throw new ResponseStatusException(FORBIDDEN);
        if (input.topK() < 1 || input.topK() > 20) throw new ResponseStatusException(BAD_REQUEST);
        List<String> anchors = anchors(input);
        try {
            var target = evidence.load(input.fileId());
            var scope = permissions.scope(target, input.viewerId());
            if (!scope.access().allowed() || scope.access().cacheStale()) throw new ResponseStatusException(FORBIDDEN);
            var visibility = HybridSearchService.visibility(Long.toString(input.viewerId()), List.copyOf(scope.safeTags()));
            var ctx = new Context(input, target, scope, visibility);
            var report = run(ctx, actor, anchors);
            recheck(ctx);
            return report;
        } catch (ResponseStatusException status) {
            throw status;
        } catch (IOException | RuntimeException unavailable) {
            // 客户端异常可能含查询与文档正文，不能将其作为响应内容。
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "检索证据不可用");
        }
    }

    private List<String> anchors(Input input) {
        List<String> terms = new ArrayList<>();
        for (String term : Arrays.asList(input.clause(), input.region())) {
            if (term == null) continue;
            if (!exactEnabled) throw new ResponseStatusException(FORBIDDEN);
            if (term.isBlank() || !input.query().contains(term)) throw new ResponseStatusException(BAD_REQUEST);
            terms.add(term);
        }
        return terms;
    }

    private Report run(Context ctx, String actor, List<String> anchors) throws IOException {
        Input input = ctx.input();
        var result = rewrite.rewrite(input.query());
        String text = result.rewrittenQuery().isEmpty() ? input.query() : result.rewrittenQuery();
        boolean changed = !text.equals(input.query());
        int expanded = result.expandedTerms().size();
        int window = HybridSearchService.recallWindow(input.topK());
        Query visible = ctx.visibility();
        var lexical = read(ctx, request(window).query(HybridSearchService.textQuery(text, visible, true)));
        var bm25 = stage(ctx, lexical);
        var skipped = new Stage(Status.SKIPPED, 0, null);
        var exact = skipped;
        if (!anchors.isEmpty()) {
            Query phrase = Query.of(q -> q.bool(b -> {
                b.filter(visible);
                for (String anchor : anchors)
                    b.must(m -> m.matchPhrase(p -> p.field("textContent").query(anchor)));
                return b;
            }));
            var matches = read(ctx, request(window).query(phrase));
            exact = stage(ctx, matches.stream().filter(d -> anchors.stream().allMatch(d.text()::contains)).toList());
        }

        List<Float> vector = List.of();
        if (input.allowExternal()) {
            // 审批者承担查询用量，不能让传入的 viewerId 决定扣费账户。
            String requester = users.findByUsername(actor).orElseThrow(() ->
                    new ResponseStatusException(FORBIDDEN)).getId().toString();
            recheck(ctx);
            vector = embed(text, requester);
        }
        if (vector.isEmpty()) {
            var fallback = read(ctx, request(input.topK())
                    .query(HybridSearchService.textQuery(text, visible, false)).minScore(0.3d));
            var reason = input.allowExternal() ? Status.EMBEDDING_FAILED : Status.EXTERNAL_OFF;
            return new Report(Outcome.TEXT_ONLY, changed, expanded, bm25, new Stage(reason, 0, null),
                    skipped, skipped, skipped, stage(ctx, fallback), exact);
        }

        List<Float> queryVector = vector;
        // 直接过滤向量召回，避免将顶层 query 当成向量结果的权限过滤。
        var semantic = read(ctx, request(window).knn(k -> k.field("vector")
                .queryVector(queryVector).k(window).numCandidates(window).filter(visible)));
        Map<String, Doc> docs = new HashMap<>();
        Map<String, Integer> knn = ranks(semantic, docs);
        Map<String, Integer> terms = ranks(lexical, docs);
        List<Doc> fused = HybridSearchService.rrfFusion(knn, terms, config.getKnnWeight(),
                config.getBm25Weight(), config.getRrfK()).stream().map(docs::get).toList();
        int limit = Math.min(config.getMaxRerankDocs(), config.getRerankTopN());
        if (limit < 1) throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        var candidates = fused.stream().limit(limit).toList();
        var order = candidates;
        Status status = Status.SKIPPED;
        if (!candidates.isEmpty()) {
            recheck(ctx);
            checkDocuments(ctx, candidates);
            try {
                var ranked = reranker.rerankDetailed(input.query(), candidates.stream().map(Doc::text).toList());
                status = switch (ranked.status()) {
                    case OK -> Status.OK;
                    case DISABLED -> Status.DISABLED;
                    case FAILED -> Status.FAILED;
                    default -> Status.INVALID_RESPONSE;
                };
                if (status == Status.OK) {
                    var items = ranked.results();
                    if (items.size() != candidates.size() || items.stream().anyMatch(r ->
                            !Double.isFinite(r.score()) || r.originalIndex() < 0 || r.originalIndex() >= candidates.size())
                            || items.stream().map(RerankClient.RerankResult::originalIndex).distinct().count() != items.size())
                        status = Status.INVALID_RESPONSE;
                    else order = items.stream().map(r -> candidates.get(r.originalIndex())).toList();
                }
            } catch (RuntimeException unavailable) {
                status = Status.FAILED;
            }
        }
        var top = stage(ctx, order.stream().limit(input.topK()).toList());
        var outcome = status != Status.OK && !candidates.isEmpty() ? Outcome.DEGRADED :
                top.targetRank() == null ? Outcome.MISS : Outcome.HIT;
        return new Report(outcome, changed, expanded, bm25, stage(ctx, semantic), stage(ctx, fused),
                stage(ctx, candidates), status == Status.OK ? stage(ctx, order) : new Stage(status, 0, null), top, exact);
    }

    private List<Float> embed(String text, String requester) {
        try {
            var rows = embeddings.embed(List.of(text), requester, EmbeddingClient.UsageType.QUERY);
            if (rows == null || rows.size() != 1 || rows.get(0) == null) return List.of();
            var values = new ArrayList<Float>();
            for (float value : rows.get(0)) {
                if (!Float.isFinite(value)) return List.of();
                values.add(value);
            }
            return values;
        } catch (RuntimeException failure) {
            return List.of();
        }
    }

    private static SearchRequest.Builder request(int size) {
        return new SearchRequest.Builder().index("knowledge_base").size(size).timeout("5s")
                .allowPartialSearchResults(false).source(s -> s.filter(f -> f.includes(
                        "fileMd5", "userId", "chunkId", "textContent", "orgTag", "public", "isPublic")));
    }

    private List<Doc> read(Context ctx, SearchRequest.Builder request) throws IOException {
        var response = es.search(request.build(), JsonNode.class);
        var shards = response.shards();
        if (response.timedOut() || Boolean.TRUE.equals(response.terminatedEarly())
                || shards.failed().intValue() != 0 || shards.total().intValue() == 0
                || shards.successful().intValue() != shards.total().intValue())
            throw new ResponseStatusException(SERVICE_UNAVAILABLE);
        List<Doc> docs = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (var hit : response.hits().hits()) {
            JsonNode row = hit.source();
            if (row == null || hit.id() == null || !ids.add(hit.id()) || !row.path("fileMd5").isTextual()
                    || !row.path("userId").isTextual() || !row.path("chunkId").isInt()
                    || !row.path("textContent").isTextual()) throw new ResponseStatusException(CONFLICT);
            var pub = row.has("public") ? row.get("public") : row.path("isPublic");
            if (!pub.isBoolean() || row.has("isPublic") && !pub.equals(row.get("isPublic")))
                throw new ResponseStatusException(CONFLICT);
            docs.add(new Doc(hit.id(), new Key(row.get("userId").asText(), row.get("fileMd5").asText()),
                    row.get("chunkId").intValue(), row.get("textContent").asText(),
                    row.path("orgTag").asText(null), pub.asBoolean()));
        }
        checkDocuments(ctx, docs);
        return docs;
    }

    private void checkDocuments(Context ctx, List<Doc> docs) {
        if (docs.isEmpty()) return;
        Map<Key, FileUpload> uploads = new HashMap<>();
        for (var upload : files.findByFileMd5In(docs.stream().map(d -> d.key().hash()).distinct().toList())) {
            if (uploads.put(new Key(upload.getUserId(), upload.getFileMd5()), upload) != null)
                throw new ResponseStatusException(CONFLICT);
        }
        for (var doc : docs) {
            var file = uploads.get(doc.key());
            if (file == null || !Objects.equals(doc.org(), file.getOrgTag()) || doc.visible() != file.isPublic()
                    || !DoctorReplay.allowed(file, ctx.input().viewerId(), ctx.scope().safeTags()))
                throw new ResponseStatusException(FORBIDDEN);
        }
    }

    private void recheck(Context ctx) {
        var file = evidence.load(ctx.input().fileId());
        if (!file.equals(ctx.target()) || !ctx.scope().equals(permissions.scope(file, ctx.input().viewerId())))
            throw new ResponseStatusException(CONFLICT, "文档或权限发生变化");
    }

    private static Map<String, Integer> ranks(List<Doc> list, Map<String, Doc> docs) {
        Map<String, Integer> ranks = new HashMap<>();
        for (var doc : list) {
            var before = docs.put(doc.id(), doc);
            if (before != null && !doc.equals(before)) throw new ResponseStatusException(CONFLICT);
            ranks.put(doc.id(), ranks.size() + 1);
        }
        return ranks;
    }

    private static Stage stage(Context ctx, List<Doc> docs) {
        var key = new Key(ctx.target().getUserId(), ctx.target().getFileMd5());
        for (int i = 0; i < docs.size(); i++) {
            var doc = docs.get(i);
            if (doc.key().equals(key) && doc.text().contains(ctx.input().expectedText()))
                return new Stage(Status.OK, docs.size(), i + 1);
        }
        return new Stage(Status.OK, docs.size(), null);
    }
}
