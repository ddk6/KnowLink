package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static org.springframework.http.HttpStatus.*;

/** SQL 条件更新跨实例抢占。所有状态迁移与审计日志同一事务提交。 */
@Repository
@ConditionalOnProperty(name = "kbdoctor.enabled", havingValue = "true")
public class DoctorJournal {
    static final long APPROVAL_MS = 900_000L;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public DoctorJournal(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    @PostConstruct
    void init() {
        db.execute("""
            CREATE TABLE IF NOT EXISTS kbdoctor_ingest (
              trace_id VARCHAR(36) PRIMARY KEY, file_id BIGINT NOT NULL UNIQUE,
              created_ms BIGINT NOT NULL, sent_ms BIGINT, received_ms BIGINT, attempts INT NOT NULL)
            """);
        db.execute("""
            CREATE TABLE IF NOT EXISTS kbdoctor_job (
              trace_id VARCHAR(36) PRIMARY KEY, file_id BIGINT NOT NULL, created_ms BIGINT NOT NULL,
              version_hash VARCHAR(64) NOT NULL, report_json TEXT NOT NULL, state VARCHAR(32) NOT NULL,
              active_lock INT UNIQUE, action_key VARCHAR(64) UNIQUE, candidate VARCHAR(255))
            """);
        db.execute("""
            CREATE TABLE IF NOT EXISTS kbdoctor_audit (
              id BIGINT AUTO_INCREMENT PRIMARY KEY, trace_id VARCHAR(36) NOT NULL, at_ms BIGINT NOT NULL,
              actor VARCHAR(255) NOT NULL, event_name VARCHAR(40) NOT NULL, detail VARCHAR(500) NOT NULL)
            """);
    }

    public String created(long fileId) {
        String id = UUID.randomUUID().toString();
        db.update("INSERT INTO kbdoctor_ingest(trace_id,file_id,created_ms,attempts) VALUES(?,?,?,0)", id, fileId, now());
        return id;
    }
    public void sent(String traceId) {
        db.update("UPDATE kbdoctor_ingest SET sent_ms=? WHERE trace_id=?", now(), traceId);
    }
    public void received(String traceId) {
        if (traceId != null) db.update("UPDATE kbdoctor_ingest SET attempts=attempts+1, received_ms=? WHERE trace_id=?", now(), traceId);
    }
    record Delivery(String traceId, long start, long sent, long received, int attempts) {}
    Delivery delivery(long fileId) {
        return db.query("SELECT * FROM kbdoctor_ingest WHERE file_id=?", (r, i) ->
                new Delivery(r.getString("trace_id"), r.getLong("created_ms"), r.getLong("sent_ms"),
                        r.getLong("received_ms"), r.getInt("attempts")), fileId)
                .stream().findFirst().orElse(new Delivery("", 0, 0, 0, 0));
    }

    public record Event(long at, String actor, String event, String detail) {}
    public record Job(String traceId, long fileId, long created, String version, Report report, String state,
                      String candidate, List<Event> audit) {}
    public Job get(String traceId) {
        var events = db.query("SELECT * FROM kbdoctor_audit WHERE trace_id=? ORDER BY id", (r, i) ->
                new Event(r.getLong("at_ms"), r.getString("actor"), r.getString("event_name"), r.getString("detail")), traceId);
        return db.query("SELECT * FROM kbdoctor_job WHERE trace_id=?", (r, i) -> new Job(traceId,
                r.getLong("file_id"), r.getLong("created_ms"), r.getString("version_hash"),
                decode(r.getString("report_json")), r.getString("state"), r.getString("candidate"), events), traceId)
                .stream().findFirst().orElseThrow(() -> new ResponseStatusException(NOT_FOUND));
    }

    private Report decode(String data) {
        try { return json.readValue(data, Report.class); }
        catch (JsonProcessingException e) { throw new IllegalStateException("invalid stored report", e); }
    }

    @org.springframework.transaction.annotation.Transactional
    public String record(long fileId, String version, Report report, String actor) {
        String id = UUID.randomUUID().toString();
        String state = report.decision().action() == Action.NONE ? "DIAGNOSED" : "PROPOSED";
        String encoded;
        try { encoded = json.writeValueAsString(report); }
        catch (JsonProcessingException e) { throw new IllegalStateException("cannot serialize evidence", e); }
        db.update("INSERT INTO kbdoctor_job(trace_id,file_id,created_ms,version_hash,report_json,state) VALUES(?,?,?,?,?,?)",
                id, fileId, now(), version, encoded, state);
        event(id, actor, state, report.decision().cause() + " " + report.decision().action());
        return id;
    }

    @org.springframework.transaction.annotation.Transactional
    public void claim(String id, String actor, String key) {
        try {
            int changed = db.update("""
                    UPDATE kbdoctor_job SET active_lock=1, action_key=?, state='RUNNING'
                    WHERE trace_id=? AND state='PROPOSED' AND created_ms>=?
                    """, key, id, now() - APPROVAL_MS);
            if (changed != 1) throw new ResponseStatusException(CONFLICT, "审批已消费或已过期");
            event(id, actor, "APPROVED", "执行已确认的动作，独占知识库切换");
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(CONFLICT, "已有修复正在执行或该文档版本已经处理");
        }
    }

    @org.springframework.transaction.annotation.Transactional
    public void switched(String id, String actor, String candidate) {
        if (db.update("UPDATE kbdoctor_job SET candidate=? WHERE trace_id=? AND state='RUNNING'", candidate, id) != 1)
            throw new IllegalStateException("job not active");
        event(id, actor, "SWITCHED", candidate);
    }

    @org.springframework.transaction.annotation.Transactional
    public void finish(String id, String actor, String state, String detail) {
        // 结果不确定时保留锁，禁止盲重试。可确认未生效或已回切时允许重新发起诊断。
        boolean hold = state.equals("REVIEW");
        boolean retain = hold || state.equals("VERIFIED");
        if (db.update("""
                UPDATE kbdoctor_job SET state=?, active_lock=CASE WHEN ? THEN 1 ELSE NULL END,
                action_key=CASE WHEN ? THEN action_key ELSE NULL END
                WHERE trace_id=? AND state='RUNNING'
                """, state, hold, retain, id) != 1) throw new IllegalStateException("job not active");
        event(id, actor, state, detail);
    }

    @org.springframework.transaction.annotation.Transactional
    public void reject(String id, String actor) {
        if (db.update("UPDATE kbdoctor_job SET state='REJECTED' WHERE trace_id=? AND state='PROPOSED'", id) != 1)
            throw new ResponseStatusException(CONFLICT);
        event(id, actor, "REJECTED", "审批拒绝");
    }

    // active_lock=1 为全库唯一占用位。只读检查，不凭运行时长自动清锁。
    public List<Job> activeRepairs() {
        return db.queryForList("SELECT trace_id FROM kbdoctor_job WHERE active_lock=1 AND state IN ('RUNNING','REVIEW')",
                String.class).stream().map(this::get)
                .filter(j -> List.of("RUNNING","REVIEW").contains(j.state())).toList();
    }

    void event(String id, String actor, String name, String detail) {
        db.update("INSERT INTO kbdoctor_audit(trace_id,at_ms,actor,event_name,detail) VALUES(?,?,?,?,?)",
                id, now(), actor, name, detail);
    }
    private static long now() { return Instant.now().toEpochMilli(); }
}
