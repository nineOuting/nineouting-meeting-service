package com.nineouting.backend.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.nineouting.backend.meeting.service.AgendaBoardService;
import java.time.Duration;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 안건 보드 (REQ-085~097, 124~126, ai-service docs/api/agenda-*.md) */
class AgendaBoardTest extends ApiTestSupport {

    private static final Duration WAIT = Duration.ofSeconds(15);

    @Autowired
    private AgendaBoardService agendaBoardService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long writer;
    private Long attendee;
    private Long meetingId;
    private Long agendaId;
    private Long decisionPointId;

    @BeforeEach
    void setUp() throws Exception {
        writer = newId();
        attendee = newId();
        Long folderId = folder(newId(), "기획", writer, attendee);
        meetingId = id(call(writer, post("/api/folders/" + folderId + "/meetings"),
                meetingJson("주간 회의", "2026-10-29T14:00:00", "2026-10-29T15:00:00", writer, List.of(attendee),
                        "{\"title\":\"배포 일정\",\"decisionPoints\":[\"배포 날짜\",\"QA 담당\"]}"))
                .andExpect(status().isCreated()), "$.data.meetingId");
        String detail = call(writer, get("/api/meetings/" + meetingId), null).andReturn().getResponse().getContentAsString();
        agendaId = ((Number) JsonPath.read(detail, "$.data.agendas[0].agendaId")).longValue();
        decisionPointId = ((Number) JsonPath.read(detail, "$.data.agendas[0].decisionPoints[0].decisionPointId")).longValue();
    }

    @Test
    void 회의를_시작하면_안건_목록을_결정할_사항_참석자와_함께_먼저_보낸다() throws Exception {
        start();

        String agendas = await("agendas", body -> true);
        assertThat(JsonPath.<String>read(agendas, "$.meetingId")).isEqualTo(meetingId.toString());
        assertThat(JsonPath.<Integer>read(agendas, "$.agendas[0].agendaId").longValue()).isEqualTo(agendaId);
        assertThat(JsonPath.<List<String>>read(agendas, "$.agendas[0].decisionPoints[*].text")).containsExactly("배포 날짜", "QA 담당");
        assertThat(JsonPath.<Integer>read(agendas, "$.agendas[0].decisionPoints[0].position")).isEqualTo(1);
        assertThat(JsonPath.<List<String>>read(agendas, "$.attendees[*].name")).contains("user" + writer, "user" + attendee);
        long firstVersion = JsonPath.<Number>read(agendas, "$.version").longValue();

        // 회의 중 안건 추가 → 더 큰 버전으로 전체 목록을 다시 보낸다 (REQ-090)
        call(writer, post("/api/meetings/" + meetingId + "/agendas"),
                "{\"title\":\"예산\",\"decisionPoints\":[\"한도\"]}").andExpect(status().isCreated());
        String again = await("agendas", body -> JsonPath.<List<?>>read(body, "$.agendas").size() == 2);
        assertThat(JsonPath.<Number>read(again, "$.version").longValue()).isGreaterThan(firstVersion);
        assertThat(JsonPath.<Boolean>read(again, "$.agendas[1].addedDuringMeeting")).isTrue();

        // QA 161 결정할 사항이 0개인 안건은 decisionPoints: []로 보낸다
        call(writer, post("/api/meetings/" + meetingId + "/agendas"),
                "{\"title\":\"공유\",\"decisionPoints\":[]}").andExpect(status().isCreated());
        String noPoints = await("agendas", body -> JsonPath.<List<?>>read(body, "$.agendas").size() == 3);
        assertThat(JsonPath.<List<?>>read(noPoints, "$.agendas[2].decisionPoints")).isEmpty();
    }

    @Test
    void 줄별_분류와_보드를_받아_저장하고_낮은_버전은_무시한다() throws Exception {
        start();
        internalPut("agenda-classification", """
                {"schemaVersion":"0.1","meetingId":"%d","version":200,"atMs":1000,"final":false,"currentAgendaId":%d,
                 "lines":[{"seq":1,"agendaId":%d},{"seq":2,"agendaId":null}]}""".formatted(meetingId, agendaId, agendaId))
                .andExpect(status().isNoContent());
        internalPut("agenda-classification", """
                {"meetingId":"%d","version":100,"currentAgendaId":null,"lines":[{"seq":1,"agendaId":null}]}"""
                .formatted(meetingId)).andExpect(status().isNoContent());
        call(attendee, get("/api/meetings/" + meetingId + "/line-agendas"), null)
                .andExpect(jsonPath("$.data[0].agendaId").value(agendaId))
                .andExpect(jsonPath("$.data[1].agendaId").doesNotExist());

        internalPut("agenda-board", board(300, "DECISION_CHECK", null)).andExpect(status().isNoContent());
        internalPut("agenda-board", board(250, "DISCUSSING", null)).andExpect(status().isNoContent());
        call(attendee, get("/api/meetings/" + meetingId + "/agenda-board"), null)
                .andExpect(jsonPath("$.data.version").value(300))
                .andExpect(jsonPath("$.data.currentAgendaId").value(agendaId))
                .andExpect(jsonPath("$.data.board.agendas[0].status").value("DECISION_CHECK"))
                .andExpect(jsonPath("$.data.board.agendas[0].decisionPoints[0].decisionText").value("30일 배포"));
        // 보드의 안건 상태는 안건 표에도 둔다 (REQ-088)
        call(writer, get("/api/meetings/" + meetingId), null)
                .andExpect(jsonPath("$.data.agendas[0].status").value("DECISION_CHECK"));

        internalPut("agenda-board", board(400, "DECIDED", null).replace("\"meetingId\":\"" + meetingId, "\"meetingId\":\"999"))
                .andExpect(status().isBadRequest());
        call(newId(), get("/api/meetings/" + meetingId + "/agenda-board"), null).andExpect(status().isForbidden());
    }

    @Test
    void 전사_속_용어_목록을_받아_두고_낮은_버전은_버리며_끝난_뒤_마지막_목록도_받는다() throws Exception {
        call(attendee, get("/api/meetings/" + meetingId + "/transcript-terms"), null)
                .andExpect(jsonPath("$.data.version").value(0))
                .andExpect(jsonPath("$.data.terms").isEmpty());
        start();
        internalPut("transcript-terms", terms(200, false, "리텐션")).andExpect(status().isNoContent());
        internalPut("transcript-terms", terms(150, false, "코호트")).andExpect(status().isNoContent());
        // 모르는 칸(byRole)도 그대로 둔다
        call(attendee, get("/api/meetings/" + meetingId + "/transcript-terms"), null)
                .andExpect(jsonPath("$.data.version").value(200))
                .andExpect(jsonPath("$.data.terms[0].term").value("리텐션"))
                .andExpect(jsonPath("$.data.terms[0].byRole.dev").value("짧은 뜻"));

        call(writer, post("/api/meetings/" + meetingId + "/finish"), null).andExpect(status().isOk());
        internalPut("transcript-terms", terms(300, true, "코호트")).andExpect(status().isNoContent());
        call(attendee, get("/api/meetings/" + meetingId + "/transcript-terms"), null)
                .andExpect(jsonPath("$.data.final").value(true))
                .andExpect(jsonPath("$.data.terms[0].term").value("코호트"));

        internalPut("transcript-terms", "{\"meetingId\":%d,\"version\":400}".formatted(meetingId))
                .andExpect(status().isBadRequest());
        call(newId(), get("/api/meetings/" + meetingId + "/transcript-terms"), null).andExpect(status().isForbidden());
    }

    @Test
    void 회의록_작성자의_고치기를_ai_service로_보낸다() throws Exception {
        start();
        internalPost("/internal/meetings/" + meetingId + "/transcripts",
                "{\"segments\":[{\"seq\":5,\"rev\":1,\"text\":\"QA는 수요일까지\",\"startMs\":1000,\"endMs\":2000,\"final\":true}]}");

        call(attendee, put("/api/meetings/" + meetingId + "/transcripts/5/agenda"), "{\"agendaId\":" + agendaId + "}")
                .andExpect(jsonPath("$.code").value("NOT_MEETING_WRITER"));
        call(writer, put("/api/meetings/" + meetingId + "/transcripts/5/agenda"), "{\"agendaId\":" + agendaId + "}")
                .andExpect(jsonPath("$.data.corrected").value(true));
        String corrections = await("agenda-corrections", body -> true);
        assertThat(JsonPath.<Integer>read(corrections, "$.corrections[0].seq")).isEqualTo(5);
        assertThat(JsonPath.<Integer>read(corrections, "$.corrections[0].rev")).isPositive();

        call(writer, put("/api/meetings/" + meetingId + "/agenda-board/summary/k1-1"),
                "{\"agendaId\":%d,\"text\":\"금요일로 미루자는 의견\",\"evidenceSeqs\":[5]}".formatted(agendaId))
                .andExpect(status().isOk());
        call(writer, put("/api/meetings/" + meetingId + "/agenda-board/summary/k1-2"),
                "{\"agendaId\":%d,\"text\":\"근거 없음\",\"evidenceSeqs\":[]}".formatted(agendaId))
                .andExpect(status().isBadRequest());
        call(writer, post("/api/meetings/" + meetingId + "/agenda-board/opinions/k1-8/confirm"),
                "{\"agendaId\":%d}".formatted(agendaId)).andExpect(status().isOk());
        call(writer, put("/api/meetings/" + meetingId + "/agenda-board/todos/k1-11"),
                "{\"agendaId\":%d,\"task\":\"체크리스트 작성\",\"assigneeName\":\"user%d\",\"assigneeUserId\":%d,\"evidenceSeqs\":[5]}"
                        .formatted(agendaId, attendee, attendee)).andExpect(status().isOk());
        call(writer, put("/api/meetings/" + meetingId + "/agendas/" + agendaId + "/decision-points/" + decisionPointId + "/decision"),
                "{\"decisionText\":\"10월 31일 배포\",\"evidenceSeqs\":[5]}").andExpect(status().isOk());
        // QA 163 회의 중 직접 추가한 할 일: 새 itemId, 근거 발언 없음
        call(writer, put("/api/meetings/" + meetingId + "/agenda-board/todos/manual-1"),
                "{\"agendaId\":%d,\"task\":\"회의록 공유\",\"evidenceSeqs\":[]}".formatted(agendaId)).andExpect(status().isOk());

        String summary = await("agenda-summary-edits", body -> true);
        assertThat(JsonPath.<String>read(summary, "$.edits[0].action")).isEqualTo("edit");
        assertThat(JsonPath.<String>read(summary, "$.edits[0].itemId")).isEqualTo("k1-1");
        String items = await("agenda-item-edits", body -> body.contains("체크리스트 작성"));
        assertThat(JsonPath.<List<String>>read(items, "$.edits[*].target")).contains("todo");
        String manual = await("agenda-item-edits", body -> body.contains("manual-1"));
        assertThat(JsonPath.<List<?>>read(manual, "$.edits[?(@.itemId == 'manual-1')].evidenceSeqs[*]")).isEmpty();
        String decision = await("decision-edits", body -> true);
        assertThat(JsonPath.<Integer>read(decision, "$.edits[0].decisionPointId").longValue()).isEqualTo(decisionPointId);
        assertThat(JsonPath.<String>read(decision, "$.edits[0].decisionText")).isEqualTo("10월 31일 배포");

        // 결정할 사항 상태 정하기: 결정, 미결, AI 판정으로 되돌리기만 받는다 (작성자만)
        String statusPath = "/api/meetings/" + meetingId + "/agendas/" + agendaId + "/decision-points/" + decisionPointId + "/status";
        call(attendee, put(statusPath), "{\"status\":\"DECIDED\"}").andExpect(status().isForbidden());
        call(writer, put(statusPath), "{\"status\":\"DECISION_CHECK\"}").andExpect(status().isBadRequest());
        call(writer, put("/api/meetings/" + meetingId + "/agendas/" + agendaId + "/decision-points/999999/status"),
                "{\"status\":\"DECIDED\"}").andExpect(status().isNotFound());
        call(writer, put(statusPath), "{\"status\":\"DECIDED\"}").andExpect(status().isOk());
        String statusEdit = await("status-edits", body -> body.contains("DECIDED"));
        assertThat(JsonPath.<Integer>read(statusEdit, "$.edits[0].decisionPointId").longValue()).isEqualTo(decisionPointId);
        assertThat(JsonPath.<Integer>read(statusEdit, "$.edits[0].rev")).isPositive();
        call(writer, put(statusPath), "{\"status\":\"AUTO\"}").andExpect(status().isOk());
        await("status-edits", body -> body.contains("AUTO"));
        // 안건 전체: 그 안건의 결정할 사항마다 하나씩
        call(writer, put("/api/meetings/" + meetingId + "/agendas/" + agendaId + "/decision-status"), "{\"status\":\"UNDECIDED\"}")
                .andExpect(status().isOk());
        String bulk = await("status-edits", body -> body.contains("UNDECIDED"));
        assertThat(JsonPath.<List<String>>read(bulk, "$.edits[*].status")).containsOnly("UNDECIDED");
    }

    @Test
    void 새_안건_제안은_무시하거나_30초가_지나면_무시로_보낸다() throws Exception {
        start();
        call(writer, post("/api/meetings/" + meetingId + "/off-topic/dismiss"), null).andExpect(status().isOk());
        String dismissed = await("off-topic-actions", body -> true);
        assertThat(JsonPath.<String>read(dismissed, "$.action")).isEqualTo("dismiss");
        assertThat(dismissed).doesNotContain("atMs");   // 평소에는 ai-service가 받은 시점으로 처리한다

        internalPut("agenda-board", board(500, "DISCUSSING",
                "{\"stage\":\"SUGGEST\",\"detectedAt\":\"2026-10-29T05:21:00Z\",\"detectedAtMs\":60000,\"suggestedTitle\":\"채용\",\"evidenceSeqs\":[]}"))
                .andExpect(status().isNoContent());
        agendaBoardService.dismissStaleOffTopics();
        assertThat(FakeAiService.received(meetingId, "off-topic-actions")).hasSize(1);   // 아직 30초가 안 됐다

        jdbcTemplate.update("update agenda_states set off_topic_suggested_at = off_topic_suggested_at - interval '31 seconds' "
                + "where meeting_id = ?", meetingId);
        agendaBoardService.dismissStaleOffTopics();
        await("off-topic-actions", body -> JsonPath.<Integer>read(body, "$.rev") > JsonPath.<Integer>read(dismissed, "$.rev"));
        agendaBoardService.dismissStaleOffTopics();
        Thread.sleep(1000);
        assertThat(FakeAiService.received(meetingId, "off-topic-actions")).hasSize(2);   // 같은 제안은 한 번만
    }

    @Test
    void 회의_끝내기와_이어서_논의하기를_보내고_끝난_뒤_오늘_회의_요약을_점검한다() throws Exception {
        start();
        call(writer, delete("/api/meetings/" + meetingId + "/end-request"), null)
                .andExpect(jsonPath("$.code").value("END_NOT_REQUESTED"));
        call(writer, post("/api/meetings/" + meetingId + "/end-request"), null).andExpect(status().isOk());
        await("end-requests", body -> body.contains("\"request\""));
        call(writer, delete("/api/meetings/" + meetingId + "/end-request"), null).andExpect(status().isOk());
        await("end-requests", body -> body.contains("\"cancel\""));

        call(writer, put("/api/meetings/" + meetingId + "/today-summary"), "{\"agendas\":[]}")
                .andExpect(jsonPath("$.code").value("MEETING_NOT_FINISHED"));
        internalPost("/internal/meetings/" + meetingId + "/transcripts", "{\"segments\":["
                + "{\"seq\":1,\"rev\":1,\"text\":\"테라폼으로 올리죠\",\"startMs\":1000,\"endMs\":2000,\"final\":true},"
                + "{\"seq\":2,\"rev\":1,\"text\":\"테로폰\",\"startMs\":3000,\"endMs\":4000,\"final\":true,\"lowConfidence\":true},"
                + "{\"seq\":3,\"rev\":1,\"text\":\"말하는 중\",\"startMs\":5000,\"final\":false}]}");
        call(writer, post("/api/meetings/" + meetingId + "/finish"), null).andExpect(status().isOk());
        // 마지막 보드는 회의가 끝난 뒤에 온다
        internalPut("agenda-board", board(600, "UNDECIDED", null).replace("\"todaySummary\":null",
                ("\"todaySummary\":{\"requestRev\":null,\"final\":true,\"agendas\":[{\"agendaId\":%d,\"status\":\"UNDECIDED\",\"statusReason\":null,"
                        + "\"decisionPoints\":[{\"decisionPointId\":%d,\"status\":\"UNDECIDED\",\"decisionText\":\"못 정함\",\"evidenceSeqs\":[1],\"edited\":false,\"needsCheck\":false}],"
                        + "\"summary\":[{\"id\":\"k-1\",\"text\":\"배포 이야기\",\"evidenceSeqs\":[1],\"edited\":false,\"needsCheck\":false},"
                        + "{\"id\":\"k-2\",\"text\":\"QA 이야기\",\"evidenceSeqs\":[2],\"edited\":false,\"needsCheck\":false}],"
                        + "\"opinions\":[],\"todos\":[]}]}")
                        .formatted(agendaId, decisionPointId))).andExpect(status().isNoContent());

        call(attendee, get("/api/meetings/" + meetingId + "/today-summary"), null)
                .andExpect(jsonPath("$.data.final").value(true))
                .andExpect(jsonPath("$.data.todaySummary.agendas[0].status").value("UNDECIDED"));
        // 결정 내용과 요약 한 줄(k-1)을 고치고, k-2는 그대로, 할 일은 새로 넣는다. 근거를 바꿔 보내도 저장된 근거를 쓴다
        String revised = ("{\"agendas\":[{\"agendaId\":%d,\"status\":\"UNDECIDED\",\"statusReason\":null,"
                + "\"decisionPoints\":[{\"decisionPointId\":%d,\"status\":\"DECIDED\",\"decisionText\":\"30일 배포\",\"evidenceSeqs\":[9]}],"
                + "\"summary\":[{\"id\":\"k-1\",\"text\":\"배포는 30일\",\"evidenceSeqs\":[]},"
                + "{\"id\":\"k-2\",\"text\":\"QA 이야기\",\"evidenceSeqs\":[2],\"edited\":false,\"needsCheck\":false}],"
                + "\"opinions\":[],\"todos\":[{\"task\":\"회의실 예약\",\"evidenceSeqs\":[5]}]}]}").formatted(agendaId, decisionPointId);
        call(attendee, put("/api/meetings/" + meetingId + "/today-summary"), revised).andExpect(status().isForbidden());
        call(writer, put("/api/meetings/" + meetingId + "/today-summary"), revised.replace("\"agendaId\":" + agendaId, "\"agendaId\":999999"))
                .andExpect(status().isBadRequest());
        call(writer, put("/api/meetings/" + meetingId + "/today-summary"), revised).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.todaySummary.agendas[0].decisionPoints[0].edited").value(true))
                .andExpect(jsonPath("$.data.todaySummary.agendas[0].decisionPoints[0].evidenceSeqs").value(contains(1)))
                .andExpect(jsonPath("$.data.todaySummary.agendas[0].summary[0].edited").value(true))
                .andExpect(jsonPath("$.data.todaySummary.agendas[0].summary[0].evidenceSeqs").value(contains(1)))
                .andExpect(jsonPath("$.data.todaySummary.agendas[0].summary[1].edited").value(false))
                .andExpect(jsonPath("$.data.todaySummary.agendas[0].todos[0].id").value("u-1"))
                .andExpect(jsonPath("$.data.todaySummary.agendas[0].todos[0].edited").value(true))
                .andExpect(jsonPath("$.data.todaySummary.agendas[0].todos[0].evidenceSeqs").isEmpty());
        // 다시 고쳐도 한 번 켜진 표시는 남고, 앞서 넣은 u-1은 그대로 두고 새 항목은 u-2가 된다
        String marked = call(writer, get("/api/meetings/" + meetingId + "/today-summary"), null).andReturn().getResponse()
                .getContentAsString();
        String again = JsonPath.parse((Object) JsonPath.read(marked, "$.data.todaySummary")).jsonString()
                .replace("\"todos\":[", "\"todos\":[{\"task\":\"자료 공유\"},");
        call(writer, put("/api/meetings/" + meetingId + "/today-summary"), again).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.todaySummary.agendas[0].summary[0].edited").value(true))
                .andExpect(jsonPath("$.data.todaySummary.agendas[0].todos[*].id").value(contains("u-2", "u-1")));

        mockMvc.perform(get("/internal/meetings/" + meetingId + "/draft-source"))
                .andExpect(jsonPath("$.data.ready").value(true))
                .andExpect(jsonPath("$.data.agendas[0].title").value("배포 일정"))
                .andExpect(jsonPath("$.data.agendas[0].decisionPoints[*].text").value(contains("배포 날짜", "QA 담당")))
                .andExpect(jsonPath("$.data.agendas[0].decisionPoints[1].position").value(2))
                .andExpect(jsonPath("$.data.summary.agendas[0].todos[*].task").value(contains("자료 공유", "회의실 예약")))
                // 확정된 줄만 (말하는 중인 줄 3은 빠진다)
                .andExpect(jsonPath("$.data.transcripts[*].seq").value(contains(1, 2)))
                .andExpect(jsonPath("$.data.transcripts[0].text").value("테라폼으로 올리죠"))
                .andExpect(jsonPath("$.data.transcripts[1].lowConfidence").value(true));
    }

    @Test
    void ai_service가_재시작하면_안건_목록과_고친_것을_줄_묶음보다_먼저_다시_보낸다() throws Exception {
        start();
        await("agendas", body -> true);
        internalPost("/internal/meetings/" + meetingId + "/transcripts",
                "{\"segments\":[{\"seq\":1,\"rev\":1,\"text\":\"첫 줄\",\"startMs\":1000,\"endMs\":2000,\"final\":true}]}");
        awaitKind("batches", 1);
        call(writer, put("/api/meetings/" + meetingId + "/agendas/" + agendaId + "/decision-points/" + decisionPointId + "/decision"),
                "{\"decisionText\":\"30일 배포\",\"evidenceSeqs\":[1]}").andExpect(status().isOk());
        call(writer, put("/api/meetings/" + meetingId + "/agendas/" + agendaId + "/decision-points/" + decisionPointId + "/status"),
                "{\"status\":\"UNDECIDED\"}").andExpect(status().isOk());
        call(writer, post("/api/meetings/" + meetingId + "/off-topic/dismiss"), null).andExpect(status().isOk());
        awaitKind("decision-edits", 1);
        awaitKind("status-edits", 1);
        awaitKind("off-topic-actions", 1);

        // ai-service 재시작: 다음 줄 묶음에 1번부터 다시 달라고 답한다
        FakeAiService.conflictOnce(1);
        internalPost("/internal/meetings/" + meetingId + "/transcripts",
                "{\"segments\":[{\"seq\":2,\"rev\":1,\"text\":\"둘째 줄\",\"startMs\":3000,\"endMs\":4000,\"final\":true}]}");
        awaitKind("agendas", 2);
        awaitKind("decision-edits", 2);
        String replayedStatus = awaitKind("status-edits", 2);
        assertThat(JsonPath.<String>read(replayedStatus, "$.edits[0].status")).isEqualTo("UNDECIDED");
        String replayed = awaitKind("off-topic-actions", 2);
        assertThat(JsonPath.<Integer>read(replayed, "$.atMs")).isEqualTo(2000);   // 다시 보낼 때는 무시한 시각을 담는다
        awaitKind("batches", 3);
        List<String> kinds = FakeAiService.receivedKinds(meetingId);
        int resentBatch = kinds.lastIndexOf("batches");
        assertThat(kinds.lastIndexOf("agendas")).isLessThan(resentBatch);
        assertThat(kinds.lastIndexOf("decision-edits")).isLessThan(resentBatch);
        // 결정 내용과 상태는 고친 순서(rev)대로 다시 보낸다. 여기서는 결정 내용을 먼저 고쳤다
        assertThat(kinds.lastIndexOf("status-edits")).isGreaterThan(kinds.lastIndexOf("decision-edits")).isLessThan(resentBatch);
    }

    @Test
    void ai_service가_재시작하면_AI에게_맡긴_뒤_고친_결정_내용을_상태보다_나중에_다시_보낸다() throws Exception {
        start();
        await("agendas", body -> true);
        internalPost("/internal/meetings/" + meetingId + "/transcripts",
                "{\"segments\":[{\"seq\":1,\"rev\":1,\"text\":\"첫 줄\",\"startMs\":1000,\"endMs\":2000,\"final\":true}]}");
        awaitKind("batches", 1);
        String pointPath = "/api/meetings/" + meetingId + "/agendas/" + agendaId + "/decision-points/" + decisionPointId;
        call(writer, put(pointPath + "/status"), "{\"status\":\"AUTO\"}").andExpect(status().isOk());
        awaitKind("status-edits", 1);
        call(writer, put(pointPath + "/decision"), "{\"decisionText\":\"30일 배포\",\"evidenceSeqs\":[1]}")
                .andExpect(status().isOk());
        awaitKind("decision-edits", 1);

        // ai-service 재시작: 저장된 AUTO가 고친 결정 내용보다 나중에 가면 고친 글이 풀린다
        FakeAiService.conflictOnce(1);
        internalPost("/internal/meetings/" + meetingId + "/transcripts",
                "{\"segments\":[{\"seq\":2,\"rev\":1,\"text\":\"둘째 줄\",\"startMs\":3000,\"endMs\":4000,\"final\":true}]}");
        awaitKind("status-edits", 2);
        String replayed = awaitKind("decision-edits", 2);
        assertThat(JsonPath.<String>read(replayed, "$.edits[0].decisionText")).isEqualTo("30일 배포");
        awaitKind("batches", 3);
        List<String> kinds = FakeAiService.receivedKinds(meetingId);
        assertThat(kinds.lastIndexOf("status-edits")).isLessThan(kinds.lastIndexOf("decision-edits"))
                .isLessThan(kinds.lastIndexOf("batches"));
    }

    private void start() throws Exception {
        call(writer, post("/api/meetings/" + meetingId + "/start"), null).andExpect(status().isOk());
    }

    private String board(long version, String status, String offTopic) {
        return """
                {"meetingId":"%d","version":%d,"basedOnSeq":5,"currentAgendaId":%d,
                 "agendas":[{"agendaId":%d,"status":"%s","statusReason":{"text":"이유","evidenceSeqs":[1]},
                   "decisionPoints":[{"decisionPointId":%d,"status":"DECIDED","decisionText":"30일 배포","evidenceSeqs":[1],"edited":false,"needsCheck":false}],
                   "summary":[],"opinions":[],"todos":[]}],
                 "offTopic":%s,"leftover":null,"todaySummary":null}"""
                .formatted(meetingId, version, agendaId, agendaId, status, decisionPointId, offTopic);
    }

    /** meetingId는 숫자로도 온다 */
    private String terms(long version, boolean isFinal, String term) {
        return """
                {"meetingId":%d,"version":%d,"final":%b,
                 "terms":[{"id":"t-8cb45d027f27","term":"%s","aliases":[],"text":"뜻","origin":"AI_EXPLAIN","firstSeq":3,
                   "byRole":{"dev":"짧은 뜻"}}]}""".formatted(meetingId, version, isFinal, term);
    }

    private ResultActions internalPut(String kind, String body) throws Exception {
        return internal(put("/internal/meetings/" + meetingId + "/" + kind), body);
    }

    private ResultActions internalPost(String path, String body) throws Exception {
        return internal(post(path), body).andExpect(status().is2xxSuccessful());
    }

    private ResultActions internal(MockHttpServletRequestBuilder request, String body) throws Exception {
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** 조건에 맞는 가장 나중 요청 */
    private String await(String kind, Predicate<String> matches) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            List<String> found = FakeAiService.received(meetingId, kind).stream().filter(matches).toList();
            if (!found.isEmpty()) {
                return found.getLast();
            }
            Thread.sleep(100);
        }
        throw new AssertionError(kind + " 요청을 받지 못했습니다. 받은 것: " + FakeAiService.receivedKinds(meetingId));
    }

    /** kind 요청이 count개 이상 올 때까지 기다려 마지막 것을 돌려준다 */
    private String awaitKind(String kind, int count) throws InterruptedException {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (System.nanoTime() < deadline) {
            List<String> found = FakeAiService.received(meetingId, kind);
            if (found.size() >= count) {
                return found.getLast();
            }
            Thread.sleep(100);
        }
        throw new AssertionError(kind + " 요청이 " + count + "개 오지 않았습니다. 받은 것: " + FakeAiService.receivedKinds(meetingId));
    }
}
