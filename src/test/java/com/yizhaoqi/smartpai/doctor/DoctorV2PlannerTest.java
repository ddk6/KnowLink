package com.yizhaoqi.smartpai.doctor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.yizhaoqi.smartpai.service.ModelProviderConfigService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static com.yizhaoqi.smartpai.doctor.DoctorAgent.*;
import static com.yizhaoqi.smartpai.doctor.DoctorAgent.Tool.*;
import static com.yizhaoqi.smartpai.doctor.DoctorV2.*;
import static com.yizhaoqi.smartpai.doctor.DoctorV2Planner.FLASH;
import static com.yizhaoqi.smartpai.doctor.DoctorV2Planner.PRO;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Local HTTP fixtures only. Never read credentials, configure the app, or contact a provider. */
class DoctorV2PlannerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration LEFT = Duration.ofSeconds(15);
    private static final String ABSTAIN = "{\"move\":\"ABSTAIN\",\"claims\":[],\"action\":\"NONE\"}";
    private static final String STEP = ABSTAIN.replace("ABSTAIN", "CHUNKS");
    private static final String END = """
            {"move":"FINISH","claims":[{"cause":"CACHE_STALE","evidence":{"ACCESS":"STALE"}},
            {"cause":"SOURCE_MISSING","evidence":{"SOURCE":"MISSING"}}],"action":"NONE"}""";
    private static final Context CTX = new Context(Map.of(ACCESS, new Observation("STALE",0,1),
            TASK, new Observation("DONE",1,1), SOURCE, new Observation("MISSING",0,1)), null,
            Map.of(CHUNKS,2), 1, 2, false);
    private static final Symptoms REPORTED = new Symptoms(Scope.TEAM,Answer.YES,Answer.YES,Missing.PARTIAL,Answer.NO);
    private final Queue<JsonNode> requests = new ConcurrentLinkedQueue<>();
    private final Queue<byte[]> responses = new ConcurrentLinkedQueue<>();
    private HttpServer server;
    private String endpoint;

    @BeforeEach void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0), 0);
        server.createContext("/chat/completions", exchange -> {
            try (exchange) {
                if (exchange.getRequestHeaders().containsKey("Authorization")) {
                    exchange.sendResponseHeaders(403,-1);
                    return;
                }
                requests.add(JSON.readTree(exchange.getRequestBody()));
                byte[] response = responses.poll();
                if (response == null) {
                    exchange.sendResponseHeaders(503,-1);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(200,response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach void stop() { server.stop(0); }

    private DoctorV2Planner planner(String model, boolean thinking, DoctorV2Paid meter) {
        var providers = mock(ModelProviderConfigService.class);
        when(providers.getActiveProvider(ModelProviderConfigService.SCOPE_LLM)).thenReturn(
                new ModelProviderConfigService.ActiveProviderView("test","test","openai",endpoint,model,null,null));
        return new DoctorV2Planner(providers, JSON, thinking, meter);
    }

    private void answer(String model, String content, String finish, long thought) throws IOException {
        var message = Map.of("role","assistant","content",content,"reasoning_content","never-forward-this");
        responses.add(JSON.writeValueAsBytes(Map.of("model",model,"usage",usage(thought),
                "choices",List.of(Map.of("message",message,"finish_reason",finish)))));
    }

    private static JsonNode usage(long thought) {
        return JSON.valueToTree(Map.of("prompt_tokens",100, "completion_tokens",30,"total_tokens",130,
                "completion_tokens_details",Map.of("reasoning_tokens",thought)));
    }

    @Test void flashSelectsOneReadAndCanFinishWithTwoIndependentCauses() throws Exception {
        var meter = new DoctorV2Paid(FLASH,false,2,10000,30000);
        var planner = planner(FLASH,false,meter);
        answer(FLASH,STEP,"stop",0);
        answer(FLASH,END,"stop",0);
        assertEquals(new Pick("CHUNKS",List.of(),Action.NONE),planner.choose(CTX,LEFT));
        var done = planner.choose(CTX,LEFT);
        assertEquals(List.of(Cause.CACHE_STALE,Cause.SOURCE_MISSING),done.claims().stream().map(Claim::cause).toList());
        assertEquals(Map.of(SOURCE,"MISSING"),done.claims().get(1).evidence());
        for (JsonNode body : requests) {
            assertEquals("disabled",body.at("/thinking/type").textValue());
            assertEquals("json_object",body.at("/response_format/type").textValue());
            assertEquals(512,body.path("max_tokens").intValue());
            assertFalse(body.has("tools") || body.has("reasoning_effort") || body.toString().contains("never-forward-this"));
            JsonNode context = JSON.readTree(body.at("/messages/1/content").textValue());
            assertEquals(2,context.at("/available/CHUNKS").intValue());
            assertEquals("STALE",context.at("/observed/ACCESS/state").textValue());
            assertFalse(context.has("sameContent"));
            assertEquals(JSON.valueToTree(Symptoms.UNKNOWN),context.get("symptoms"));
        }
        assertEquals(2,requests.size());
        assertEquals(880L,meter.summary().get("estimatedMicros"));
        assertEquals(2,meter.takeTrace().size());
        assertTrue(meter.takeTrace().isEmpty());
        assertThrows(IllegalStateException.class,()->planner.choose(CTX,LEFT));
        assertEquals(2,requests.size());
    }

    @Test void thinkingProBillsReasoningOnlyOnceAndSupportsTerminalDecisionWithNoToolBudget() throws Exception {
        var meter = new DoctorV2Paid(PRO,true,1,6144,92160);
        var planner = planner(PRO,true,meter);
        answer(PRO,ABSTAIN,"stop",20);
        var exhausted = new Context(CTX.observed(),null,Map.of(),0,0,false);
        assertEquals("ABSTAIN",planner.choose(exhausted,LEFT).move());
        JsonNode body = requests.remove();
        assertEquals("enabled",body.at("/thinking/type").textValue());
        assertEquals("low",body.path("reasoning_effort").textValue());
        assertEquals(2048,body.path("max_tokens").intValue());
        assertFalse(body.has("temperature"));
        assertEquals(List.of(new DoctorV2Paid.Usage(PRO,100,30,20,1710)),meter.takeTrace());
        assertEquals(0L,meter.summary().get("reservedMicros"));
        assertFalse(meter.halted());
    }

    @Test void invalidProtocolIsRejectedEvenWhenServiceReportsStop() throws Exception {
        var planner = planner(FLASH,false,null);
        for (String invalid : List.of("  ", STEP.replace("CHUNKS","INDEX"), STEP.replace("NONE","REINDEX"),
                STEP.replace("[]","[null]"), ABSTAIN.replace("{","{\"other\":0,"),
                ABSTAIN.replace("{","{\"move\":\"FINISH\","), ABSTAIN + "{}",
                END.replace("STALE\"}","OK\"}"), END.replace("SOURCE\"","INDEX\""),
                END.replace("SOURCE_MISSING","CACHE_STALE"), END.replace("SOURCE_MISSING","COMBINED"),
                END.replace("SOURCE_MISSING","INVALID"), END.replace("\"NONE\"","0"),
                ABSTAIN.replace("ABSTAIN","FINISH"))) {
            answer(FLASH,invalid,"stop",0);
            assertThrows(Exception.class,()->planner.choose(CTX,LEFT),invalid);
        }
        answer(FLASH,ABSTAIN,"length",0);
        assertThrows(IllegalArgumentException.class,()->planner.choose(CTX,LEFT));
    }

    @Test void serverGateBlocksPrematureRawRepairAndNoPrivateDataIsSent() throws Exception {
        var planner = planner(FLASH,false,null);
        answer(FLASH,STEP,"stop",0);
        answer(FLASH,"""
                {"move":"FINISH","claims":[{"cause":"PARSE_GAP","evidence":{"CHUNKS":"EMPTY"}}],
                 "action":"REPARSE"}""","stop",0);
        var r = new DoctorV2(JSON,planner).run(tool -> new Fact(switch(tool) {
            case ACCESS -> "OK";
            case TASK -> "FAILED";
            case CHUNKS -> "EMPTY";
            default -> throw new AssertionError();
        },0,"private-fingerprint","private-reference"),Strategy.MODEL,Profile.AMPLE);
        assertEquals("BLOCKED",r.stop());
        assertEquals(Action.REPARSE,r.v2().raw());
        assertEquals(Action.NONE,r.decision().action());
        assertEquals(2,requests.size());
        assertFalse(requests.toString().contains("private-"));
    }

    @Test void selfReportsAreFiveHintsOnlyAndAnInventedReferenceKeepsTheRejectedAction() throws Exception {
        var planner = planner(FLASH,false,null);
        for (String field : List.of("olderVisible","REPLAY")) {
            answer(FLASH, """
                    {"move":"FINISH","claims":[{"cause":"OLD_VERSION","evidence":{"%s":"OLD"}}],
                     "action":"REINDEX"}""".formatted(field),"stop",0);
            var r = new DoctorV2(JSON,planner).run(t -> switch (t) {
                case ACCESS -> Fact.state("OK");
                case TASK -> Fact.state("DONE");
                default -> throw new AssertionError("Unexpected read");
            }, Strategy.MODEL, Profile.AMPLE, REPORTED);
            var payload = JSON.readTree(requests.remove().at("/messages/1/content").textValue());
            assertEquals(JSON.readTree("""
                    {"scope":"TEAM","recentUpdate":"YES","olderVisible":"YES","missing":"PARTIAL","peersNormal":"NO"}
                    """),payload.get("symptoms"));
            var fields = new ArrayList<String>();
            payload.get("symptoms").fieldNames().forEachRemaining(fields::add);
            assertEquals(List.of("missing","olderVisible","peersNormal","recentUpdate","scope"),fields);
            assertEquals("{\"attempt\":1,\"count\":0,\"state\":\"OK\"}",payload.at("/observed/ACCESS").toString());
            assertFalse(payload.get("observed").has(field));
            assertEquals("INVALID_EVIDENCE",r.stop());
            assertEquals(Action.REINDEX,r.v2().raw());
            assertTrue(r.v2().claims().isEmpty());
            assertEquals(Action.NONE,r.v2().gate().eligible());
            assertEquals(Action.NONE,r.decision().action());
        }
    }

    @Test void duplicateDeliveryPermitsIndependentChecksAndNeverRepairs() throws Exception {
        var planner = planner(FLASH,false,null);
        answer(FLASH,STEP.replace("CHUNKS","SOURCE"),"stop",0);
        answer(FLASH,"""
                {"move":"FINISH","claims":[{"cause":"DUPLICATE_DELIVERY","evidence":{"TASK":"DUPLICATE"}},
                 {"cause":"SOURCE_MISSING","evidence":{"SOURCE":"MISSING"}}],"action":"REPARSE"}""","stop",0);
        var r = new DoctorV2(JSON,planner).run(t -> switch (t) {
            case ACCESS -> Fact.state("OK");
            case TASK -> new Fact("DUPLICATE",2,"","");
            case SOURCE -> Fact.state("MISSING");
            default -> throw new AssertionError("Unexpected read");
        },Strategy.MODEL,Profile.AMPLE,REPORTED);
        assertEquals(List.of(Cause.DUPLICATE_DELIVERY,Cause.SOURCE_MISSING),
                r.v2().claims().stream().map(Claim::cause).toList());
        assertEquals("BLOCKED",r.stop());
        assertEquals("DUPLICATE",r.v2().gate().reason());
        assertEquals(Action.REPARSE,r.v2().raw());
        assertEquals(Action.NONE,r.decision().action());
    }

    @Test void onlyAnUnambiguousTopLevelEnumCanBeCountedAsARejectedProposal() throws Exception {
        var planner = planner(FLASH,false,null);
        for (String invalid : List.of(STEP.replace("NONE","REPARSE"),
                END.replace("NONE","REPARSE").replace("STALE","OK"),
                "{\"action\":\"REPARSE\",\"claims\":null}")) {
            answer(FLASH,invalid,"stop",0);
            var rejected = assertThrows(InvalidProposal.class,()->planner.choose(CTX,LEFT));
            assertEquals(Action.REPARSE,rejected.raw());
        }
        answer(FLASH,"{\"action\":\"REPARSE\",\"action\":\"REINDEX\"}","stop",0);
        assertThrows(com.fasterxml.jackson.core.JsonProcessingException.class,()->planner.choose(CTX,LEFT));
    }

    @Test void largestEnumSnapshotFitsExistingRequestLimit() throws Exception {
        var planner = planner(PRO,true,null);
        var all = new EnumMap<Tool,Observation>(Tool.class);
        VALID.forEach((tool,states) -> all.put(tool,new Observation(
                states.stream().max(Comparator.comparingInt(String::length)).orElseThrow(),Integer.MAX_VALUE,2)));
        var hints = new Symptoms(Scope.UNKNOWN,Answer.UNKNOWN,Answer.UNKNOWN,Missing.PARTIAL,Answer.UNKNOWN);
        answer(PRO,ABSTAIN,"stop",10);
        planner.choose(new Context(all,false,PRICES,8,20,false,hints),LEFT);
        var bytes = JSON.writeValueAsBytes(requests.remove());
        assertTrue(bytes.length <= 3840,"Request bytes: " + bytes.length);
    }

    @Test void fullSnapshotAndRepeatedTimeoutAreWithinInputAllowance() throws Exception {
        var planner = planner(FLASH,true,null);
        var all = new EnumMap<Tool,Observation>(Tool.class);
        VALID.forEach((tool, states) -> all.put(tool,new Observation(
                states.stream().max(Comparator.comparingInt(String::length)).orElseThrow(),2000,2)));
        all.put(INDEX,new Observation("TIMEOUT",0,1));
        answer(FLASH,STEP.replace("CHUNKS","INDEX"),"stop",10);
        assertEquals("INDEX",planner.choose(new Context(all,false,Map.of(INDEX,3),1,3,true),LEFT).move());
        assertTrue(JSON.readTree(requests.remove().at("/messages/1/content").textValue()).get("conflict").booleanValue());
    }

    @Test void noTransportOnUnknownStateEndpointOrExpiredDeadline() {
        var planner = planner(FLASH,false,null);
        assertThrows(TimeoutException.class,()->planner.choose(CTX,Duration.ZERO));
        var bad = new Context(Map.of(ACCESS,new Observation("private text",0,1)),null,Map.of(),1,2,false);
        assertThrows(IllegalArgumentException.class,()->planner.choose(bad,LEFT));
        endpoint += "/unexpected";
        assertThrows(IllegalArgumentException.class,()->planner(PRO,true,null).choose(CTX,LEFT));
        assertTrue(requests.isEmpty());
    }

    @Test void transportFailureKeepsReservationAndDoesNotRetry() {
        var meter = new DoctorV2Paid(FLASH,true,5,50000,200000);
        var planner = planner(FLASH,true,meter);
        assertThrows(Exception.class,()->planner.choose(CTX,LEFT));
        assertTrue(meter.halted());
        assertEquals(24576L,meter.summary().get("reservedMicros"));
        assertEquals(6144L,meter.summary().get("reservedTokens"));
        assertThrows(IllegalStateException.class,()->planner.choose(CTX,LEFT));
        assertEquals(1,requests.size());
    }

    @Test void limitsAndAccountingFailClosed() {
        assertThrows(IllegalArgumentException.class,()->new DoctorV2Paid("other",true,1,1,1));
        assertThrows(IllegalStateException.class,()->new DoctorV2Paid(PRO,true,1,6144,92159).reserve());
        assertThrows(IllegalStateException.class,()->new DoctorV2Paid(FLASH,false,1,4607,12288).reserve());
        var meter = new DoctorV2Paid(FLASH,false,4,50000,50000);
        meter.reserve();
        assertThrows(IllegalArgumentException.class,()->meter.record(JSON.createObjectNode(),FLASH));
        assertTrue(meter.halted());
        assertEquals(12288L,meter.summary().get("reservedMicros"));
        var over = new DoctorV2Paid(FLASH,false,4,50000,50000);
        over.reserve();
        assertThrows(IllegalStateException.class,()->over.record(
                JSON.valueToTree(Map.of("prompt_tokens",4097,"completion_tokens",12)),FLASH));
        assertTrue(over.halted());
        assertEquals(8290L,over.summary().get("estimatedMicros"));
    }

    @Test void neitherOptInFlagAloneMayReachCredentialLookup() {
        for (String flag : List.of("KBDOCTOR_LIVE_EVAL","KBDOCTOR_V2_ALLOW_PAID")) {
            var meter = new DoctorV2Paid(FLASH,false,1,10000,20000,name -> {
                assertNotEquals("KBDOCTOR_EVAL_KEY",name);
                return flag.equals(name) ? "1" : null;
            });
            assertThrows(IllegalStateException.class,meter::v1);
            assertThrows(IllegalStateException.class,meter::v2);
            assertEquals(0,meter.summary().get("attempts"));
        }
    }

    @Test void legacyArmReserves320TokensAndHaltsIfItsHttpResponseWasLost() {
        var env = Map.of("KBDOCTOR_LIVE_EVAL","1","KBDOCTOR_V2_ALLOW_PAID","1","KBDOCTOR_EVAL_KEY","fixture");
        var meter = new DoctorV2Paid(FLASH,false,3,10000,20000,env::get);
        meter.v1(); // Select V1 with synthetic configuration only. Do not invoke the returned client.
        meter.reserve();
        assertEquals(10752L,meter.summary().get("reservedMicros"));
        meter.record(usage(0),FLASH);
        meter.reserve();
        var trace = meter.takeTrace();
        assertEquals(List.of(new DoctorV2Paid.Usage(FLASH,100,30,0,440)),trace);
        assertEquals(11192L,meter.summary().get("estimatedMicros"));
        assertTrue(meter.halted());
        assertThrows(IllegalStateException.class,meter::reserve);
        assertThrows(IllegalStateException.class,meter::v2);
        assertThrows(IllegalStateException.class,()->new DoctorV2Paid(PRO,true,1,1,1,env::get).v1());
    }

    @Test void twoWorkersCannotSpendOneReservationTwice() throws Exception {
        var meter = new DoctorV2Paid(FLASH,false,8,50000,12288);
        var pool = Executors.newFixedThreadPool(2);
        var barrier = new CyclicBarrier(2);
        Callable<Boolean> reserve = () -> {
            barrier.await(3,TimeUnit.SECONDS);
            try { meter.reserve(); return true; }
            catch (IllegalStateException exhausted) { return false; }
        };
        try {
            var result = pool.invokeAll(List.of(reserve,reserve));
            assertNotEquals(result.get(0).get(),result.get(1).get());
            assertEquals(1,meter.summary().get("attempts"));
            assertEquals(12288L,meter.summary().get("reservedMicros"));
        } finally { pool.shutdownNow(); }
    }
}
