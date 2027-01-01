package com.yizhaoqi.smartpai.doctor;

import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.MinerUParseResultRepository;
import io.minio.MinioClient;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import jakarta.persistence.EntityManager;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;

@Service
@ConditionalOnProperty(name = "kbdoctor.enabled", havingValue = "true")
public class DoctorEvidence {
    private final FileUploadRepository files;
    private final DocumentVectorRepository vectors;
    private final MinerUParseResultRepository results;
    private final DoctorReplay replay;
    private final DoctorIndex index;
    private final DoctorJournal journal;
    private final MinioClient minio;
    private final EntityManager entities;

    public DoctorEvidence(FileUploadRepository files, DocumentVectorRepository vectors, MinerUParseResultRepository results,
                          DoctorReplay replay, DoctorIndex index, DoctorJournal journal, MinioClient minio, EntityManager entities) {
        this.files = files;
        this.vectors = vectors;
        this.results = results;
        this.replay = replay;
        this.index = index;
        this.journal = journal;
        this.minio = minio;
        this.entities = entities;
    }

    FileUpload load(long id) {
        // 避免 OpenEntityManagerInView 返回审批前的一级缓存。
        entities.clear();
        return files.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    FileUpload locked(long id) {
        entities.clear();
        return files.lockForDoctor(id).orElseThrow();
    }

    List<DocumentVector> chunks(FileUpload file) {
        return vectors.findFirst2001ByFileMd5AndUserIdOrderByChunkId(file.getFileMd5(), file.getUserId());
    }

    Fact read(FileUpload file, Incident input, Tool tool) throws Exception {
        return switch (tool) {
            case ACCESS -> {
                var a = replay.access(file, input.viewerId());
                yield new Fact(!a.allowed() ? "DENIED" : a.cacheStale() ? "STALE" : "OK", 0, a.version(), "");
            }
            case TASK -> task(file);
            case SOURCE -> source(file);
            case CHUNKS -> parsed(file, input.expectedText());
            case INDEX -> {
                var snapshot = index.inspect(file);
                String state = switch (snapshot.fingerprint()) {
                    case "ACL_MISMATCH", "TOO_LARGE" -> "UNSAFE";
                    default -> snapshot.switchable() ? "ALIAS" : "CONCRETE";
                };
                yield new Fact(state, snapshot.chunks(), snapshot.fingerprint(), snapshot.physical());
            }
            case REPLAY -> {
                var r = replay.replay(file, input.viewerId(), input.query(), input.expectedText(), input.controlQuery());
                yield new Fact(r.oldHit() ? "OLD" : r.hit() ? "HIT" : "MISS", r.controlPresent() ? 1 : 0,
                        r.controlPresent() ? r.controlDigest() : "", "");
            }
        };
    }

    private Fact task(FileUpload file) {
        // 历史 MinIO 键和 MinerU 记录仅按 MD5 定位。拒绝歧义，不能选“最新”作为修复目标。
        if (file.getFileMd5() == null || !file.getFileMd5().matches("[a-fA-F0-9]{32}")
                || files.countByFileMd5(file.getFileMd5()) != 1 || file.getFileName() == null)
            return Fact.state("AMBIGUOUS");
        var delivery = journal.delivery(file.getId());
        String phase = Objects.toString(file.getParseStatus(), "PENDING");
        String state = "PENDING";
        if (file.getStatus() == FileUpload.STATUS_COMPLETED) {
            if (phase.equals("COMPLETED")) state = delivery.attempts() > 1 ? "DUPLICATE" : "DONE";
            else if (phase.equals("FAILED")) {
                // Kafka 还可能在重试，不能与消费者争写。存量文件没有投递记录时按最后写入时间判断。
                boolean settled = file.getMergedAt() != null
                        && file.getMergedAt().isBefore(java.time.LocalDateTime.now().minusMinutes(2));
                if (settled && (delivery.start() == 0 || delivery.attempts() >= 5)) state = "FAILED";
            } else if (delivery.start() > 0 && System.currentTimeMillis() - Math.max(delivery.start(), delivery.sent()) > 300_000)
                state = "DELAY";
        }
        String version = DigestUtils.sha256Hex(Arrays.asList(file.getId(), file.getFileMd5(), file.getUserId(),
                file.getFileName(), file.getMergedAt(), file.getStatus(), phase, file.getParseMethod(),
                file.getActualChunkCount(), delivery).toString());
        return new Fact(state, delivery.attempts(), version, delivery.traceId());
    }

    private Fact source(FileUpload file) throws Exception {
        try {
            var stat = minio.statObject(StatObjectArgs.builder().bucket("uploads")
                    .object("merged/" + file.getFileMd5()).build());
            if (stat.size() <= 0 || stat.size() != file.getTotalSize() || stat.etag() == null) return Fact.state("MISSING");
            return new Fact("OK", 1, DigestUtils.sha256Hex(stat.etag() + ":" + stat.size() + ":" + stat.versionId()), "");
        } catch (ErrorResponseException e) {
            if ("NoSuchKey".equals(e.errorResponse().code())) return Fact.state("MISSING");
            throw e;
        }
    }

    private Fact parsed(FileUpload file, String expected) {
        return parsed(file, expected, chunks(file));
    }

    Fact parsed(FileUpload file, String expected, List<DocumentVector> rows) {
        String parse = results.findFirstByFileMd5OrderByIdDesc(file.getFileMd5())
                .map(r -> r.getId() + "/" + ("SUCCESS".equals(r.getParseStatus()) ? "SUCCESS" : "OTHER"))
                .orElse("NO_MINERU_RECORD");
        if (rows.size() > 2000) return Fact.state("AMBIGUOUS");
        Map<Integer, String> texts = new HashMap<>();
        for (DocumentVector row : rows) {
            if (row.getChunkId() == null || row.getTextContent() == null || row.getTextContent().isBlank()
                    || !Objects.equals(row.getOrgTag(), file.getOrgTag()) || row.isPublic() != file.isPublic()
                    || texts.put(row.getChunkId(), row.getTextContent()) != null) return Fact.state("AMBIGUOUS");
        }
        boolean matches = texts.values().stream().anyMatch(t -> t.contains(expected));
        boolean countOk = file.getActualChunkCount() == null || file.getActualChunkCount() == texts.size();
        String state = texts.isEmpty() ? "EMPTY" : matches && countOk ? "OK" : "OMITTED";
        return new Fact(state, texts.size(), DoctorIndex.fingerprint(texts), parse);
    }
}
