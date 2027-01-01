package com.yizhaoqi.smartpai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.config.MinerUProperties;
import com.yizhaoqi.smartpai.service.MinerUService.TextChunk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MinerUStructureTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final MinerUService service = new MinerUService(new MinerUProperties(), mapper, null);

    private Map<String, Object> block(String type, Object content) {
        return Map.of("type", type, "content", content);
    }

    private Object paragraph(String text) {
        return block("paragraph", Map.of("paragraph_content", List.of(Map.of("content", text))));
    }

    private Object title(String text, int level) {
        return block("title", Map.of("level", level, "title_content", List.of(Map.of("content", text))));
    }

    private List<TextChunk> parse(Object... pages) throws Exception {
        return service.parseMarkdownWithStructure(mapper.writeValueAsString(pages), "备用文本");
    }

    @Test
    void mergesOnlyTheOpenClauseAcrossAdjacentPagesAndKeepsEveryInlineSpan() throws Exception {
        var chunks = parse(
                List.of(paragraph("适用范围。"), paragraph("第十二条 在上海出差的员工，"), block("page_footer", "第1页")),
                List.of(block("page_header", "差旅办法"), block("paragraph", Map.of("paragraph_content",
                        List.of(Map.of("content", "住宿每晚限额"), Map.of("content", "500"), Map.of("content", "元。")))),
                        paragraph("第十三条 交通费另计。")));
        assertThat(chunks).extracting(TextChunk::getContent)
                .containsExactly("适用范围。", "第十二条 在上海出差的员工，住宿每晚限额500元。", "第十三条 交通费另计。");
        assertThat(chunks).extracting(TextChunk::getPageNumber).containsExactly(1, 1, 2);
        assertThat(chunks).extracting(TextChunk::getEndPageNumber).containsExactly(1, 2, 2);
        assertThat(chunks.get(1).getPrevChunkId()).isEqualTo("0");
        assertThat(chunks.get(1).getNextChunkId()).isEqualTo("2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"第十三条 交通费另计。", "（二）住宿费", "2. 报销材料", "3.2 火车票", "一、适用范围"})
    void aNewClauseOrItemIsABoundary(String next) throws Exception {
        var chunks = parse(List.of(paragraph("第十二条 限额见附件，")), List.of(paragraph(next)));
        assertThat(chunks).extracting(TextChunk::getContent).containsExactly("第十二条 限额见附件，", next);
    }

    @Test
    void closedClausesUnknownBlocksAndPageGapsAreBoundaries() throws Exception {
        var first = paragraph("第九条 经批准后，");
        var next = paragraph("可以报销。");
        assertThat(parse(List.of(paragraph("第九条 适用于上海。")), List.of(next))).hasSize(2);
        assertThat(parse(List.of(first), List.of(), List.of(next))).extracting(TextChunk::getPageNumber).containsExactly(1, 3);
        assertThat(parse(List.of(first), List.of(block("image", Map.of()), next))).hasSize(2);
        assertThat(parse(List.of(first), List.of(title("附件", 1), next))).hasSize(2);
        assertThat(parse(List.of(paragraph("会议通知")), List.of(paragraph("内部资料")))).hasSize(2);
    }

    @Test
    void splitsWithinTheSourcePageAndResetsSiblings() throws Exception {
        var chunks = parse(List.of(), List.of(title("差旅", 1), title("住宿", 2),
                paragraph("经批准的住宿费用。".repeat(200)), title("交通", 2), paragraph("高铁二等座。")));
        assertThat(chunks.size()).isGreaterThan(2);
        assertThat(chunks).extracting(TextChunk::getPageNumber).containsOnly(2);
        assertThat(chunks.get(chunks.size() - 1).getSectionPath()).isEqualTo("差旅 > 交通");
    }

    @Test
    void repeatsOnlyTheImmediateListLeadAndHandlesInlineItems() throws Exception {
        var items = List.of(Map.of("content", "无发票的费用".repeat(115)), Map.of("content", "未批准的费用".repeat(115)));
        var chunks = parse(List.of(paragraph("办理说明。"), paragraph("下列费用不予报销："),
                block("list", Map.of("list_items", items))));
        assertThat(chunks).extracting(TextChunk::getChunkType).containsExactly("text", "list", "list");
        assertThat(chunks.subList(1, 3)).allSatisfy(c -> {
            assertThat(c.getContent()).startsWith("下列费用不予报销：\n").doesNotContain("办理说明");
            assertThat(c.getPageNumber()).isOne();
        });
        var explicit = Map.of("type", "list", "lead", "允许：", "content", Map.of("list_items", List.of("机票", "车票")));
        assertThat(parse(List.of(paragraph("说明："), explicit))).extracting(TextChunk::getContent)
                .containsExactly("说明：", "允许：\n机票\n车票");
    }

    @Test
    void aDataRowIsNeverReusedAsAHeaderWhenThereIsNoCaption() throws Exception {
        String table = "<table><tr><td>地区</td><td>住宿标准</td></tr>"
                + "<tr><td>上海</td><td>500</td></tr>"
                + "<tr><td>北京</td><td>600元每晚</td></tr>".repeat(90) + "</table>";
        var chunks = parse(List.of(block("table", Map.of("html", table))));
        assertThat(chunks.size()).isGreaterThan(1);
        assertThat(chunks).allSatisfy(c -> {
            assertThat(c.getContent()).startsWith("地区 | 住宿标准\n");
            assertThat(c.getPageNumber()).isOne();
        });
        assertThat(chunks.stream().filter(c -> c.getContent().contains("上海"))).hasSize(1);
    }

    @Test
    void keepsMultiRowTableHeadersAndDoesNotDuplicateCaption() throws Exception {
        String table = "<table><thead><tr><th>地区</th><th>住宿</th></tr><tr><th>城市</th><th>元/晚</th></tr></thead>"
                + "<tr><td>上海</td><td>500元每晚</td></tr>".repeat(90) + "</table>";
        var chunks = parse(List.of(block("table", Map.of("html", table, "table_caption", List.of("报销上限")))));
        assertThat(chunks.size()).isGreaterThan(1);
        assertThat(chunks).allSatisfy(c -> assertThat(c.getContent())
                .startsWith("【报销上限】\n地区 | 住宿\n城市 | 元/晚\n").containsOnlyOnce("报销上限"));
    }

    @Test
    void imageCaptionsCanMixObjectAndStringSpans() throws Exception {
        var chunks = parse(List.of(block("image", Map.of("image_caption", List.of(Map.of("content", "图一"), "住宿标准")))));
        assertThat(chunks).extracting(TextChunk::getContent).containsExactly("[图片] 图一住宿标准");
    }

    @Test
    void expandsSpansWithoutShiftingBlankCells() {
        var table = MinerUTable.parse("<table><tr><th colspan='2'>住宿</th><th>元</th></tr>"
                + "<tr><td rowspan='2'>上海</td><td>一档</td><td>500</td></tr>"
                + "<tr><td></td><td>400</td></tr></table>");
        assertThat(table.header()).isEqualTo("住宿 | 住宿 | 元");
        assertThat(table.rows()).containsExactly("上海 | 一档 | 500", "上海 |  | 400");
    }

    @Test
    void markdownFallbackStillHandlesLegacyInput() {
        assertThat(service.parseMarkdownWithStructure("[{}]", "# 范围\n适用全体员工。"))
                .extracting(TextChunk::getContent).containsExactly("# 范围\n适用全体员工。");
    }
}
