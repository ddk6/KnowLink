package com.yizhaoqi.smartpai.consumer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.doctor.DoctorJournal;
import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.model.FileProcessingTask;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.MinerUParseResult;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.MinerUParseResultRepository;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.*;

@Repository
@RequiredArgsConstructor
@ConditionalOnProperty(name = "kbdoctor.enabled", havingValue = "true")
public class IngestLedger {
    private final DoctorJournal journal;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final FileUploadRepository files;
    private final DocumentVectorRepository vectors;
    private final MinerUParseResultRepository minerResults;

    @PostConstruct
    void init() {
        db.execute("""
            CREATE TABLE IF NOT EXISTS kbdoctor_ingest_attempt (
              trace_id VARCHAR(36) NOT NULL, attempt_no INT NOT NULL, kafka_topic VARCHAR(249) NOT NULL,
              kafka_partition INT NOT NULL, kafka_offset BIGINT NOT NULL, started_ms BIGINT NOT NULL,
              ended_ms BIGINT, stage VARCHAR(20) NOT NULL, outcome VARCHAR(20) NOT NULL,
              error_type VARCHAR(120), parser VARCHAR(20), checkpoint VARCHAR(64), reused BOOLEAN NOT NULL,
              chunks_json LONGTEXT, PRIMARY KEY(trace_id,attempt_no))
            """);
    }

    public record Chunk(int chunkId, Integer page, String esId, Integer status, String errorType) {}
    public record Attempt(int number, String topic, int partition, long offset, long startedMs, Long endedMs,
                          String stage, String outcome, String errorType, String parser, boolean reused, List<Chunk> chunks) {}
    public record Trace(String ingestTraceId, long fileId, List<Attempt> attempts) {}
    record Run(String trace, int number, FileUpload file, String outcome, String checkpoint) {}

    public Trace read(String trace) {
        var ids = db.queryForList("SELECT file_id FROM kbdoctor_ingest WHERE trace_id=?", Long.class, trace);
        if (ids.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var attempts = db.query("SELECT * FROM kbdoctor_ingest_attempt WHERE trace_id=? ORDER BY attempt_no",
                (r,i) -> new Attempt(r.getInt("attempt_no"), r.getString("kafka_topic"), r.getInt("kafka_partition"),
                        r.getLong("kafka_offset"), r.getLong("started_ms"), r.getObject("ended_ms", Long.class),
                        r.getString("stage"), r.getString("outcome"), r.getString("error_type"),
                        r.getString("parser"), r.getBoolean("reused"), decode(r.getString("chunks_json"))), trace);
        return new Trace(trace, ids.get(0), attempts);
    }

    // Serialize claims by the immutable file/trace binding. No network call runs in this transaction.
    @Transactional
    public Run claim(ConsumerRecord<String, FileProcessingTask> record) {
        var task = record.value();
        String trace = UUID.fromString(task.getTraceId()).toString();
        Long id = db.queryForObject("SELECT file_id FROM kbdoctor_ingest WHERE trace_id=? FOR UPDATE", Long.class, trace);
        journal.received(trace);
        int n = db.queryForObject("SELECT attempts FROM kbdoctor_ingest WHERE trace_id=?", Integer.class, trace);
        var f = files.lockForDoctor(id).orElse(null);
        String outcome = "RUNNING";
        String reason = null;
        if (f == null || !Objects.equals(f.getUserId(), task.getUserId()) || !Objects.equals(f.getFileMd5(), task.getFileMd5())
                || !Objects.equals(f.getOrgTag(), task.getOrgTag()) || f.isPublic() != task.isPublic()
                || !Objects.equals(f.getFileName(), task.getFileName()) || !valid(f)) {
            outcome = "BLOCKED";
            reason = "VERSION_OR_SCOPE";
        } else if ("COMPLETED".equals(f.getParseStatus())) {
            outcome = "DUPLICATE";
        } else if ("PROCESSING".equals(f.getParseStatus()) || hasWriter(trace)) {
            outcome = "BLOCKED";
            reason = "ACTIVE_WRITER";
        } else {
            f.setParseStatus("PROCESSING");
        }
        String hash = db.queryForList("""
                SELECT DISTINCT checkpoint FROM kbdoctor_ingest_attempt WHERE trace_id=? AND checkpoint IS NOT NULL
                """, String.class, trace).stream().reduce((a, b) -> {
            throw new IllegalStateException("conflicting checkpoints");
        }).orElse(null);
        long now = System.currentTimeMillis();
        db.update("""
                INSERT INTO kbdoctor_ingest_attempt(trace_id,attempt_no,kafka_topic,kafka_partition,kafka_offset,
                  started_ms,ended_ms,stage,outcome,error_type,reused) VALUES(?,?,?,?,?,?,?,?,?,?,?)
                """, trace, n, record.topic(), record.partition(), record.offset(), now,
                "RUNNING".equals(outcome) ? null : now, "CLAIM", outcome, reason, false);
        return new Run(trace, n, f, outcome, hash);
    }

    private boolean valid(FileUpload file) {
        return file.getStatus() == FileUpload.STATUS_COMPLETED && file.getFileMd5().matches("[a-fA-F0-9]{32}")
                && files.countByFileMd5(file.getFileMd5()) == 1
                && db.queryForObject("SELECT COUNT(*) FROM kbdoctor_job WHERE active_lock IS NOT NULL", Long.class) == 0;
    }

    private boolean hasWriter(String trace) {
        return db.queryForObject("""
                SELECT COUNT(*) FROM kbdoctor_ingest_attempt WHERE trace_id=? AND outcome IN ('RUNNING','COMPLETED')
                """, Long.class, trace) != 0;
    }

    private FileUpload lock(Run run) {
        FileUpload f = files.lockForDoctor(run.file.getId()).orElseThrow();
        FileUpload old = run.file;
        if (!valid(f) || !"PROCESSING".equals(f.getParseStatus()) || !Objects.equals(f.getFileMd5(), old.getFileMd5())
                || !Objects.equals(f.getUserId(), old.getUserId()) || !Objects.equals(f.getOrgTag(), old.getOrgTag())
                || f.isPublic() != old.isPublic() || !Objects.equals(f.getFileName(), old.getFileName())
                || f.getTotalSize() != old.getTotalSize())
            throw new IllegalStateException("document changed during ingestion");
        return f;
    }

    public List<DocumentVector> rows(Run run) {
        return vectors.findByFileMd5AndUserIdOrderByChunkId(run.file.getFileMd5(), run.file.getUserId());
    }

    @Transactional
    public void checkpoint(Run run, String parser, List<DocumentVector> rows, MinerUParseResult miner, String source) {
        FileUpload f = lock(run);
        if (run.checkpoint == null) {
            if (vectors.countByFileMd5(f.getFileMd5()) != 0) throw new IllegalStateException("unowned chunks");
            if (miner != null) minerResults.save(miner);
            vectors.saveAllAndFlush(rows);
        } else if (!run.checkpoint.equals(checkpointHash(source, rows))) {
            throw new IllegalStateException("checkpoint drift");
        }
        String hash = checkpointHash(source, rows);
        if (!hash.equals(checkpointHash(source, rows(run)))) throw new IllegalStateException("persisted chunks changed");
        var chunks = rows.stream().map(v -> new Chunk(v.getChunkId(), v.getPageNumber(), esId(v), null, null)).toList();
        check(db.update("""
                UPDATE kbdoctor_ingest_attempt SET stage='EMBED', parser=?, checkpoint=?, reused=?, chunks_json=?
                WHERE trace_id=? AND attempt_no=? AND outcome='RUNNING'
                """, parser, hash, run.checkpoint != null, encode(chunks), run.trace, run.number));
    }

    static String esId(DocumentVector v) {
        return "kb-" + DigestUtils.sha256Hex(v.getUserId() + "/" + v.getFileMd5() + "/" + v.getChunkId());
    }

    public void stage(Run run, String stage) {
        check(db.update("""
                UPDATE kbdoctor_ingest_attempt SET stage=? WHERE trace_id=? AND attempt_no=? AND outcome='RUNNING'
                """, stage, run.trace, run.number));
    }

    @Transactional
    public void indexing(Run run, List<DocumentVector> rows) {
        lock(run);
        if (!hash(rows).equals(hash(rows(run)))) throw new IllegalStateException("chunks changed before write");
        stage(run, "INDEX");
    }

    @Transactional
    public void finish(Run run, String parser, List<Chunk> results, int tokens, String source, Exception error) {
        boolean completed = error == null;
        if (completed) {
            var f = lock(run);
            String hash = db.queryForObject("""
                    SELECT checkpoint FROM kbdoctor_ingest_attempt WHERE trace_id=? AND attempt_no=?
                    """, String.class, run.trace, run.number);
            if (!checkpointHash(source, rows(run)).equals(hash)) throw new IllegalStateException("chunks changed after write");
            f.setActualEmbeddingTokens((long) tokens);
            f.setActualChunkCount(results.size());
        }
        FileUpload f = files.lockForDoctor(run.file.getId()).orElse(null);
        if (f != null && "PROCESSING".equals(f.getParseStatus()) && Objects.equals(f.getFileMd5(), run.file.getFileMd5())
                && Objects.equals(f.getUserId(), run.file.getUserId())) {
            f.setParseMethod(parser);
            f.setParseStatus(completed ? "COMPLETED" : "FAILED");
            f.setParsedAt(LocalDateTime.now());
        }
        check(db.update("""
                UPDATE kbdoctor_ingest_attempt SET ended_ms=?,outcome=?,error_type=?,parser=?,
                  chunks_json=COALESCE(?,chunks_json) WHERE trace_id=? AND attempt_no=? AND outcome='RUNNING'
                """, System.currentTimeMillis(), completed ? "COMPLETED" : "FAILED",
                completed ? null : error.getClass().getSimpleName(), parser,
                results == null ? null : encode(results), run.trace, run.number));
    }

    private void check(int count) {
        if (count != 1) throw new IllegalStateException("inactive ingest attempt");
    }

    private String checkpointHash(String source, List<DocumentVector> rows) {
        return DigestUtils.sha256Hex(Objects.requireNonNull(source) + "/" + hash(rows));
    }

    private String hash(List<DocumentVector> rows) {
        return DigestUtils.sha256Hex(encode(rows));
    }

    private String encode(Object data) {
        try { return json.writeValueAsString(data); }
        catch (JsonProcessingException e) { throw new IllegalStateException("cannot encode ingest evidence", e); }
    }

    private List<Chunk> decode(String data) {
        if (data == null) return List.of();
        try { return json.readValue(data, new TypeReference<>() {}); }
        catch (JsonProcessingException e) { throw new IllegalStateException("cannot decode ingest evidence", e); }
    }
}
