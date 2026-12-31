package com.yizhaoqi.smartpai.config;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest;
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesClient;
import co.elastic.clients.elasticsearch.indices.ExistsRequest;
import co.elastic.clients.transport.endpoints.BooleanResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class EsIndexInitializerTest {
    private final ElasticsearchClient client = mock(ElasticsearchClient.class);
    private final ElasticsearchIndicesClient indices = mock(ElasticsearchIndicesClient.class);

    @Test
    void defaultRemainsConcreteIndex() throws IOException {
        run(false);
        var request = created();
        assertThat(request.index()).isEqualTo("knowledge_base");
        assertThat(request.aliases()).isEmpty();
    }

    @Test
    void doctorBootstrapsAliasAndMappingInASingleRequest() throws IOException {
        run(false, "kbdoctor.enabled=true");
        var request = created();
        assertThat(request.index()).isEqualTo("knowledge_base-v1");
        assertThat(request.aliases()).containsOnlyKeys("knowledge_base");
        assertThat(request.aliases().get("knowledge_base").isWriteIndex()).isTrue();
    }

    @Test
    void enablingDoctorDoesNotMigrateAnExistingIndexOrAlias() throws IOException {
        run(true, "kbdoctor.enabled=true");
        verify(indices, never()).create(any(CreateIndexRequest.class));
        verifyNoMoreInteractions(indices);
    }

    private void run(boolean exists, String... properties) throws IOException {
        when(client.indices()).thenReturn(indices);
        when(indices.exists(any(ExistsRequest.class))).thenReturn(new BooleanResponse(exists));
        new ApplicationContextRunner().withBean(ElasticsearchClient.class, () -> client)
                .withUserConfiguration(EsIndexInitializer.class)
                .withPropertyValues("elasticsearch.host=localhost", "elasticsearch.port=9200")
                .withPropertyValues(properties)
                .run(context -> context.getBean(EsIndexInitializer.class).run());
        var request = ArgumentCaptor.forClass(ExistsRequest.class);
        verify(indices).exists(request.capture());
        assertThat(request.getValue().index()).containsExactly("knowledge_base");
    }

    private CreateIndexRequest created() throws IOException {
        var request = ArgumentCaptor.forClass(CreateIndexRequest.class);
        verify(indices).create(request.capture());
        assertThat(request.getValue().mappings().properties()).containsKeys("userId", "fileMd5", "textContent", "vector");
        return request.getValue();
    }
}
