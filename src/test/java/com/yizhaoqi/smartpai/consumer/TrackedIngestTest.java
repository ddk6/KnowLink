package com.yizhaoqi.smartpai.consumer;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import co.elastic.clients.elasticsearch.core.bulk.OperationType;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.doctor.DoctorJournal;
import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.model.FileProcessingTask;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.service.ConversationMemoryService;
import com.yizhaoqi.smartpai.service.UploadService;
import io.minio.GetObjectResponse;
import io.minio.MinioClient;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"kbdoctor.enabled=true", "mineru.enabled=false", "elasticsearch.init.enabled=false",
        "spring.datasource.url=jdbc:h2:mem:ingest;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_UPPER=false"})
@AutoConfigureMockMvc
class TrackedIngestTest {
    @Autowired FileProcessingConsumer listener;
    @Autowired DoctorJournal journal;
    @Autowired IngestLedger ledger;
    @Autowired MockMvc mvc;
    @Autowired FileUploadRepository files;
    @Autowired DocumentVectorRepository vectors;
    @MockitoBean UploadService storage;
    @MockitoBean KafkaAdmin admin;
    @MockitoBean MinioClient minio;
    @MockitoBean ConversationMemoryService memory;
    @MockitoBean EmbeddingClient embeddings;
    @MockitoBean ElasticsearchClient es;
    private FileUpload file;
    private ConsumerRecord<String, FileProcessingTask> record;
    private String url;
    private final AtomicBoolean reject = new AtomicBoolean();

    @BeforeEach void setup() throws Exception {
        byte[] content = ("Travel limit 600 per day " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
        file = new FileUpload();
        file.setFileName("policy.txt");
        file.setFileMd5(DigestUtils.md5Hex(content));
        file.setUserId("23");
        file.setTotalSize(content.length);
        file.setStatus(FileUpload.STATUS_COMPLETED);
        files.save(file);
        var task = new FileProcessingTask(file.getFileMd5(), "signed-secret", file.getFileName(), "23", null, false);
        task.setTraceId(journal.created(file.getId()));
        journal.sent(task.getTraceId());
        url = "/api/v1/admin/kbdoctor/ingest/" + task.getTraceId();
        record = new ConsumerRecord<>("documents", 2, 87L, "key", task);
        var stat = mock(io.minio.StatObjectResponse.class);
        when(stat.size()).thenReturn(file.getTotalSize());
        when(stat.etag()).thenReturn("original");
        when(minio.statObject(any())).thenReturn(stat);
        when(storage.getMergedFileStream(anyString())).thenAnswer(i -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return new GetObjectResponse(new okhttp3.Headers.Builder().build(), "uploads", "us-east-1",
                    "merged/key", new ByteArrayInputStream(content));
        });
        when(embeddings.embedWithUsage(anyList(), anyString(), any())).thenAnswer(i -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return new EmbeddingClient.EmbeddingUsageResult(List.of(new float[]{1,2}), 17, "test-v1");
        });
        when(es.bulk(any(BulkRequest.class))).thenAnswer(i -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            String id = i.getArgument(0, BulkRequest.class).operations().get(0).index().id();
            boolean fail = reject.get();
            var item = new BulkResponseItem.Builder().operationType(OperationType.Index)
                    .index("knowledge_base").id(id).status(fail ? 429 : 201);
            if (fail) item.error(e -> e.type("es_rejected_execution_exception").reason("sensitive body"));
            return new BulkResponse.Builder().errors(fail).items(item.build()).took(1L).build();
        });
    }

    @Test void deliveryCoordinatesAndFailedChunksSurviveRetryAndDuplicate() throws Exception {
        reject.set(true);
        assertThatThrownBy(() -> listener.consume(record)).isInstanceOf(RuntimeException.class);
        assertThat(files.findById(file.getId()).orElseThrow().getParseStatus()).isEqualTo("FAILED");
        var first = vectors.findByFileMd5(file.getFileMd5()).get(0);
        reject.set(false);
        listener.consume(record);
        listener.consume(record);
        verify(storage, times(1)).getMergedFileStream(file.getFileMd5());
        verify(es, times(2)).bulk(any(BulkRequest.class));
        assertThat(vectors.findByFileMd5(file.getFileMd5())).containsExactly(first);
        assertThat(files.findById(file.getId()).orElseThrow().getActualEmbeddingTokens()).isEqualTo(17L);
        String esId = "kb-" + DigestUtils.sha256Hex("23/" + file.getFileMd5() + "/" + first.getChunkId());
        mvc.perform(get(url).with(user("reader").roles("USER"))).andExpect(status().isForbidden());
        var response = mvc.perform(get(url).with(user("operator").roles("ADMIN"))).andExpect(status().isOk())
                .andExpect(jsonPath("$.attempts[0].topic").value("documents"))
                .andExpect(jsonPath("$.attempts[0].partition").value(2))
                .andExpect(jsonPath("$.attempts[0].offset").value(87))
                .andExpect(jsonPath("$.attempts[0].chunks[0].esId").value(esId))
                .andExpect(jsonPath("$.attempts[0].chunks[0].status").value(429))
                .andExpect(jsonPath("$.attempts[0].chunks[0].errorType").value("es_rejected_execution_exception"))
                .andExpect(jsonPath("$.attempts[1].reused").value(true))
                .andExpect(jsonPath("$.attempts[1].chunks[0].esId").value(esId))
                .andExpect(jsonPath("$.attempts[1].outcome").value("COMPLETED"))
                .andExpect(jsonPath("$.attempts[2].outcome").value("DUPLICATE")).andReturn();
        assertThat(response.getResponse().getContentAsString()).doesNotContain("signed-secret", "sensitive body", "Travel limit");
    }

    @Test void retryMustNotIndexCheckpointForReplacedObjectOfSameSize() throws Exception {
        reject.set(true);
        assertThatThrownBy(() -> listener.consume(record)).isInstanceOf(RuntimeException.class);
        var changed = mock(io.minio.StatObjectResponse.class);
        when(changed.size()).thenReturn(file.getTotalSize());
        when(changed.etag()).thenReturn("replaced");
        when(minio.statObject(any())).thenReturn(changed);
        reject.set(false);
        assertThatThrownBy(() -> listener.consume(record)).isInstanceOf(RuntimeException.class);
        verify(es, times(1)).bulk(any(BulkRequest.class));
        verify(embeddings,times(1)).embedWithUsage(anyList(),anyString(),any());
    }

    @Test void refusesRowsWithoutCheckpoint() {
        var row = new DocumentVector();
        row.setFileMd5(file.getFileMd5());
        row.setChunkId(1);
        row.setUserId(file.getUserId());
        row.setTextContent("old");
        vectors.save(row);
        assertThatThrownBy(() -> listener.consume(record)).isInstanceOf(RuntimeException.class);
        assertThat(vectors.findByFileMd5(file.getFileMd5())).containsExactly(row);
        verifyNoInteractions(embeddings);
    }

    @Test void wrongOwnerCannotBorrowAnExistingTrace() {
        record.value().setUserId("other");
        assertThatThrownBy(() -> listener.consume(record)).isInstanceOf(RuntimeException.class);
        assertThat(ledger.read(record.value().getTraceId()).attempts()).singleElement().satisfies(a -> {
            assertThat(a.outcome()).isEqualTo("BLOCKED");
            assertThat(a.errorType()).isEqualTo("VERSION_OR_SCOPE");
        });
        assertThat(files.findById(file.getId()).orElseThrow().getParseStatus()).isNull();
        verifyNoInteractions(embeddings);
    }

    @Test void failedDownloadLeavesNoCheckpointAndCanBeRetried() throws Exception {
        doThrow(new java.io.IOException("temporary")).doReturn(
                new GetObjectResponse(new okhttp3.Headers.Builder().build(), "uploads", "us-east-1",
                        "merged/key", new ByteArrayInputStream("wrong".getBytes(StandardCharsets.UTF_8))))
                .when(storage).getMergedFileStream(anyString());
        assertThatThrownBy(() -> listener.consume(record)).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> listener.consume(record)).hasRootCauseMessage("merged content changed");
        assertThat(vectors.findByFileMd5(file.getFileMd5())).isEmpty();
        assertThat(ledger.read(record.value().getTraceId()).attempts())
                .extracting(IngestLedger.Attempt::outcome).containsExactly("FAILED", "FAILED");
        verifyNoInteractions(embeddings);
    }

    @Test void doesNotTrustChangedRowsOnRetry() throws Exception {
        reject.set(true);
        assertThatThrownBy(() -> listener.consume(record)).isInstanceOf(RuntimeException.class);
        var row = vectors.findByFileMd5(file.getFileMd5()).get(0);
        row.setTextContent("changed");
        vectors.save(row);
        assertThatThrownBy(() -> listener.consume(record)).isInstanceOf(RuntimeException.class);
        verify(es, times(1)).bulk(any(BulkRequest.class));
    }

    @Test void concurrentDeliveryCannotRunSecondWriter() throws Exception {
        var entered = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        doAnswer(i -> {
            entered.countDown();
            if (!proceed.await(10, TimeUnit.SECONDS)) throw new AssertionError("concurrent worker blocked");
            return new EmbeddingClient.EmbeddingUsageResult(List.of(new float[]{1,2}), 7, "v1");
        }).when(embeddings).embedWithUsage(anyList(), anyString(), any());
        var pool = Executors.newSingleThreadExecutor();
        try {
            var first = pool.submit(() -> listener.consume(record));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> listener.consume(record)).isInstanceOf(RuntimeException.class);
            proceed.countDown();
            first.get(10, TimeUnit.SECONDS);
            verify(es, times(1)).bulk(any(BulkRequest.class));
        } finally {
            proceed.countDown();
            pool.shutdownNow();
        }
    }
}
