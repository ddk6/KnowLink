package com.yizhaoqi.smartpai.doctor;

import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.model.FileUpload;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DoctorIndexTest {
    @Test
    void fingerprintBindsIdsAndTextIndependentlyOfOrder() {
        var chunks = new LinkedHashMap<Integer, String>();
        chunks.put(2, "乙");
        chunks.put(1, "甲");
        String original = DoctorIndex.fingerprint(chunks);
        assertThat(original).isEqualTo(DoctorIndex.fingerprint(Map.of(1, "甲", 2, "乙")))
                .isNotEqualTo(DoctorIndex.fingerprint(Map.of(1, "乙", 2, "甲")))
                .isNotEqualTo(DoctorIndex.fingerprint(Map.of(1, "甲乙")))
                .isNotEqualTo(DoctorIndex.fingerprint(Map.of(1, "甲", 2, "丙")));
    }

    @Test
    void rejectsEmptyDuplicateOrUnauthorizedReplacementsBeforeWriting() {
        FileUpload file = file();
        var doc = doc("first", "1", 1, "正文");
        assertThat(DoctorIndex.validate(file, List.of(doc))).isEqualTo(DoctorIndex.fingerprint(Map.of(1, "正文")));
        assertThatThrownBy(() -> DoctorIndex.validate(file, List.of())).isInstanceOf(IllegalStateException.class);
        for (var other : List.of(doc("second", "1", 1, "重复块"), doc("first", "1", 2, "重复 ID"),
                doc("second", "2", 2, "其他用户"))) {
            assertThatThrownBy(() -> DoctorIndex.validate(file, List.of(doc, other)))
                    .isInstanceOf(IllegalStateException.class);
        }
        doc.setPublic(true);
        assertThatThrownBy(() -> DoctorIndex.validate(file, List.of(doc))).hasMessageContaining("权限");
    }

    static FileUpload file() {
        FileUpload file = new FileUpload();
        file.setUserId("1");
        file.setFileMd5("a".repeat(32));
        file.setOrgTag("finance");
        return file;
    }

    static EsDocument doc(String id, String owner, int chunk, String body) {
        return new EsDocument(id, "a".repeat(32), chunk, body, 1, "条款",
                new float[]{0.5f, 0.5f}, "test-model", owner, "finance", false);
    }
}
