package com.yizhaoqi.smartpai.consumer;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.config.MinerUProperties;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.model.FileProcessingTask;
import com.yizhaoqi.smartpai.model.MinerUParseResult;
import com.yizhaoqi.smartpai.service.MinerUService;
import com.yizhaoqi.smartpai.service.ParseService;
import com.yizhaoqi.smartpai.service.UploadService;
import io.minio.MinioClient;
import io.minio.StatObjectArgs;
import lombok.RequiredArgsConstructor;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;

import static com.yizhaoqi.smartpai.consumer.IngestLedger.*;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "kbdoctor.enabled", havingValue = "true")
public class TrackedIngest {
    private final IngestLedger ledger;
    private final UploadService storage;
    private final MinioClient minio;
    private final ParseService parser;
    private final MinerUService miner;
    private final MinerUProperties options;
    private final EmbeddingClient embeddings;
    private final ElasticsearchClient es;

    private String sourceVersion(Run run) throws Exception {
        var file = run.file();
        var stat = minio.statObject(StatObjectArgs.builder().bucket("uploads")
                .object("merged/" + file.getFileMd5()).build());
        if (stat.size() <= 0 || stat.size() != file.getTotalSize() || stat.etag() == null || stat.etag().isBlank())
            throw new IllegalStateException("merged object unavailable");
        return DigestUtils.sha256Hex(stat.etag() + ":" + stat.size() + ":" + stat.versionId());
    }

    public void process(ConsumerRecord<String, FileProcessingTask> record) {
        Run run = ledger.claim(record);
        if ("DUPLICATE".equals(run.outcome())) return;
        if (!"RUNNING".equals(run.outcome())) throw new IllegalStateException("ingest blocked " + run.trace());
        FileProcessingTask task = record.value();
        String method = run.checkpoint() != null ? run.file().getParseMethod() : options.isEnabled() ? "MINERU" : "TIKA";
        List<Chunk> results = null;
        try {
            ledger.stage(run, "PARSE");
            String sourceVersion = sourceVersion(run);
            var rows = ledger.rows(run);
            MinerUParseResult parsed = null;
            if (run.checkpoint() == null) {
                if (!rows.isEmpty()) throw new IllegalStateException("untracked chunks");
                var source = Files.createTempFile("ingest-", ".bin");
                try {
                    try (var in = storage.getMergedFileStream(task.getFileMd5())) {
                        Files.copy(in, source, StandardCopyOption.REPLACE_EXISTING);
                    }
                    try (var in = Files.newInputStream(source)) {
                        if (Files.size(source) != run.file().getTotalSize()
                                || !DigestUtils.md5Hex(in).equalsIgnoreCase(task.getFileMd5()))
                            throw new IllegalStateException("merged content changed");
                    }
                    if ("MINERU".equals(method)) {
                        try {
                            var result = miner.uploadAndParse(source, task.getFileName(), task.getFileMd5());
                            if (!"SUCCESS".equals(result.getParseStatus()) || result.getChunks() == null || result.getChunks().isEmpty())
                                throw new IllegalStateException("MinerU parse failed");
                            parsed = FileProcessingConsumer.minerResult(task.getFileMd5(), result);
                            for (var chunk : result.getChunks()) rows.add(FileProcessingConsumer.minerVector(task, chunk));
                        } catch (Exception failure) {
                            if (!FileProcessingConsumer.isMinerURelatedError(failure)) throw failure;
                            method = "TIKA";
                            rows.clear();
                            parsed = null;
                        }
                    }
                    if ("TIKA".equals(method)) {
                        try (var in = Files.newInputStream(source)) {
                            parser.parseTo(task.getFileMd5(), in, task.getUserId(), task.getOrgTag(), task.isPublic(), rows::add);
                        }
                    }
                } finally {
                    Files.deleteIfExists(source);
                }
            }
            if (rows.isEmpty()) throw new IllegalStateException("empty parse");
            Set<Integer> ids = new HashSet<>();
            for (var row : rows) {
                if (row.getChunkId() == null || !ids.add(row.getChunkId()) || row.getTextContent() == null
                        || row.getTextContent().isBlank() || !task.getUserId().equals(row.getUserId())
                        || !task.getFileMd5().equals(row.getFileMd5()) || !Objects.equals(task.getOrgTag(), row.getOrgTag())
                        || task.isPublic() != row.isPublic()) throw new IllegalStateException("unsafe chunk set");
            }
            rows.sort(Comparator.comparing(DocumentVector::getChunkId));
            ledger.checkpoint(run, method, rows, parsed, sourceVersion);
            var usage = embeddings.embedWithUsage(rows.stream().map(DocumentVector::getTextContent).toList(),
                    task.getUserId(), EmbeddingClient.UsageType.UPLOAD);
            if (usage.vectors().size() != rows.size()) throw new IllegalStateException("embedding count mismatch");
            var request = new BulkRequest.Builder();
            for (int i = 0; i < rows.size(); i++) {
                var v = rows.get(i);
                var doc = new EsDocument(esId(v), v.getFileMd5(), v.getChunkId(), v.getTextContent(), v.getPageNumber(),
                        v.getAnchorText(), usage.vectors().get(i), usage.modelVersion(), v.getUserId(), v.getOrgTag(),
                        v.isPublic(), v.getSectionPath(), v.getChunkType(), v.isKeyClause(), v.getTokenCount());
                request.operations(o -> o.index(b -> b.index("knowledge_base").id(doc.getId()).document(doc)));
            }
            if (!sourceVersion.equals(sourceVersion(run))) throw new IllegalStateException("source changed before indexing");
            ledger.indexing(run, rows);
            var response = es.bulk(request.build());
            if (response.items().size() != rows.size()) throw new IllegalStateException("incomplete bulk response");
            List<Chunk> items = new ArrayList<>();
            for (int i = 0; i < rows.size(); i++) {
                var item = response.items().get(i);
                var row = rows.get(i);
                if (!esId(row).equals(item.id())) throw new IllegalStateException("unexpected bulk id");
                items.add(new Chunk(row.getChunkId(), row.getPageNumber(), item.id(), item.status(),
                        item.error() == null ? null : item.error().type()));
            }
            results = items;
            if (response.errors() || items.stream().anyMatch(c -> c.errorType() != null || c.status() < 200 || c.status() >= 300))
                throw new IllegalStateException("bulk item failure");
            ledger.finish(run, method, results, usage.totalTokens(), sourceVersion, null);
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            ledger.finish(run, method, results, 0, null, error);
            throw new IllegalStateException("ingest failed trace=" + run.trace() + " attempt=" + run.number(), error);
        }
    }
}
