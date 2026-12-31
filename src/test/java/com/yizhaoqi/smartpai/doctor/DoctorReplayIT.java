package com.yizhaoqi.smartpai.doctor;

import co.elastic.clients.elasticsearch._types.Refresh;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.OrganizationTagRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.RedisTemplate;

import java.util.List;
import java.util.Optional;

import static com.yizhaoqi.smartpai.doctor.DoctorReplayTest.chunk;
import static com.yizhaoqi.smartpai.doctor.DoctorReplayTest.file;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** mvn -Dtest=DoctorReplayIT test。真实临时 ES + 标准分词，数据库和权限缓存使用固定替身。 */
@ExtendWith(MockitoExtension.class)
class DoctorReplayIT {
    @Mock UserRepository users;
    @Mock OrganizationTagRepository tags;
    @Mock RedisTemplate<String, Object> redis;
    @Mock ListOperations<String, Object> lists;
    @Mock FileUploadRepository files;

    @Test
    void oldVersionOutranksNewAndStaleCacheCannotExposeOtherDepartments() throws Exception {
        var viewer = new User();
        viewer.setUsername("alice");
        viewer.setOrgTags("dept");
        when(users.findById(7L)).thenReturn(Optional.of(viewer));
        when(redis.opsForList()).thenReturn(lists);
        when(lists.range(eq("user:effective_org_tags:alice"), eq(0L), anyLong()))
                .thenReturn(List.of("dept", "revoked"));

        var old = file(1, "9", "old", "policy.pdf");
        var target = file(2, "9", "new", "policy.pdf");
        var other = file(3, "8", "hidden", "policy.pdf");
        other.setOrgTag("revoked");
        var control = file(4, "8", "guide", "guide.pdf");
        control.setOrgTag("other");
        control.setPublic(true);
        // 若查出 revoked 的分块，回查元数据会直接报错。
        when(files.findByFileMd5In(anyList())).thenReturn(List.of(old, target, control));

        DoctorIndexIT.withElasticsearch(es -> {
            String index = "knowledge_base";
            var replay = new DoctorReplay(users, tags, redis, files, es);
            es.indices().create(c -> c.index(index).settings(s -> s.numberOfReplicas("0"))
                    .mappings(m -> m.properties("fileMd5", p -> p.keyword(k -> k))
                            .properties("userId", p -> p.keyword(k -> k))
                            .properties("orgTag", p -> p.keyword(k -> k))
                            .properties("chunkId", p -> p.integer(i -> i))
                            .properties("isPublic", p -> p.boolean_(b -> b))
                            .properties("textContent", p -> p.text(t -> t))));
            es.index(i -> i.index(index).id("old").document(chunk(old, "travel policy")));
            es.index(i -> i.index(index).id("new").document(chunk(target, "travel policy now pays 80 per day")));
            es.index(i -> i.index(index).id("other").document(chunk(other, "travel policy")));
            es.index(i -> i.index(index).id("control").document(chunk(control, "leave policy applies"))
                    .refresh(Refresh.True));

            var before = replay.replay(target, 7, "travel policy", "80 per day", "leave policy");
            assertTrue(before.hit());
            assertTrue(before.oldHit());
            assertTrue(before.controlPresent());
            es.delete(d -> d.index(index).id("old").refresh(Refresh.True));
            var after = replay.replay(target, 7, "travel policy", "80 per day", "leave policy");
            assertTrue(after.hit());
            assertFalse(after.oldHit());
            assertEquals(before.controlDigest(), after.controlDigest());
            assertFalse(replay.replay(target, 7, "travel pays", "80 per day", "leave policy").hit());
        });
    }
}
