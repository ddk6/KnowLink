package com.yizhaoqi.smartpai.doctor;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.query_dsl.Operator;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.client.RerankClient;
import com.yizhaoqi.smartpai.config.RerankProperties;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.service.QueryRewriteService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import static com.yizhaoqi.smartpai.doctor.SearchReplayService.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SearchReplayTest {
    private final ElasticsearchClient es = mock(ElasticsearchClient.class);
    private final DoctorEvidence evidence = mock(DoctorEvidence.class);
    private final DoctorReplay acl = mock(DoctorReplay.class);
    private final FileUploadRepository files = mock(FileUploadRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final EmbeddingClient embedding = mock(EmbeddingClient.class);
    private final RerankClient rerank = mock(RerankClient.class);
    private final RerankProperties props = new RerankProperties();
    private final ObjectMapper json = new ObjectMapper();
    private final FileUpload file = DoctorReplayTest.file(1, "9", "hash", "private-name");
    private final Input text = new Input(1, 7, "第十八条 北京？", "425", 1, false, null, null);
    private final Input live = new Input(1, 7, text.query(), "425", 1, true, null, null);
    private final DoctorReplay.Scope scope = scope(true, false);
    private final String secret = "第十八条 北京 425 private-text";
    private SearchReplayService service;

    private DoctorReplay.Scope scope(boolean allowed, boolean stale) {
        return new DoctorReplay.Scope(new DoctorReplay.Access(allowed, stale, "version"), Set.of("dept"));
    }

    private SearchReplayService build(boolean external, boolean exact) {
        return new SearchReplayService(evidence, acl, files, users, es, new QueryRewriteService(),
                embedding, rerank, props, external, exact);
    }

    @BeforeEach void setup() throws Exception {
        service = build(true, false);
        when(evidence.load(1)).thenReturn(file);
        when(acl.scope(file, 7)).thenReturn(scope);
        when(files.findByFileMd5In(anyList())).thenReturn(List.of(file));
        User actor = new User();
        actor.setId(11L);
        when(users.findByUsername("admin")).thenReturn(Optional.of(actor));
        when(es.search(any(SearchRequest.class), eq(JsonNode.class))).thenReturn(response(false, secret));
    }

    private SearchResponse<JsonNode> response(boolean timedOut, String body) {
        var row = json.createObjectNode().put("fileMd5", "hash").put("userId", "9").put("orgTag", "dept")
                .put("chunkId", 1).put("textContent", body).put("public", false);
        var hit = Hit.<JsonNode>of(h -> h.index("kb").id("opaque-id").source(row));
        return SearchResponse.of(s -> s.took(1L).timedOut(timedOut)
                .shards(sh -> sh.total(1).successful(1).failed(0)).hits(h -> h.hits(List.of(hit))));
    }

    private void vectors() {
        when(embedding.embed(List.of("第十八条 北京"), "11", EmbeddingClient.UsageType.QUERY))
                .thenReturn(List.of(new float[]{0.5f, 1}));
    }

    private void rejected(SearchReplayService api, Input request, HttpStatus expected) {
        var ex = catchThrowableOfType(ResponseStatusException.class, () -> api.replay(request, "admin"));
        assertThat(ex.getStatusCode()).isEqualTo(expected);
    }

    @Test void defaultAndExplicitOptInAreBothRequired() throws Exception {
        rejected(build(false, false), live, HttpStatus.FORBIDDEN);
        var report = service.replay(text, "admin");
        assertThat(report.outcome()).isEqualTo(Outcome.TEXT_ONLY);
        assertThat(report.finding()).isEqualTo("TEXT_ONLY");
        assertThat(report.vector().status()).isEqualTo(Status.EXTERNAL_OFF);
        assertThat(report.topK().targetRank()).isOne();
        assertThat(json.writeValueAsString(report)).doesNotContain("北京", "425", "private-", "hash", "dept", "opaque-id");
        var requests = ArgumentCaptor.forClass(SearchRequest.class);
        verify(es, times(2)).search(requests.capture(), eq(JsonNode.class));
        assertThat(requests.getAllValues().get(0).query().bool().must().get(0).match().operator()).isEqualTo(Operator.And);
        assertThat(requests.getAllValues().get(1).minScore()).isEqualTo(0.3d);
        verifyNoInteractions(embedding, rerank, users);
    }

    @Test void deniedOrStaleTargetStopsBeforeRecallAndBilling() {
        when(acl.scope(file, 7)).thenReturn(scope(false, false), scope(true, true));
        rejected(service, live, HttpStatus.FORBIDDEN);
        rejected(service, live, HttpStatus.FORBIDDEN);
        verifyNoInteractions(es, embedding, rerank);
    }

    @Test void orphanOrDriftedCandidateCannotReachRerank() {
        when(files.findByFileMd5In(anyList())).thenReturn(List.of());
        rejected(service, live, HttpStatus.FORBIDDEN);
        var wrong = DoctorReplayTest.file(2, "9", "hash", "other");
        wrong.setPublic(true);
        when(files.findByFileMd5In(anyList())).thenReturn(List.of(wrong));
        rejected(service, live, HttpStatus.FORBIDDEN);
        verifyNoInteractions(embedding, rerank);
    }

    @Test void rerankingHasIndependentRanksAndRechecksAccess() {
        vectors();
        when(rerank.rerankDetailed(text.query(), List.of(secret))).thenReturn(
                new RerankClient.Outcome(RerankClient.RerankStatus.OK,
                        List.of(new RerankClient.RerankResult(0, 1, secret))));
        var report = service.replay(live, "admin");
        assertThat(report.outcome()).isEqualTo(Outcome.HIT);
        assertThat(report.finding()).isEqualTo("IN_TOP_K");
        assertThat(report.rerank()).isEqualTo(new Stage(Status.OK, 1, 1));
        when(acl.scope(file, 7)).thenReturn(scope, scope, scope(false, true));
        rejected(service, live, HttpStatus.CONFLICT);
        verify(rerank, times(1)).rerankDetailed(anyString(), anyList());
    }

    @Test void fallbackOrBadRerankIndexCannotClaimHit() {
        vectors();
        when(rerank.rerankDetailed(anyString(), anyList())).thenReturn(
                new RerankClient.Outcome(RerankClient.RerankStatus.FAILED, List.of()),
                new RerankClient.Outcome(RerankClient.RerankStatus.OK,
                        List.of(new RerankClient.RerankResult(99, 1, ""))));
        var fallback = service.replay(live, "admin");
        assertThat(fallback.outcome()).isEqualTo(Outcome.DEGRADED);
        assertThat(fallback.finding()).isEqualTo("RERANK_UNAVAILABLE");
        assertThat(fallback.rerank().status()).isEqualTo(Status.FAILED);
        assertThat(fallback.topK().targetRank()).isOne();
        assertThat(service.replay(live, "admin").rerank().status()).isEqualTo(Status.INVALID_RESPONSE);
    }

    @Test void disabledRerankerStillPreservesPublicApiOrder() {
        props.setEnabled(false);
        var redis = mock(StringRedisTemplate.class);
        var client = new RerankClient(props, redis, json, "");
        var outcome = client.rerankDetailed("q", List.of("a", "b"));
        assertThat(outcome.status()).isEqualTo(RerankClient.RerankStatus.DISABLED);
        assertThat(client.rerank("q", List.of("a", "b"))).isEqualTo(outcome.results());
        verifyNoInteractions(redis);
    }

    @Test void embeddingFailureUsesTextAndDoesNotSendCandidates() {
        when(embedding.embed(anyList(), anyString(), any())).thenThrow(new RuntimeException(secret));
        var result = service.replay(live, "admin");
        assertThat(result.outcome()).isEqualTo(Outcome.TEXT_ONLY);
        assertThat(result.vector().status()).isEqualTo(Status.EMBEDDING_FAILED);
        verifyNoInteractions(rerank);
    }

    @Test void incompleteResponseDoesNotBecomeMiss() throws Exception {
        when(es.search(any(SearchRequest.class), eq(JsonNode.class))).thenReturn(response(true, secret));
        rejected(service, live, HttpStatus.SERVICE_UNAVAILABLE);
        verifyNoInteractions(embedding, rerank);
    }

    @Test void exactProbeRequiresSwitchAndOriginalTermsAndCannotChangeBaseline() {
        var exact = new Input(1, 7, text.query(), "425", 1, false, "第十八条", "北京");
        rejected(service, exact, HttpStatus.FORBIDDEN);
        var enabled = build(false, true);
        rejected(enabled, new Input(1, 7, text.query(), "425", 1, false, null, "上海"), HttpStatus.BAD_REQUEST);
        var baseline = enabled.replay(text, "admin");
        var result = enabled.replay(exact, "admin");
        assertThat(result.exactProbe()).isEqualTo(new Stage(Status.OK, 1, 1));
        assertThat(result.topK()).isEqualTo(baseline.topK());
        assertThat(result.outcome()).isEqualTo(baseline.outcome());
        verifyNoInteractions(embedding, rerank);
    }
}
