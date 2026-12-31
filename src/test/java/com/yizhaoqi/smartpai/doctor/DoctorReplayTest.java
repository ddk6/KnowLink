package com.yizhaoqi.smartpai.doctor;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.OrganizationTag;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.OrganizationTagRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.RedisTemplate;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DoctorReplayTest {
    @Mock UserRepository users;
    @Mock OrganizationTagRepository tags;
    @Mock RedisTemplate<String, Object> redis;
    @Mock ListOperations<String, Object> lists;
    @Mock FileUploadRepository files;
    @Mock ElasticsearchClient es;
    private DoctorReplay service;
    private final User viewer = new User();
    private final FileUpload target = file(2, "9", "new", "制度.pdf");
    private final FileUpload old = file(1, "9", "old", "制度.pdf");
    private final FileUpload control = file(3, "9", "guide", "指南.pdf");
    private static final String EFFECTIVE = "user:effective_org_tags:alice";
    private static final String DIRECT = "user:org_tags:alice";

    @BeforeEach
    void setUp() {
        service = new DoctorReplay(users, tags, redis, files, es);
        viewer.setId(7L);
        viewer.setUsername("alice");
        viewer.setOrgTags("dept");
        lenient().when(users.findById(7L)).thenReturn(Optional.of(viewer));
        lenient().when(redis.opsForList()).thenReturn(lists);
    }

    @Test
    void cacheMissExpandsCachedDirectParentsWithoutWritingAndEffectiveTakesPrecedence() {
        parent("dept", "division");
        parent("division", "hq");
        target.setOrgTag("hq");
        cache(EFFECTIVE);
        cache(DIRECT, "dept");
        DoctorReplay.Access access = service.access(target, 7L);
        assertTrue(access.allowed());
        assertFalse(access.cacheStale());
        verify(redis, times(2)).opsForList();
        verify(lists).range(eq(EFFECTIVE), eq(0L), anyLong());
        verify(lists).range(eq(DIRECT), eq(0L), anyLong());
        verifyNoMoreInteractions(redis, lists);
        cache(EFFECTIVE, "dept", "division");
        assertTrue(service.access(target, 7L).cacheStale());
    }

    @Test
    void emptyCachesLeaveOnlyDefaultButDoNotMisdiagnoseOwnerOrPublicVisibility() {
        var access = service.access(target, 7L);
        assertTrue(access.allowed());
        assertTrue(access.cacheStale());
        target.setOrgTag("DEFAULT");
        assertTrue(service.access(target, 7L).allowed());
        assertFalse(service.access(target, 7L).cacheStale());
        target.setOrgTag("dept");
        target.setUserId("7");
        assertFalse(service.access(target, 7L).cacheStale());
        target.setUserId("9");
        target.setPublic(true);
        assertFalse(service.access(target, 7L).cacheStale());
    }

    @Test
    void versionsIgnoreOrderingAndDuplicatesButDetectUnrelatedPermissionChanges() {
        viewer.setOrgTags("dept,other");
        when(lists.range(eq(EFFECTIVE), eq(0L), anyLong()))
                .thenReturn(List.of("dept", "other"), List.of("other", "dept", "other"), List.of("dept"));
        var first = service.access(target, 7L);
        viewer.setOrgTags("other,dept");
        assertEquals(first, service.access(target, 7L));
        var last = service.access(target, 7L);
        assertFalse(last.cacheStale());
        assertNotEquals(first.version(), last.version());
    }

    @Test
    void cyclesAndCorruptCachesAreNotSilentMisses() {
        parent("dept", "hq");
        parent("hq", "dept");
        assertThrows(IllegalStateException.class, () -> service.access(target, 7L));
        viewer.setOrgTags(null);
        cache(EFFECTIVE, 42);
        assertThrows(IllegalStateException.class, () -> service.access(target, 7L));
    }

    @Test
    void staleGrantNeverAuthorizesReplay() {
        viewer.setOrgTags("other");
        cache(EFFECTIVE, "dept");
        var access = service.access(target, 7L);
        assertFalse(access.allowed());
        assertTrue(access.cacheStale());
        assertThrows(IllegalArgumentException.class, this::replay);
        verifyNoInteractions(es, files);
    }

    @Test
    void oldBeforeVerifiedTargetAndControlIsIndependentOfEsIds() throws Exception {
        cache(EFFECTIVE, "dept", "stale-grant");
        when(files.findByFileMd5In(anyList())).thenReturn(List.of(target, old, control));
        var older = chunk(old, "原标准");
        var current = chunk(target, "规定：每天 80 元");
        when(es.search(any(SearchRequest.class), eq(EsDocument.class)))
                .thenReturn(results(older, current), results(older, chunk(control, "休假三天")),
                        results(current, older), results(chunk(control, "休假三天")),
                        results(current), results(chunk(control, "休假四天")));
        var before = replay();
        assertTrue(before.hit());
        assertTrue(before.oldHit());
        assertTrue(before.controlPresent());
        var after = replay();
        assertTrue(after.hit());
        assertFalse(after.oldHit());
        assertEquals(before.controlDigest(), after.controlDigest());
        assertNotEquals(before.controlDigest(), replay().controlDigest());
        var captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(es, times(6)).search(captor.capture(), eq(EsDocument.class));
        for (SearchRequest request : captor.getAllValues()) {
            var bool = request.query().bool();
            assertEquals("textContent", bool.must().get(0).matchPhrase().field());
            var permissions = bool.filter().get(0).bool();
            assertEquals("1", permissions.minimumShouldMatch());
            assertEquals("7", permissions.should().get(0).term().value().stringValue());
            var terms = permissions.should().get(2).terms().terms().value();
            assertEquals(List.of("DEFAULT", "dept"), terms.stream().map(v -> v.stringValue()).toList());
            assertFalse(request.allowPartialSearchResults());
        }
    }

    @Test
    void sameHashOtherOwnerWrongTextAndTargetFamilyAreNotSuccess() throws Exception {
        cache(EFFECTIVE, "dept");
        var copy = file(4, "77", "new", "制度.pdf");
        var newer = file(5, "9", "future", "制度.pdf");
        when(files.findByFileMd5In(anyList())).thenReturn(List.of(copy, target, old, newer));
        when(es.search(any(SearchRequest.class), eq(EsDocument.class))).thenReturn(
                results(chunk(copy, "每天 80 元"), chunk(target, "每天 8 元"), chunk(newer, "新标准")),
                results(chunk(copy, "同内容"), chunk(old, "旧版"), chunk(target, "新版")));
        assertEquals(new DoctorReplay.Replay(false, false, false, ""), replay());
    }

    @Test
    void inaccessibleControlAndOrphanResultsAreRejected() throws Exception {
        cache(EFFECTIVE, "dept", "other");
        control.setOrgTag("other");
        when(files.findByFileMd5In(anyList())).thenReturn(List.of(control), List.of());
        when(es.search(any(SearchRequest.class), eq(EsDocument.class))).thenReturn(
                results(), results(chunk(control, "受限内容")), results(), results(chunk(control, "孤立记录")));
        assertThrows(IllegalStateException.class, this::replay);
        assertThrows(IllegalStateException.class, this::replay);
    }

    @Test
    void emptyOrIdenticalControlIsInvalid() {
        assertThrows(IllegalArgumentException.class, () -> service.replay(target, 7, "补贴", "80", " "));
        assertThrows(IllegalArgumentException.class, () -> service.replay(target, 7, "补贴", "80", "补贴 "));
        verifyNoInteractions(es, files, users, redis);
    }

    @Test
    void timeoutMissingHitsAndTransportErrorsDoNotBecomeMisses() throws Exception {
        cache(EFFECTIVE, "dept");
        when(es.search(any(SearchRequest.class), eq(EsDocument.class)))
                .thenReturn(response(true, 0, List.of()), response(false, 1, List.of()))
                .thenThrow(new IOException("connection failed"));
        assertThrows(IllegalStateException.class, this::replay);
        assertThrows(IllegalStateException.class, this::replay);
        assertThrows(IOException.class, this::replay);
    }

    private DoctorReplay.Replay replay() throws Exception {
        return service.replay(target, 7, "差旅补贴", "每天 80 元", "休假");
    }

    private void parent(String tag, String ancestor) {
        OrganizationTag row = new OrganizationTag();
        row.setParentTag(ancestor);
        when(tags.findByTagId(tag)).thenReturn(Optional.of(row));
    }

    private void cache(String key, Object... values) {
        when(lists.range(eq(key), eq(0L), anyLong())).thenReturn(List.of(values));
    }

    static FileUpload file(long id, String owner, String md5, String name) {
        FileUpload f = new FileUpload();
        f.setId(id);
        f.setUserId(owner);
        f.setFileMd5(md5);
        f.setFileName(name);
        f.setOrgTag("dept");
        return f;
    }

    static EsDocument chunk(FileUpload file, String text) {
        return new EsDocument(UUID.randomUUID().toString(), file.getFileMd5(), 0, text, 1, null,
                null, "test", file.getUserId(), file.getOrgTag(), file.isPublic());
    }

    private static SearchResponse<EsDocument> results(EsDocument... docs) {
        var hits = Arrays.stream(docs).map(doc -> Hit.<EsDocument>of(h -> h.index("knowledge_base")
                .id(UUID.randomUUID().toString()).source(doc))).toList();
        return response(false, hits.size(), hits);
    }

    private static SearchResponse<EsDocument> response(boolean timeout, int total, List<Hit<EsDocument>> hits) {
        return SearchResponse.of(s -> s.took(1L).timedOut(timeout)
                .shards(sh -> sh.total(1).successful(1).failed(0))
                .hits(h -> h.hits(hits).total(t -> t.value(total).relation(TotalHitsRelation.Eq))));
    }
}
