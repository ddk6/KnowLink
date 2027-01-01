package com.yizhaoqi.smartpai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.config.MinerUProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class MinerUImageDescriberTest {
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII=");
    private final ObjectMapper mapper = new ObjectMapper();
    private final MinerUService service = new MinerUService(new MinerUProperties(), mapper, null);
    @TempDir Path temp;

    private Path archive() throws Exception {
        Path zip = temp.resolve("result.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (int i = 1; i <= 7; i++) {
                out.putNextEntry(new ZipEntry("images/" + i + ".png"));
                out.write(i == 6 ? new byte[1_048_577] : i == 7 ? new byte[10] : PNG);
                out.closeEntry();
            }
        }
        return zip;
    }

    private Object image(String path, String caption) {
        return Map.of("type", "image", "content", Map.of("image_caption", List.of(caption), "img_path", path));
    }

    @Test
    void usesProvidedCaptionFirstAndGeneratesOncePerMissingImage() throws Exception {
        var zip = archive();
        String json = mapper.writeValueAsString(List.of(List.of(image("images/1.png", "原图注"),
                image("images/2.png", ""), image("images/2.png", ""))));
        assertThat(service.parseMarkdownWithStructure(json, "", zip)).extracting(MinerUService.TextChunk::getContent)
                .containsExactly("[图片] 原图注");
        var calls = new AtomicInteger();
        service.setImageDescriber(new MinerUImageDescriber(data -> {
            assertThat(data).startsWith("data:image/png;base64,");
            calls.incrementAndGet();
            return "柱状图";
        }));
        assertThat(service.parseMarkdownWithStructure(json, "", zip)).extracting(MinerUService.TextChunk::getContent)
                .containsExactly("[图片] 原图注", "[图片·模型补述] 柱状图", "[图片·模型补述] 柱状图");
        assertThat(calls).hasValue(1);
    }

    @Test
    void rejectsForeignPathsOversizedAndFakeImages() throws Exception {
        var describe = new MinerUImageDescriber(data -> { throw new AssertionError("不可外发"); }).forArchive(archive());
        for (String path : List.of("https://example.invalid/1.png", "../images/1.png", "images/../1.png",
                "C:\\images\\1.png", "/images/1.png", "images/6.png", "images/7.png", "images/missing.png")) {
            assertThat(describe.apply(mapper.createObjectNode().put("img_path", path))).isEmpty();
        }
    }

    @Test
    void capsAttemptsCachesFailuresAndKeepsNearbyText() throws Exception {
        var calls = new AtomicInteger();
        service.setImageDescriber(new MinerUImageDescriber(data -> {
            calls.incrementAndGet();
            throw new IllegalStateException("simulated timeout");
        }));
        var page = new java.util.ArrayList<>();
        page.add(image("images/1.png", ""));
        for (int i = 1; i <= 5; i++) page.add(image("images/" + i + ".png", ""));
        page.add(Map.of("type", "paragraph", "content", Map.of("paragraph_content", List.of("仍可检索。"))));
        var chunks = service.parseMarkdownWithStructure(mapper.writeValueAsString(List.of(page)), "", archive());
        assertThat(chunks).extracting(MinerUService.TextChunk::getContent).containsExactly("仍可检索。");
        assertThat(calls).hasValue(4);
    }
}
