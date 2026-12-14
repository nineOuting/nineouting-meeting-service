package com.nineouting.backend.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** SCRUM-472 회의 중 챗봇 흘려 보내기 (ai-service docs/api/rag-chat-stream-contract.md 7장). ai-service는 가짜 */
class ChatStreamTest extends ApiTestSupport {

    private static final String DONE_ANSWERED = "event: done\ndata: {\"status\":\"answered\",\"basis\":\"sources\","
            + "\"answer\":\"수요일까지 다시 보기로 했어요 [1].\",\"citations\":[{\"ref\":1,\"sourceType\":\"live\","
            + "\"docId\":null,\"title\":\"진행 중 회의\",\"text\":\"결정: 수요일\",\"location\":{\"type\":\"agenda\","
            + "\"agendaId\":1,\"item\":\"decision\",\"itemId\":1,\"evidenceSeqs\":[],\"label\":\"안건1 안건의 결정\"}}],"
            + "\"errorCode\":null}\n\n";
    private static final String DONE_NO_RESULT = "event: done\ndata: {\"status\":\"no_result\",\"basis\":null,"
            + "\"answer\":\"회의 자료에서 찾을 수 없어요\",\"citations\":[],\"errorCode\":null}\n\n";

    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @LocalServerPort
    int port;

    @Autowired
    JsonMapper jsonMapper;

    @AfterEach
    void resetFake() {
        FakeAiService.chatStream(200);
    }

    @Test
    void 답_조각을_받는_대로_넘기고_마지막에_저장한_결과를_한_번_보낸다() throws Exception {
        Long workspaceId = newId();
        Long owner = newId();
        Long folderId = folder(workspaceId, "폴더", owner);
        Long meetingId = startedMeeting(folderId, owner);

        FakeAiService.chatStream(200,
                delta("수요일까지 "),
                ": ping\n\n",
                "event: unknown\ndata: {}\n\n",
                delta("다시 보기로 했어요 [1]."),
                DONE_ANSWERED);
        Stream stream = ask(owner, meetingId, "  시안 언제까지 다시 보기로 했지?  ");

        assertThat(stream.status()).isEqualTo(200);
        assertThat(stream.contentType()).startsWith("text/event-stream");
        // 모르는 이벤트는 넘기지 않는다. ping은 연결을 살려 두도록 넘긴다
        assertThat(stream.names()).containsExactly("delta", "delta", "done");
        assertThat(stream.pings()).isEqualTo(1);
        assertThat(stream.texts()).isEqualTo("수요일까지 다시 보기로 했어요 [1].");
        JsonNode done = stream.done();
        assertThat(done.path("status").asString()).isEqualTo("answered");
        assertThat(done.path("question").path("text").asString()).isEqualTo("시안 언제까지 다시 보기로 했지?");
        assertThat(done.path("answer").path("messageId").asLong()).isPositive();
        assertThat(done.path("answer").path("basis").asString()).isEqualTo("sources");
        assertThat(done.path("answer").path("citations").get(0).path("location").path("label").asString())
                .isEqualTo("안건1 안건의 결정");

        // ai-service에는 지금 챗봇과 같은 본문을 보낸다
        JsonNode sent = lastStream(meetingId);
        assertThat(sent.path("workspaceId").asLong()).isEqualTo(workspaceId);
        assertThat(sent.path("query").asString()).isEqualTo("시안 언제까지 다시 보기로 했지?");
        assertThat(sent.path("history").size()).isZero();
        assertThat(sent.path("docs").isArray()).isTrue();

        call(owner, get(chatPath(meetingId)), null)
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[1].text").value("수요일까지 다시 보기로 했어요 [1]."));
    }

    @Test
    void 찾을_수_없음이면_흘러나온_글이_아니라_done의_답을_저장하고_다음_질문의_대화_기록에_넣는다() throws Exception {
        Long owner = newId();
        Long folderId = folder(newId(), "폴더", owner);
        Long meetingId = startedMeeting(folderId, owner);

        FakeAiService.chatStream(200, delta("자료에 없어요."), DONE_NO_RESULT);
        Stream stream = ask(owner, meetingId, "예산 얼마야?");
        assertThat(stream.texts()).isEqualTo("자료에 없어요.");
        assertThat(stream.done().path("status").asString()).isEqualTo("no_result");
        assertThat(stream.done().path("answer").path("text").asString()).isEqualTo("회의 자료에서 찾을 수 없어요");

        FakeAiService.chatStream(200, DONE_NO_RESULT);
        ask(owner, meetingId, "그럼 일정은?");
        JsonNode history = lastStream(meetingId).path("history");
        assertThat(history.size()).isEqualTo(2);
        assertThat(history.get(1).path("text").asString()).isEqualTo("회의 자료에서 찾을 수 없어요");
    }

    @Test
    void 실패하거나_done_없이_끊기거나_ai_service가_거절하면_실패로_알리고_저장하지_않는다() throws Exception {
        Long owner = newId();
        Long folderId = folder(newId(), "폴더", owner);
        Long meetingId = startedMeeting(folderId, owner);

        FakeAiService.chatStream(200, delta("중간까지"), "event: done\ndata: {\"status\":\"failed\",\"basis\":null,"
                + "\"answer\":null,\"citations\":[],\"errorCode\":\"llm_timeout\"}\n\n");
        JsonNode failed = ask(owner, meetingId, "질문1").done();
        assertThat(failed.path("status").asString()).isEqualTo("failed");
        assertThat(failed.path("errorCode").asString()).isEqualTo("llm_timeout");
        assertThat(failed.path("question").isNull()).isTrue();

        FakeAiService.chatStream(200, delta("중간까지"));
        Stream cut = ask(owner, meetingId, "질문2");
        assertThat(cut.names()).containsExactly("delta", "done");
        assertThat(cut.done().path("status").asString()).isEqualTo("failed");
        assertThat(cut.done().path("errorCode").asString()).isEqualTo("unavailable");

        FakeAiService.chatStream(503);
        Stream rejected = ask(owner, meetingId, "질문3");
        assertThat(rejected.status()).isEqualTo(200);
        assertThat(rejected.names()).containsExactly("done");
        assertThat(rejected.done().path("errorCode").asString()).isEqualTo("unavailable");

        call(owner, get(chatPath(meetingId)), null).andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void 화면이_연결을_끊으면_ai_service_연결도_닫고_저장하지_않는다() throws Exception {
        Long owner = newId();
        Long folderId = folder(newId(), "폴더", owner);
        Long meetingId = startedMeeting(folderId, owner);
        FakeAiService.chatStream(200, delta("첫 조각"), FakeAiService.HOLD, DONE_ANSWERED);

        HttpResponse<InputStream> response = httpClient.send(request(owner, meetingId, "질문"),
                HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
            String line;
            do {
                line = reader.readLine();
            } while (line != null && !line.startsWith("data:"));
            assertThat(line).contains("첫 조각");
        }

        assertThat(FakeAiService.awaitChatStreamClosed(15)).isTrue();
        call(owner, get(chatPath(meetingId)), null).andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    void 스트림을_열기_전에_걸리는_것은_지금처럼_JSON_오류로_답한다() throws Exception {
        Long owner = newId();
        Long viewer = newId();
        Long folderId = folder(newId(), "폴더", owner, viewer);
        Long meetingId = createMeeting(folderId, owner, owner);
        String path = chatPath(meetingId) + "/stream";

        call(owner, post(path), "{\"query\":\"질문\"}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("MEETING_NOT_IN_PROGRESS"));
        call(owner, post("/api/meetings/" + meetingId + "/start"), null).andExpect(status().isOk());
        call(newId(), post(path), "{\"query\":\"질문\"}").andExpect(status().isForbidden());
        call(owner, post(path), "{\"query\":\"   \"}").andExpect(status().isBadRequest());
        assertThat(FakeAiService.receivedRag("POST /internal/rag/chat/stream").stream()
                .map(jsonMapper::readTree)
                .noneMatch(body -> body.path("meetingId").asLong() == meetingId)).isTrue();
    }

    private Long startedMeeting(Long folderId, Long owner) throws Exception {
        Long meetingId = createMeeting(folderId, owner, owner);
        call(owner, post("/api/meetings/" + meetingId + "/start"), null).andExpect(status().isOk());
        return meetingId;
    }

    private Stream ask(Long userId, Long meetingId, String query) throws Exception {
        HttpResponse<String> response = httpClient.send(request(userId, meetingId, query),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return Stream.parse(response, jsonMapper);
    }

    private HttpRequest request(Long userId, Long meetingId, String query) {
        String body = jsonMapper.writeValueAsString(java.util.Map.of("query", query));
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + chatPath(meetingId) + "/stream"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + TestcontainersConfiguration.token(userId))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private JsonNode lastStream(Long meetingId) {
        List<JsonNode> sent = FakeAiService.receivedRag("POST /internal/rag/chat/stream").stream()
                .map(jsonMapper::readTree)
                .filter(body -> body.path("meetingId").asLong() == meetingId)
                .toList();
        assertThat(sent).isNotEmpty();
        return sent.getLast();
    }

    private static String chatPath(Long meetingId) {
        return "/api/meetings/" + meetingId + "/chat";
    }

    private static String delta(String text) {
        return "event: delta\ndata: {\"text\": \"" + text + "\"}\n\n";
    }

    /** 받은 SSE 본문. 이벤트 이름과 data(JSON), 주석 줄 수 */
    private record Stream(int status, String contentType, List<String> names, List<JsonNode> data, int pings) {

        static Stream parse(HttpResponse<String> response, JsonMapper jsonMapper) {
            List<String> names = new ArrayList<>();
            List<JsonNode> data = new ArrayList<>();
            int pings = 0;
            String name = null;
            for (String line : response.body().split("\n", -1)) {
                if (line.startsWith(":")) {
                    pings++;
                } else if (line.startsWith("event:")) {
                    name = line.substring("event:".length()).strip();
                } else if (line.startsWith("data:")) {
                    names.add(name);
                    data.add(jsonMapper.readTree(line.substring("data:".length())));
                }
            }
            return new Stream(response.statusCode(), response.headers().firstValue("Content-Type").orElse(""), names,
                    data, pings);
        }

        String texts() {
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < names.size(); i++) {
                if ("delta".equals(names.get(i))) {
                    text.append(data.get(i).path("text").asString());
                }
            }
            return text.toString();
        }

        JsonNode done() {
            assertThat(names).isNotEmpty();
            assertThat(names.getLast()).isEqualTo("done");
            return data.getLast();
        }
    }
}
