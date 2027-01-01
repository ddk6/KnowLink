package com.yizhaoqi.smartpai.doctor;

import co.elastic.clients.elasticsearch._types.Refresh;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.client.RerankClient;
import com.yizhaoqi.smartpai.config.RerankProperties;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.OrganizationTagRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.service.QueryRewriteService;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.RedisTemplate;

import java.util.List;
import java.util.Optional;

import static com.yizhaoqi.smartpai.doctor.DoctorReplayTest.*;
import static com.yizhaoqi.smartpai.doctor.SearchReplayService.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 真实本地 ES、改写、过滤、融合和截断。向量和重排均由本地替身提供。 */
class SearchReplayIT {
    @Test
    @SuppressWarnings("unchecked")
    void matchesOnlyAuthorizedDocumentsInBothBranches() throws Exception {
        DoctorIndexIT.withElasticsearch(es -> {
            String index = "knowledge_base";
            es.indices().create(c -> c.index(index).settings(s -> s.numberOfReplicas("0"))
                    .mappings(m -> m.properties("userId", p -> p.keyword(k -> k))
                            .properties("orgTag", p -> p.keyword(k -> k))
                            .properties("public", p -> p.boolean_(b -> b))
                            .properties("textContent", p -> p.text(t -> t))
                            .properties("vector", p -> p.denseVector(v -> v.dims(2).index(true).similarity("cosine")))));
            var target = file(1, "9", "target", "a");
            var competitor = file(2, "8", "other", "b");
            var denied = file(3, "8", "denied", "c");
            denied.setOrgTag("revoked");
            var good = chunk(target, "budget Paris 425 " + "other ".repeat(20));
            good.setVector(new float[]{1, 0.1f});
            var shortText = chunk(competitor, "budget Paris");
            shortText.setVector(new float[]{0, 1});
            var hidden = chunk(denied, "budget Paris secret");
            hidden.setVector(new float[]{1, 0});
            for (var doc : List.of(good, shortText, hidden))
                es.index(i -> i.index(index).id(doc.getId()).document(doc).refresh(Refresh.True));

            var users = mock(UserRepository.class);
            var viewer = new User();
            viewer.setUsername("reader");
            viewer.setOrgTags("dept");
            when(users.findById(7L)).thenReturn(Optional.of(viewer));
            var admin = new User();
            admin.setId(11L);
            when(users.findByUsername("admin")).thenReturn(Optional.of(admin));
            var files = mock(FileUploadRepository.class);
            when(files.findByFileMd5In(anyList())).thenReturn(List.of(target, competitor, denied));
            RedisTemplate<String, Object> redis = mock(RedisTemplate.class);
            ListOperations<String, Object> lists = mock(ListOperations.class);
            when(redis.opsForList()).thenReturn(lists);
            when(lists.range(eq("user:effective_org_tags:reader"), eq(0L), anyLong()))
                    .thenReturn(List.of("dept", "revoked"));
            var replay = new DoctorReplay(users, mock(OrganizationTagRepository.class), redis, files, es);
            var evidence = mock(DoctorEvidence.class);
            when(evidence.load(1)).thenReturn(target);
            var embeddings = mock(EmbeddingClient.class);
            when(embeddings.embed(List.of("budget Paris"), "11", EmbeddingClient.UsageType.QUERY))
                    .thenReturn(List.of(new float[]{1, 0}));
            var rerank = mock(RerankClient.class);
            when(rerank.rerankDetailed(eq("budget Paris?"), anyList())).thenAnswer(call -> {
                List<String> docs = call.getArgument(1);
                assertThat(docs).containsExactly(good.getTextContent(), shortText.getTextContent());
                return new RerankClient.Outcome(RerankClient.RerankStatus.OK, List.of(
                        new RerankClient.RerankResult(1, 0.9, ""), new RerankClient.RerankResult(0, 0.8, "")));
            });
            var config = new RerankProperties();
            config.setKnnWeight(0.75);
            config.setBm25Weight(0.25);
            var service = new SearchReplayService(evidence, replay, files, users, es, new QueryRewriteService(),
                    embeddings, rerank, config, true, true);
            var input = new Input(1, 7, "budget Paris?", "425", 1, true, null, "Paris");
            var result = service.replay(input, "admin");
            assertThat(result.rewriteChanged()).isTrue();
            assertThat(result.bm25()).isEqualTo(new Stage(Status.OK, 2, 2));
            assertThat(result.vector()).isEqualTo(new Stage(Status.OK, 2, 1));
            assertThat(result.fusion().targetRank()).isOne();
            assertThat(result.rerank().targetRank()).isEqualTo(2);
            assertThat(result.topK().targetRank()).isNull();
            assertThat(result.outcome()).isEqualTo(Outcome.MISS);
            assertThat(result.finding()).isEqualTo("RERANK_DEMOTED");
            assertThat(result.exactProbe().count()).isEqualTo(2);
        });
    }
}
