package com.yizhaoqi.smartpai.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.client.RerankClient;
import com.yizhaoqi.smartpai.config.RerankProperties;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class HybridSearchVisibilityTest {
    private final HybridSearchService search = new HybridSearchService();
    private final RerankClient rerank = mock(RerankClient.class);
    private final List<SearchRequest> requests = new ArrayList<>();

    @BeforeEach
    void setup() throws Exception {
        var es = mock(ElasticsearchClient.class);
        var embeddings = mock(EmbeddingClient.class);
        var users = mock(UserRepository.class);
        var org = mock(OrgTagCacheService.class);
        ReflectionTestUtils.setField(search, "esClient", es);
        ReflectionTestUtils.setField(search, "embeddingClient", embeddings);
        ReflectionTestUtils.setField(search, "userRepository", users);
        ReflectionTestUtils.setField(search, "orgTagCacheService", org);
        ReflectionTestUtils.setField(search, "fileUploadRepository", mock(FileUploadRepository.class));
        ReflectionTestUtils.setField(search, "queryRewriteService", new QueryRewriteService());
        ReflectionTestUtils.setField(search, "rerankProperties", new RerankProperties());
        ReflectionTestUtils.setField(search, "rerankClient", rerank);
        var viewer = new User();
        viewer.setUsername("reader");
        when(users.findById(7L)).thenReturn(Optional.of(viewer));
        when(org.getUserEffectiveOrgTags("reader")).thenReturn(List.of("dept"));
        when(embeddings.embed(List.of("budget"), "7", EmbeddingClient.UsageType.QUERY))
                .thenReturn(List.of(new float[]{1, 0}));
        when(rerank.rerank(eq("budget"), anyList())).thenReturn(
                List.of(new RerankClient.RerankResult(0, 1.0, "allowed")));
        when(es.search(any(SearchRequest.class), eq(EsDocument.class))).thenAnswer(call -> {
            SearchRequest request = call.getArgument(0);
            requests.add(request);
            var good = hit("a", "allowed", "dept");
            var changed = hit("b", "revoked", requests.size() == 3 ? "other" : "dept");
            // During candidate fetch, ES removes the now-private block only if the ACL filter is present.
            boolean filtered = requests.size() == 3 && request.query().isBool()
                    && request.query().bool().filter().stream().anyMatch(Query::isBool);
            var hits = filtered ? List.of(good) : List.of(good, changed);
            return SearchResponse.<EsDocument>of(s -> s.took(1).timedOut(false)
                    .shards(sh -> sh.total(1).successful(1).failed(0)).hits(h -> h.hits(hits)));
        });
    }

    private Hit<EsDocument> hit(String id, String body, String org) {
        var doc = new EsDocument(id, id, 1, body, 1, null, null, "v", "9", org, false);
        return Hit.of(h -> h.index("knowledge_base").id(id).source(doc));
    }

    @Test void vectorRecallUsesTheSameVisibilityAsBm25InsideKnn() {
        search.searchWithPermission("budget", "7", 1);
        assertThat(requests).hasSize(3);
        var knn = requests.get(0);
        assertThat(knn.query()).isNull();
        assertThat(knn.knn()).hasSize(1);
        assertThat(knn.knn().get(0).filter()).hasSize(1);
        var filter = knn.knn().get(0).filter().get(0);
        assertThat(filter.toString()).isEqualTo(requests.get(1).query().bool().filter().get(0).toString());
        var choices = filter.bool().should();
        assertThat(choices.get(0).term().value().stringValue()).isEqualTo("7");
        assertThat(choices.get(1).term().value().booleanValue()).isTrue();
        assertThat(choices.get(2).term().value().stringValue()).isEqualTo("dept");
    }

    @Test void revokedBlockIsFilteredWhenFetchingIdsBeforeRerank() {
        var results = search.searchWithPermission("budget", "7", 1);
        verify(rerank).rerank("budget", List.of("allowed"));
        assertThat(results).singleElement().satisfies(result -> assertThat(result.getTextContent()).isEqualTo("allowed"));
        var filters = requests.get(2).query().bool().filter();
        assertThat(filters.stream().filter(Query::isIds).findFirst().orElseThrow().ids().values())
                .containsExactlyInAnyOrder("a", "b");
        assertThat(filters.stream().filter(Query::isBool).findFirst().orElseThrow().toString())
                .isEqualTo(requests.get(1).query().bool().filter().get(0).toString());
    }
}
