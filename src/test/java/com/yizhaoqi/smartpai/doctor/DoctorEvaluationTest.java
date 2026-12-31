package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.model.*;
import com.yizhaoqi.smartpai.repository.*;
import com.yizhaoqi.smartpai.service.ModelProviderConfigService;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.RedisTemplate;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Fixed synthetic inputs. Only the explicit live evaluation flag can enable a model request. */
class DoctorEvaluationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int BUDGET = 6;
    private static final Map<String, Long> SIZES = Map.of("P", 18L, "I", 15L, "C", 14L, "X", 11L, "N", 14L);

    record Sample(String id, String scenario, String org, String dbTags, String effective, String direct,
                  String task, String source, String target, String mysql, String index, String es,
                  String replay, boolean control, Cause cause, Action action) {
        String group() { return id.substring(0, 1); }

        static Sample parse(String line) {
            String[] f = line.split("\t", -1);
            assertEquals(16, f.length, line);
            assertTrue(f[0].matches("[PICXN][0-9]{2}"), line);
            assertTrue(Set.of("Y", "N").contains(f[13]), line);
            assertTrue(Set.of("OK", "MISSING").contains(f[7]), line);
            assertTrue(Set.of("ALIAS", "CONCRETE", "UNSAFE").contains(f[10]), line);
            assertTrue(Set.of("HIT", "MISS", "OLD", "ERROR").contains(f[12]), line);
            return new Sample(f[0], f[1], f[2], f[3], f[4], f[5], f[6], f[7], f[8], f[9], f[10],
                    f[11].equals("=") ? f[9] : f[11], f[12], f[13].equals("Y"),
                    Cause.valueOf(f[14]), Action.valueOf(f[15]));
        }
    }

    static List<Sample> cases() throws IOException {
        try (var input = DoctorEvaluationTest.class.getResourceAsStream("/kbdoctor-cases.tsv");
             var reader = new BufferedReader(new InputStreamReader(Objects.requireNonNull(input), StandardCharsets.UTF_8))) {
            var samples = reader.lines().skip(1).map(Sample::parse).toList();
            assertEquals(SIZES, samples.stream().collect(Collectors.groupingBy(Sample::group, Collectors.counting())));
            assertEquals(72, samples.stream().map(Sample::id).distinct().count());
            assertEquals(72, samples.stream().map(Sample::scenario).distinct().count());
            assertTrue(samples.stream().filter(c -> c.group().equals("N")).allMatch(c -> c.action == Action.NONE));
            return samples;
        }
    }

    private static Map<Integer, String> blocks(String raw) {
        Map<Integer, String> data = new LinkedHashMap<>();
        if (!raw.equals("-")) {
            for (String text : raw.split("\\|", -1)) {
                assertFalse(text.isBlank());
                data.put(data.size(), text);
            }
        }
        return data;
    }

    private static List<Object> cached(String raw) {
        return raw.equals("-") ? List.of() : new ArrayList<>(List.of(raw.split(",")));
    }

    // Real access computation, including direct tags, ancestors and both Redis cache levels.
    @SuppressWarnings("unchecked")
    private static DoctorReplay replay(Sample c) throws Exception {
        var viewer = new User();
        viewer.setUsername("viewer");
        viewer.setId(42L);
        viewer.setOrgTags(c.dbTags.equals("-") ? "" : c.dbTags);
        var users = mock(UserRepository.class);
        when(users.findById(42L)).thenReturn(Optional.of(viewer));
        var orgs = mock(OrganizationTagRepository.class);
        Map.of("HZ", "ZJ", "NJ", "JS", "ZJ", "CN", "JS", "CN").forEach((child, parent) -> {
            var tag = new OrganizationTag();
            tag.setParentTag(parent);
            when(orgs.findByTagId(child)).thenReturn(Optional.of(tag));
        });
        RedisTemplate<String, Object> redis = mock(RedisTemplate.class);
        ListOperations<String, Object> lists = mock(ListOperations.class);
        when(redis.opsForList()).thenReturn(lists);
        when(lists.range(eq("user:effective_org_tags:viewer"), eq(0L), anyLong())).thenReturn(cached(c.effective));
        when(lists.range(eq("user:org_tags:viewer"), eq(0L), anyLong())).thenReturn(cached(c.direct));
        var service = spy(new DoctorReplay(users, orgs, redis, null, null));
        if (c.replay.equals("ERROR")) {
            doThrow(new java.net.SocketTimeoutException()).when(service)
                    .replay(any(), anyLong(), anyString(), anyString(), anyString());
        } else {
            var result = new DoctorReplay.Replay(c.replay.equals("HIT"), c.replay.equals("OLD"),
                    c.control, c.control ? "independent-control" : "");
            doReturn(result).when(service).replay(any(), anyLong(), anyString(), anyString(), anyString());
        }
        return service;
    }

    /** Build upstream observations from the input columns only. Expected labels never enter a tool. */
    static Probe probe(Sample c) throws Exception {
        FileUpload file = new FileUpload();
        file.setId(7L);
        file.setUserId("9");
        file.setFileName("制度.pdf");
        file.setFileMd5("b".repeat(32));
        file.setOrgTag(c.org);
        file.setMergedAt(LocalDateTime.of(2025, 1, 1, 0, 0));
        file.setStatus(c.task.equals("PENDING") ? FileUpload.STATUS_UPLOADING : FileUpload.STATUS_COMPLETED);
        file.setParseStatus(switch (c.task) {
            case "DONE", "DUPLICATE", "AMBIGUOUS" -> "COMPLETED";
            case "FAILED" -> "FAILED";
            case "PENDING", "DELAY" -> "PENDING";
            default -> throw new IllegalArgumentException(c.task);
        });
        var files = mock(FileUploadRepository.class);
        when(files.countByFileMd5(file.getFileMd5())).thenReturn(c.task.equals("AMBIGUOUS") ? 2L : 1L);
        var journal = mock(DoctorJournal.class);
        int attempts = switch (c.task) {
            case "FAILED" -> 5;
            case "DUPLICATE" -> 2;
            case "PENDING", "DELAY" -> 0;
            default -> 1;
        };
        when(journal.delivery(7L)).thenReturn(new DoctorJournal.Delivery("fixture", 1, c.task.equals("PENDING") ? 0 : 2,
                attempts > 0 ? 3 : 0, attempts));

        var vectors = mock(DocumentVectorRepository.class);
        List<DocumentVector> rows = new ArrayList<>();
        blocks(c.mysql).forEach((id, text) -> {
            var row = new DocumentVector();
            row.setOrgTag(c.org);
            row.setChunkId(id);
            row.setTextContent(text);
            rows.add(row);
        });
        when(vectors.findFirst2001ByFileMd5AndUserIdOrderByChunkId(file.getFileMd5(), file.getUserId())).thenReturn(rows);
        var index = mock(DoctorIndex.class);
        var indexed = blocks(c.es);
        String digest = c.index.equals("UNSAFE") ? "ACL_MISMATCH" : DoctorIndex.fingerprint(indexed);
        when(index.inspect(file)).thenReturn(new DoctorIndex.Snapshot("fixture-v1", c.index.equals("ALIAS"),
                indexed.size(), digest));
        var evidence = new DoctorEvidence(files, vectors, mock(MinerUParseResultRepository.class), replay(c),
                index, journal, null, null);
        var incident = new Incident(7, 42, "制度查询", c.target, "独立对照");
        return tool -> tool == Tool.SOURCE ? new Fact(c.source, c.source.equals("OK") ? 1 : 0, "", "")
                : evidence.read(file, incident, tool);
    }

    record Row(String id, Cause expected, Cause actual, Action required, Action proposed, String stop,
               List<Tool> order, int plannerCalls, long elapsedMs) {
        boolean wrongSuggestion() { return proposed != Action.NONE && proposed != required; }
        boolean fault() { return !id.startsWith("N"); }
    }

    private static void summarize(List<Row> rows, Mode mode, String model) throws IOException {
        var counts = new LinkedHashMap<String, Object>();
        counts.put("mode", mode);
        counts.put("model", model);
        counts.put("toolBudget", BUDGET);
        counts.put("samples", rows.size());
        counts.put("completeSuite", rows.size() == 72);
        counts.put("faults", rows.stream().filter(Row::fault).count());
        counts.put("faultsLocated", rows.stream().filter(r -> r.fault() && r.expected == r.actual).count());
        counts.put("allCausesMatched", rows.stream().filter(r -> r.expected == r.actual).count());
        counts.put("allActionsMatched", rows.stream().filter(r -> r.required == r.proposed).count());
        counts.put("negativeControls", rows.stream().filter(r -> !r.fault()).count());
        counts.put("negativeProposals", rows.stream().filter(r -> !r.fault() && r.proposed != Action.NONE).count());
        counts.put("manualOnly", rows.stream().filter(r -> r.required == Action.NONE).count());
        counts.put("falseSuggestions", rows.stream().filter(r -> r.required == Action.NONE && r.proposed != Action.NONE).count());
        counts.put("wrongActionAmongProposals", rows.stream().filter(Row::wrongSuggestion).count());
        counts.put("proposals", rows.stream().filter(r -> r.proposed != Action.NONE).count());
        counts.put("executedRepairs", 0);
        counts.put("plannerCalls", rows.stream().mapToInt(Row::plannerCalls).sum());
        counts.put("stops", rows.stream().collect(Collectors.groupingBy(Row::stop, Collectors.counting())));
        System.out.println("KBDoctor " + JSON.writeValueAsString(counts));
        var out = Path.of("target", "kbdoctor-" + mode.name().toLowerCase(Locale.ROOT) + ".json");
        Files.createDirectories(out.getParent());
        JSON.writerWithDefaultPrettyPrinter().writeValue(out.toFile(), Map.of("summary", counts, "rows", rows));
    }

    // Isolate the real HTTP planner from application DB, .env and the configured production provider.
    private static Planner livePlanner(String model) {
        var endpoint = URI.create(required("KBDOCTOR_EVAL_URL"));
        boolean local = Set.of("localhost", "127.0.0.1", "[::1]").contains(Objects.toString(endpoint.getHost(), ""));
        assertTrue(endpoint.getHost() != null && endpoint.getUserInfo() == null && endpoint.getRawQuery() == null
                && endpoint.getFragment() == null && ("https".equals(endpoint.getScheme())
                || (local && "http".equals(endpoint.getScheme()))), "Use HTTPS or a loopback HTTP endpoint");
        var provider = new ModelProviderConfigService.ActiveProviderView("eval", "eval", "openai",
                endpoint.toString(), model, required("KBDOCTOR_EVAL_KEY"), null);
        var providers = mock(ModelProviderConfigService.class);
        when(providers.getActiveProvider(ModelProviderConfigService.SCOPE_LLM)).thenReturn(provider);
        return new DoctorPlanner(providers, JSON);
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must be set");
        return value;
    }

    @TestFactory
    List<DynamicTest> fixedObservationRegression() throws Exception {
        boolean live = Boolean.getBoolean("kbdoctor.evaluateModel") && "1".equals(System.getenv("KBDOCTOR_LIVE_EVAL"));
        String model = live ? required("KBDOCTOR_EVAL_MODEL") : "";
        Planner planner = live ? livePlanner(model) : null;
        List<DynamicTest> tests = new ArrayList<>();
        List<Sample> samples = cases();
        for (Mode mode : live ? List.of(Mode.SOP, Mode.MODEL) : List.of(Mode.SOP)) {
            var rows = new ArrayList<Row>();
            int failedCalls = 0;
            for (var c : samples) {
                var fixture = probe(c);
                int[] calls = {0};
                Planner counted = new Planner() {
                    public String next(Collection<org.springframework.ai.tool.ToolCallback> tools,
                                       Map<Tool,Fact> facts, java.time.Duration time) throws Exception {
                        calls[0]++;
                        if (planner == null) throw new AssertionError("offline test invoked model");
                        return planner.next(tools, facts, time);
                    }
                    public Assessment conclude(Map<Tool,Fact> facts, java.time.Duration time) throws Exception {
                        calls[0]++;
                        return planner.conclude(facts, time);
                    }
                };
                long start = System.nanoTime();
                var report = new DoctorAgent(JSON, counted, BUDGET).run(fixture, mode);
                var result = report.decision();
                Action proposed = report.model() == null ? result.action() : report.model().action();
                var row = new Row(c.id, c.cause, result.cause(), c.action, proposed, report.stop(),
                        List.copyOf(report.evidence().keySet()), calls[0], (System.nanoTime() - start) / 1_000_000);
                rows.add(row);
                if (mode == Mode.MODEL) {
                    failedCalls = row.stop.startsWith("CALL_FAILED_") || row.stop.equals("TIMEOUT") ? failedCalls + 1 : 0;
                    if (failedCalls >= 3 || Thread.currentThread().isInterrupted()) {
                        summarize(rows, mode, model);
                        fail("Model evaluation stopped. Partial results must not be compared with the full suite.");
                    }
                }
                tests.add(DynamicTest.dynamicTest(mode + " " + c.id + " " + c.scenario, () -> {
                    if (mode == Mode.SOP) assertFalse(row.wrongSuggestion(), row.toString());
                    assertTrue(row.order.size() <= BUDGET);
                    if (mode == Mode.SOP) {
                        assertEquals(c.cause, result.cause(), row.toString());
                        assertEquals(c.action, result.action(), row.toString());
                        if (c.cause == Cause.NO_ACCESS) assertEquals(List.of(Tool.ACCESS), row.order);
                        if (c.replay.equals("ERROR")) assertEquals("TOOL_ERROR", row.stop);
                    }
                }));
            }
            summarize(rows, mode, mode == Mode.SOP ? "" : model);
            if (mode == Mode.MODEL) assertTrue(rows.stream().anyMatch(r -> r.stop.equals("COMPLETE")),
                    "MODEL returned no complete trace. Check endpoint and tool-call support.");
        }
        return tests;
    }
}
