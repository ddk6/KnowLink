package com.yizhaoqi.smartpai.doctor;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.SortOrder;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import com.google.gson.Gson;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.OrganizationTag;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.OrganizationTagRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/** 只读短语回放。刻意绕开会写缓存的 OrgTagCacheService 和会消耗模型额度的混合检索。 */
@Service
@ConditionalOnProperty(name = "kbdoctor.enabled", havingValue = "true")
public class DoctorReplay {
    private static final int TOP_K = 20;
    private static final int MAX_TAGS = 256;
    private static final Gson JSON = new Gson();

    private final UserRepository users;
    private final OrganizationTagRepository tags;
    private final RedisTemplate<String, Object> redis;
    private final FileUploadRepository files;
    private final ElasticsearchClient es;

    public DoctorReplay(UserRepository users, OrganizationTagRepository tags,
                        RedisTemplate<String, Object> redis, FileUploadRepository files, ElasticsearchClient es) {
        this.users = users;
        this.tags = tags;
        this.redis = redis;
        this.files = files;
        this.es = es;
    }

    /** allowed 以数据库为准。cacheStale 只表示缓存改变了该文件的可见性。 */
    public record Access(boolean allowed, boolean cacheStale, String version) {}
    public record Replay(boolean hit, boolean oldHit, boolean controlPresent, String controlDigest) {}
    private record Scope(Access access, Set<String> safeTags) {}
    private record Key(String owner, String md5) {}

    public Access access(FileUpload file, long viewerId) {
        return scope(file, viewerId).access();
    }

    private Scope scope(FileUpload file, long viewerId) {
        User viewer = users.findById(viewerId).orElseThrow(() -> new IllegalArgumentException("查询用户不存在"));
        String username = viewer.getUsername();
        String direct = viewer.getOrgTags();
        Set<String> assigned = new TreeSet<>();
        if (direct != null && !direct.isBlank()) {
            assigned.addAll(Arrays.asList(direct.split(",", -1)));
            if (assigned.stream().anyMatch(String::isBlank)) throw new IllegalStateException("用户标签异常");
        }
        Set<String> expected = expand(assigned);
        // 与 OrgTagCacheService.getUserEffectiveOrgTags 保持相同优先级。两层均未命中时只有 DEFAULT。
        Set<String> actual = cached("user:effective_org_tags:" + username);
        if (actual.isEmpty()) {
            Set<String> cachedDirect = cached("user:org_tags:" + username);
            actual = cachedDirect.equals(assigned) ? expected : expand(cachedDirect);
        } else {
            actual.add("DEFAULT");
        }
        String version = digest(Arrays.asList(viewerId, username, assigned, expected, actual,
                file.getUserId(), file.getFileMd5(), file.getOrgTag(), file.isPublic()));
        Set<String> safe = new TreeSet<>(expected);
        safe.retainAll(actual);
        boolean entitled = allowed(file, viewerId, expected);
        return new Scope(new Access(entitled, entitled != allowed(file, viewerId, actual), version), safe);
    }

    private Set<String> cached(String key) {
        List<Object> values = redis.opsForList().range(key, 0, MAX_TAGS);
        if (values == null || values.size() > MAX_TAGS) throw new IllegalStateException("权限缓存读取不完整");
        Set<String> result = new TreeSet<>();
        for (Object value : values) {
            if (!(value instanceof String tag) || tag.isBlank()) throw new IllegalStateException("权限缓存格式异常");
            result.add(tag);
        }
        return result;
    }

    private Set<String> expand(Set<String> direct) {
        Set<String> result = new TreeSet<>();
        for (String tag : direct) {
            String next = tag;
            Set<String> chain = new HashSet<>();
            while (next != null && !next.isEmpty()) {
                if (!chain.add(next) || chain.size() > 64) throw new IllegalStateException("组织父链成环或过深");
                if (!result.add(next)) break; // 已完整展开的共享祖先
                if (result.size() > MAX_TAGS) throw new IllegalStateException("组织标签超限");
                next = tags.findByTagId(next).map(OrganizationTag::getParentTag).orElse(null);
            }
        }
        result.add("DEFAULT");
        return result;
    }

    private static boolean allowed(FileUpload file, long viewerId, Set<String> effective) {
        return file.isPublic() || Long.toString(viewerId).equals(file.getUserId())
                || file.getOrgTag() != null && effective.contains(file.getOrgTag());
    }

    public Replay replay(FileUpload file, long viewerId, String query, String expectedText, String controlQuery)
            throws Exception {
        if (query == null || query.isBlank() || expectedText == null || expectedText.isBlank()
                || controlQuery == null || controlQuery.isBlank() || query.strip().equals(controlQuery.strip())) {
            throw new IllegalArgumentException("须提供查询、预期原文和独立对照查询");
        }
        Scope scope = scope(file, viewerId);
        if (!scope.access().allowed()) throw new IllegalArgumentException("查询用户无权访问目标文件");
        List<EsDocument> primary = search(query, viewerId, scope.safeTags());
        List<EsDocument> controls = search(controlQuery, viewerId, scope.safeTags());

        // ES 不存文件名。同一 MD5 可以属于多个用户，故按 (owner, MD5) 回查并再次确认权限。
        List<String> hashes = Stream.concat(primary.stream(), controls.stream())
                .map(EsDocument::getFileMd5).distinct().toList();
        Map<Key, FileUpload> uploads = new HashMap<>();
        if (!hashes.isEmpty()) {
            for (FileUpload upload : files.findByFileMd5In(hashes)) {
                Key key = new Key(upload.getUserId(), upload.getFileMd5());
                if (uploads.put(key, upload) != null) throw new IllegalStateException("同一归属文件版本不唯一");
            }
        }
        int rank = Integer.MAX_VALUE;
        int oldRank = Integer.MAX_VALUE;
        for (int i = 0; i < primary.size(); i++) {
            EsDocument doc = primary.get(i);
            FileUpload upload = checked(uploads, doc, viewerId, scope.safeTags());
            if (!sameFamily(file, upload)) continue;
            if (file.getFileMd5().equals(upload.getFileMd5())) {
                if (doc.getTextContent().contains(expectedText)) rank = Math.min(rank, i);
            } else if (older(upload, file)) {
                oldRank = Math.min(oldRank, i);
            }
        }
        List<Object> answers = new ArrayList<>();
        for (EsDocument doc : controls) {
            FileUpload upload = checked(uploads, doc, viewerId, scope.safeTags());
            if (answers.size() < 3 && !file.getFileMd5().equals(upload.getFileMd5()) && !sameFamily(file, upload)) {
                answers.add(Arrays.asList(doc.getUserId(), doc.getFileMd5(), doc.getChunkId(),
                        doc.getPageNumber(), doc.getTextContent()));
            }
        }
        return new Replay(rank != Integer.MAX_VALUE, oldRank < rank, !answers.isEmpty(),
                answers.isEmpty() ? "" : digest(answers));
    }

    private static boolean sameFamily(FileUpload target, FileUpload other) {
        return target.getUserId().equals(other.getUserId()) && target.getFileName().equals(other.getFileName());
    }

    private static boolean older(FileUpload candidate, FileUpload target) {
        if (candidate.getCreatedAt() != null && target.getCreatedAt() != null
                && !candidate.getCreatedAt().equals(target.getCreatedAt())) {
            return candidate.getCreatedAt().isBefore(target.getCreatedAt());
        }
        return candidate.getId() < target.getId();
    }

    private static FileUpload checked(Map<Key, FileUpload> uploads, EsDocument doc, long viewerId, Set<String> safe) {
        FileUpload upload = uploads.get(new Key(doc.getUserId(), doc.getFileMd5()));
        if (upload == null || upload.getFileName() == null || !allowed(upload, viewerId, safe)) {
            throw new IllegalStateException("检索命中缺少有效文件记录或超出权限");
        }
        return upload;
    }

    private static String digest(Object fields) {
        return DigestUtils.sha256Hex(JSON.toJson(fields));
    }

    private List<EsDocument> search(String phrase, long viewerId, Set<String> safe) throws IOException {
        var values = safe.stream().map(FieldValue::of).toList();
        var request = SearchRequest.of(s -> s.index("knowledge_base").size(TOP_K).timeout("5s")
                .allowPartialSearchResults(false).trackTotalHits(t -> t.enabled(true))
                .source(f -> f.filter(a -> a.includes("fileMd5", "userId", "textContent", "chunkId", "pageNumber")))
                .query(q -> q.bool(b -> b
                        .must(m -> m.matchPhrase(p -> p.field("textContent").query(phrase)))
                        .filter(f -> f.bool(v -> v.minimumShouldMatch("1")
                                .should(u -> u.term(t -> t.field("userId").value(Long.toString(viewerId))))
                                .should(u -> u.term(t -> t.field("public").value(true)))
                                .should(u -> u.terms(t -> t.field("orgTag").terms(a -> a.value(values))))))))
                .sort(o -> o.score(s1 -> s1.order(SortOrder.Desc)))
                .sort(o -> o.field(f -> f.field("fileMd5").order(SortOrder.Asc)))
                .sort(o -> o.field(f -> f.field("userId").order(SortOrder.Asc)))
                .sort(o -> o.field(f -> f.field("chunkId").order(SortOrder.Asc))));
        var response = es.search(request, EsDocument.class);
        var hits = response.hits();
        if (response.timedOut() || Boolean.TRUE.equals(response.terminatedEarly())
                || response.shards().failed().intValue() != 0 || response.shards().total().intValue() == 0
                || response.shards().successful().intValue() != response.shards().total().intValue()
                || hits.total() == null || hits.total().relation() != TotalHitsRelation.Eq
                || hits.hits().size() != Math.min(TOP_K, hits.total().value())) {
            throw new IllegalStateException("检索响应不完整");
        }
        List<EsDocument> docs = new ArrayList<>();
        for (var hit : hits.hits()) {
            EsDocument doc = hit.source();
            if (doc == null || doc.getFileMd5() == null || doc.getUserId() == null
                    || doc.getChunkId() == null || doc.getTextContent() == null) {
                throw new IllegalStateException("检索分块不完整");
            }
            docs.add(doc);
        }
        return docs;
    }
}
