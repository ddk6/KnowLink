package com.yizhaoqi.smartpai.doctor;

import com.yizhaoqi.smartpai.model.DocumentVector;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.List;

import static com.yizhaoqi.smartpai.doctor.DoctorContent.*;
import static org.assertj.core.api.Assertions.*;

class DoctorContentTest {
    static DocumentVector chunk(int id, String text) {
        DocumentVector v = new DocumentVector();
        v.setChunkId(id);
        v.setTextContent(text);
        return v;
    }
    static byte[] pdf(String... pages) throws Exception {
        try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
            for (String text : pages) {
                PDPage page = new PDPage();
                doc.addPage(page);
                if (text.isEmpty()) continue;
                try (var stream = new PDPageContentStream(doc, page)) {
                    stream.beginText();
                    stream.setFont(PDType1Font.HELVETICA, 12);
                    stream.newLineAtOffset(20, 680);
                    stream.showText(text);
                    stream.endText();
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test void traceAcrossPdfPagesAndAdjacentChunksWithoutExposingText() throws Exception {
        var raw = pdf("policy", "annual limit", "600 CNY");
        var result = compare(raw, "policy.pdf", "limit 600", "annual limit 600 CNY",
                List.of(chunk(9,"annual limit"), chunk(10,"600 CNY")));
        assertThat(result.finding()).isEqualTo(Finding.SPLIT_ACROSS_CHUNKS);
        assertThat(result.sourcePages()).containsExactly(2,3);
        assertThat(result.chunkIds()).containsExactly(9,10);
        assertThat(result.toString()).doesNotContain("limit","CNY");
    }
    @Test void noFalsePositiveAcrossMissingChunkOrFromWhitespaceOnly() throws Exception {
        var r = compare(pdf("limit 600"),"claim.pdf","limit 600","limit 600",
                List.of(chunk(2,"limit"),chunk(4,"600")));
        assertThat(r.finding()).isEqualTo(Finding.MISSING_FROM_CHUNKS);
        assertThat(compare("报销  600 元".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                "制度.txt","报销600元",null,List.of(chunk(1,"报销\n600 元"))).finding())
                .isEqualTo(Finding.PRESENT_IN_CHUNK);
        assertThatThrownBy(()->compare(new byte[0],"a.txt"," \t ",null,List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test void separateWrongExpectationMissingExtractionAndUnavailableSources() throws Exception {
        assertThat(compare(pdf("limit 400"),"a.pdf","limit 600","limit 400",List.of()).finding())
                .isEqualTo(Finding.NOT_FOUND_IN_SOURCE_TEXT);
        assertThat(compare(pdf("limit 600"),"a.pdf","limit 600","other",List.of()).finding())
                .isEqualTo(Finding.MISSING_FROM_MARKDOWN);
        assertThat(compare(pdf("limit 600"),"a.pdf","limit 600",null,List.of()).finding())
                .isEqualTo(Finding.PARSED_ARTIFACT_UNAVAILABLE);
        for(byte[] input : List.of(pdf(""),pdf("", "unrelated"),new byte[]{1,2,3})) {
            assertThat(compare(input,"x.pdf","target",null,List.of()).finding()).isEqualTo(Finding.SOURCE_UNREADABLE);
        }
    }
}
