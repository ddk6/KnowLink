package com.yizhaoqi.smartpai.doctor;

import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.service.UploadService;
import org.apache.commons.codec.digest.DigestUtils;
import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static com.yizhaoqi.smartpai.doctor.DoctorAgent.Tool.*;
import static org.springframework.http.HttpStatus.*;

/** On-demand evidence for a specific investigation. Never grants approval or returns document text. */
@Service
@ConditionalOnProperty(name = "kbdoctor.enabled", havingValue = "true")
public class DoctorContent {
    private static final int MAX_BYTES = 16 * 1024 * 1024, MAX_PAGES = 300, MAX_CHARS = 2_000_000;
    private static final Pattern SPACE = Pattern.compile("[\\p{Z}\\s\\uFEFF]+");
    private final Semaphore slots = new Semaphore(2);
    private final DoctorService service;
    private final DoctorEvidence evidence;
    private final DoctorJournal journal;
    private final UploadService storage;
    private final JdbcTemplate db;

    public DoctorContent(DoctorService service, DoctorEvidence evidence, DoctorJournal journal,
                         UploadService storage, JdbcTemplate db) {
        this.service = service;
        this.evidence = evidence;
        this.journal = journal;
        this.storage = storage;
        this.db = db;
    }

    public enum Finding {
        SOURCE_UNREADABLE, NOT_FOUND_IN_SOURCE_TEXT, PARSED_ARTIFACT_UNAVAILABLE,
        MISSING_FROM_MARKDOWN, MISSING_FROM_CHUNKS, SPLIT_ACROSS_CHUNKS, PRESENT_IN_CHUNK
    }

    public record Result(Finding finding, List<Integer> sourcePages, Boolean markdownMatch,
                         List<Integer> chunkIds) {}

    public Result inspect(UUID jobId, Incident input, String actor) {
        var job = journal.get(jobId.toString());
        if (job.fileId() != input.fileId() || !service.version(input, job.report()).equals(job.version()))
            throw new ResponseStatusException(CONFLICT, "请使用原诊断输入");
        if (normalize(input.expectedText()).isBlank()) throw new ResponseStatusException(BAD_REQUEST, "预期原文不能为空");
        if (!slots.tryAcquire()) throw new ResponseStatusException(TOO_MANY_REQUESTS, "原件核验繁忙");
        try {
            var file = evidence.load(job.fileId());
            var snapshot = snapshot(file, input);
            for (var item : snapshot.entrySet()) {
                Fact prior = job.report().evidence().get(item.getKey());
                if (prior != null && !prior.equals(item.getValue()))
                    throw new ResponseStatusException(CONFLICT, "证据已变化，请重新诊断");
            }
            if (file.getTotalSize() <= 0 || file.getTotalSize() > MAX_BYTES)
                throw new ResponseStatusException(PAYLOAD_TOO_LARGE, "请离线核验原件");
            byte[] bytes;
            try (var stream = storage.getMergedFileStream(file.getFileMd5())) {
                bytes = stream.readNBytes((int) file.getTotalSize() + 1);
            }
            // The existing upload key uses MD5. Also compare the object version and ETag before/after.
            if (bytes.length != file.getTotalSize() || !file.getFileMd5().equalsIgnoreCase(DigestUtils.md5Hex(bytes)))
                throw new ResponseStatusException(CONFLICT, "原件身份不符");
            var rows = evidence.chunks(file);
            if (!snapshot.get(CHUNKS).equals(evidence.parsed(file, input.expectedText(), rows)))
                throw new ResponseStatusException(CONFLICT, "切片版本已变化");
            String md = markdown(file, snapshot.get(CHUNKS));
            Result result = compare(bytes, file.getFileName(), input.expectedText(), md, rows);
            if (!snapshot.equals(snapshot(evidence.load(job.fileId()), input)))
                throw new ResponseStatusException(CONFLICT, "核验期间数据已更新");
            journal.event(job.traceId(), actor, "CONTENT_CHECK", result.finding().name());
            return result;
        } catch (ResponseStatusException e) {
            throw e;
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "核验所需服务暂不可用");
        } finally {
            slots.release();
        }
    }

    private Map<Tool, Fact> snapshot(FileUpload file, Incident input) throws Exception {
        var facts = new EnumMap<Tool, Fact>(Tool.class);
        for (Tool tool : List.of(ACCESS, TASK, SOURCE, CHUNKS)) {
            Fact fact = evidence.read(file, input, tool);
            if (tool == ACCESS && !fact.is("OK")) throw new ResponseStatusException(FORBIDDEN, "权限或缓存需复核");
            if (tool == TASK && !Set.of("DONE","FAILED","DUPLICATE").contains(fact.state())
                    || tool == SOURCE && !fact.is("OK") || tool == CHUNKS && fact.is("AMBIGUOUS"))
                throw new ResponseStatusException(CONFLICT, "文档或切片状态不允许核验");
            facts.put(tool, fact);
        }
        return facts;
    }

    private String markdown(FileUpload file, Fact chunks) {
        if (!"COMPLETED".equals(file.getParseStatus()) || !"MINERU".equalsIgnoreCase(file.getParseMethod())
                || !chunks.reference().matches("[0-9]+/SUCCESS"))
            return null;
        long id = Long.parseLong(chunks.reference().split("/")[0]);
        return db.query("""
                SELECT full_md FROM mineru_parse_result WHERE id=? AND file_md5=? AND parse_status='SUCCESS'
                AND CHAR_LENGTH(full_md)<=?
                """, rs -> rs.next() ? rs.getString(1) : null, id, file.getFileMd5(), MAX_CHARS);
    }

    static Result compare(byte[] bytes, String name, String expected, String markdown, List<DocumentVector> chunks) {
        String needle = normalize(expected);
        if (needle.isEmpty()) throw new IllegalArgumentException("Empty anchor");
        List<String> pages = extract(bytes, name);
        List<Integer> match = new ArrayList<>();
        boolean incomplete = pages.isEmpty();
        for (int i = 0; i < pages.size(); i++) {
            String text = pages.get(i);
            if (text.isEmpty()) incomplete = true;
            if (text.contains(needle)) { match.add(i+1); break; }
            if (i > 0 && spans(pages.get(i-1), text, needle)) { match.add(i); match.add(i+1); break; }
        }
        Boolean mdHit = markdown == null || markdown.isBlank() ? null : normalize(markdown).contains(needle);
        List<Integer> ids = List.of();
        String prev = "";
        int last = -1;
        for (DocumentVector row : chunks) {
            String text = normalize(row.getTextContent());
            int id = row.getChunkId();
            if (text.contains(needle)) { ids = List.of(id); break; }
            if (ids.isEmpty() && id == last + 1 && spans(prev, text, needle)) ids = List.of(last, id);
            last = id;
            prev = text;
        }
        Finding finding;
        if (match.isEmpty()) finding = incomplete ? Finding.SOURCE_UNREADABLE : Finding.NOT_FOUND_IN_SOURCE_TEXT;
        else if (ids.size() == 1) finding = Finding.PRESENT_IN_CHUNK;
        else if (ids.size() == 2) finding = Finding.SPLIT_ACROSS_CHUNKS;
        else if (mdHit == null) finding = Finding.PARSED_ARTIFACT_UNAVAILABLE;
        else finding = mdHit ? Finding.MISSING_FROM_CHUNKS : Finding.MISSING_FROM_MARKDOWN;
        return new Result(finding, List.copyOf(match), mdHit, ids);
    }

    private static boolean spans(String a, String b, String needle) {
        int size = needle.length() - 1;
        return (a.substring(Math.max(0, a.length()-size)) + b.substring(0, Math.min(size, b.length()))).contains(needle);
    }
    private static String normalize(String s) { return SPACE.matcher(s).replaceAll(""); }

    private static List<String> extract(byte[] bytes, String name) {
        if (bytes.length > MAX_BYTES) return List.of();
        String lower = name.toLowerCase(Locale.ROOT);
        try {
            if (lower.endsWith(".txt") || lower.endsWith(".md")) {
                if (bytes.length > MAX_CHARS * 4) return List.of();
                String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
                return text.length() > MAX_CHARS || text.indexOf(0) >= 0 ? List.of() : List.of(normalize(text));
            }
            if (!lower.endsWith(".pdf")) return List.of();
            try (PDDocument pdf = PDDocument.load(new ByteArrayInputStream(bytes),
                    MemoryUsageSetting.setupMixed(8L << 20, 64L << 20))) {
                if (pdf.isEncrypted() || pdf.getNumberOfPages() > MAX_PAGES) return List.of();
                List<String> pages = new ArrayList<>();
                PDFTextStripper text = new PDFTextStripper();
                int left = MAX_CHARS;
                for (int n = 1; n <= pdf.getNumberOfPages(); n++) {
                    if (Thread.currentThread().isInterrupted()) return List.of();
                    text.setStartPage(n);
                    text.setEndPage(n);
                    String page = text.getText(pdf);
                    left -= page.length();
                    if (left < 0) return List.of();
                    pages.add(normalize(page));
                }
                return pages;
            }
        } catch (IOException | RuntimeException malformed) {
            return List.of();
        }
    }
}
