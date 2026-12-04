package com.nineouting.backend.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** REQ-225 STT 용어 목록: 폴더, 워크스페이스 용어 합치기와 버전 (304). REQ-227 고친 단어를 용어로 쌓기 */
class SttTermsTest extends ApiTestSupport {

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 1, 10, 0);

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long user;
    private Long workspaceId;
    private Long folderId;
    private Long meetingId;

    @BeforeEach
    void setUp() throws Exception {
        user = newId();
        workspaceId = newId();
        folderId = folder(workspaceId, "기획", user);
        meetingId = createMeeting(folderId, user, user);
    }

    @Test
    void 폴더_용어를_먼저_주고_같은_발음의_워크스페이스_용어는_뺀다() throws Exception {
        term("FOLDER", folderId, "엘엘엠", "LLM", true, true, 1);
        term("FOLDER", folderId, "피지백터", "pgvector", false, true, 3);
        term("FOLDER", folderId, "꺼진용어", null, true, false, 5);
        term("FOLDER", newId(), "다른폴더", null, true, true, 9);
        term("WORKSPACE", workspaceId, "엘엘엠", "엘엘엠 워크스페이스", true, true, 9);
        term("WORKSPACE", workspaceId, "테라폼", "Terraform", true, true, 2);
        version("FOLDER", folderId, 3);
        version("WORKSPACE", workspaceId, 2);

        terms(null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(5))
                .andExpect(jsonPath("$.data.terms[*].pron", contains("피지백터", "엘엘엠", "테라폼")))
                .andExpect(jsonPath("$.data.terms[0].display").value("pgvector"))
                .andExpect(jsonPath("$.data.terms[0].hotword").value(false))
                .andExpect(jsonPath("$.data.terms[1].display").value("LLM"))
                .andExpect(jsonPath("$.data.terms[1].hotword").value(true));
    }

    @Test
    void 버전이_같으면_본문_없이_304를_준다() throws Exception {
        terms(null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(0))
                .andExpect(jsonPath("$.data.terms.length()").value(0));
        terms(0L).andExpect(status().isNotModified()).andExpect(content().string(""));

        term("WORKSPACE", workspaceId, "테라폼", "Terraform", true, true, 1);
        version("WORKSPACE", workspaceId, 1);
        terms(0L).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.terms.length()").value(1));
        terms(1L).andExpect(status().isNotModified());
    }

    @Test
    void 합쳐서_100개까지만_주고_폴더_용어가_먼저_찬다() throws Exception {
        for (int i = 0; i < 80; i++) {
            term("FOLDER", folderId, "폴더" + i, null, true, true, i);
        }
        for (int i = 0; i < 50; i++) {
            term("WORKSPACE", workspaceId, "워크" + i, null, true, true, 100 + i);
        }

        terms(null).andExpect(jsonPath("$.data.terms.length()").value(100))
                .andExpect(jsonPath("$.data.terms[0].pron").value("폴더79"))
                .andExpect(jsonPath("$.data.terms[79].pron").value("폴더0"))
                .andExpect(jsonPath("$.data.terms[80].pron").value("워크49"))
                .andExpect(jsonPath("$.data.terms[99].pron").value("워크30"));
    }

    @Test
    void 없는_회의는_404() throws Exception {
        mockMvc.perform(get("/internal/meetings/" + newId() + "/terms")).andExpect(status().isNotFound());
    }

    @Test
    void 회의록_작성자가_고친_단어는_바로_폴더_용어가_된다() throws Exception {
        start();
        stt(1, "엘렘을 써서 정리해요", "엘렘을 써서 정리해요");
        call(user, patch("/api/meetings/" + meetingId + "/transcripts/1"), "{\"text\":\"LLM을 써서 정리해요\"}")
                .andExpect(status().isOk());

        // 약어는 알파벳 발음(핫워드)과 잘못 들은 말(표기 바꾸기만) 두 행 (SCRUM-475)
        terms(null).andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.terms.length()").value(2))
                .andExpect(jsonPath("$.data.terms[?(@.pron == '엘엘엠')].display", contains("LLM")))
                .andExpect(jsonPath("$.data.terms[?(@.pron == '엘엘엠')].hotword", contains(true)))
                .andExpect(jsonPath("$.data.terms[?(@.pron == '엘렘')].display", contains("LLM")))
                .andExpect(jsonPath("$.data.terms[?(@.pron == '엘렘')].hotword", contains(false)));
        // 다시 고치면 이번에 고친 단어만 센다 (원문은 비웠다). 말끝을 다듬은 것은 넘긴다
        call(user, patch("/api/meetings/" + meetingId + "/transcripts/1"), "{\"text\":\"LLM을 써서 플라우드에 정리했어요\"}");
        call(user, patch("/api/meetings/" + meetingId + "/transcripts/1"), "{\"text\":\"LLM을 써서 클라우드에 정리했어요\"}");
        assertThat(hits("엘엘엠")).isEqualTo(1);
        assertThat(hits("클라우드")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from meeting_terms where scope_type = 'WORKSPACE' and scope_id = ?", Integer.class,
                workspaceId)).isEqualTo(3);
    }

    @Test
    void 고친_단어는_같은_워크스페이스의_다른_폴더_회의도_받고_다른_워크스페이스는_받지_않는다() throws Exception {
        start();
        stt(1, "엘렘을 써서 정리해요", "엘렘을 써서 정리해요");
        call(user, patch("/api/meetings/" + meetingId + "/transcripts/1"), "{\"text\":\"LLM을 써서 정리해요\"}")
                .andExpect(status().isOk());

        Long sameWorkspace = createMeeting(folder(workspaceId, "개발", user), user, user);
        mockMvc.perform(get("/internal/meetings/" + sameWorkspace + "/terms")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.terms[?(@.pron == '엘엘엠')].display", contains("LLM")));
        Long otherWorkspace = createMeeting(folder(newId(), "기획", user), user, user);
        mockMvc.perform(get("/internal/meetings/" + otherWorkspace + "/terms")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.terms.length()").value(0));
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from meeting_terms where scope_type = 'FOLDER' and scope_id = ?", Integer.class,
                folderId)).isZero();
    }

    @Test
    void STT가_이미_바꾼_줄은_원문과_비교한다() throws Exception {
        start();
        stt(1, "LLM을 써요", "엘렘을 써요");
        call(user, patch("/api/meetings/" + meetingId + "/transcripts/1"), "{\"text\":\"LLM을 써요!\"}");
        assertThat(hits("엘엘엠")).isEqualTo(1);
    }

    @Test
    void AI_교정은_출처를_합쳐_두_번째에_켜고_같은_목록은_다시_세지_않는다() throws Exception {
        start();
        String heard = "{\"term\":\"Terraform\",\"heardAs\":\"테로폰\"}";
        internal(put("/internal/meetings/" + meetingId + "/transcript-terms"),
                "{\"meetingId\":%d,\"version\":1,\"final\":false,\"terms\":[%s]}".formatted(meetingId, heard))
                .andExpect(status().isNoContent());
        internal(put("/internal/meetings/" + meetingId + "/transcript-terms"),
                "{\"meetingId\":%d,\"version\":2,\"final\":false,\"terms\":[%s,{\"term\":\"리텐션\"}]}"
                        .formatted(meetingId, heard));
        assertThat(hits("테로폰")).isEqualTo(1);
        terms(null).andExpect(jsonPath("$.data.terms.length()").value(0));

        internal(post("/internal/meetings/" + meetingId + "/term-corrections"),
                "{\"corrections\":[{\"heard\":\"테로폰\",\"fixed\":\"Terraform\"},{\"heard\":\"배포\",\"fixed\":\"배포\"}]}")
                .andExpect(status().isNoContent());
        terms(null).andExpect(jsonPath("$.data.terms[*].pron", contains("테로폰")))
                .andExpect(jsonPath("$.data.terms[0].display").value("Terraform"))
                .andExpect(jsonPath("$.data.terms[0].hotword").value(false));

        internal(post("/internal/meetings/" + newId() + "/term-corrections"), "{\"corrections\":[]}")
                .andExpect(status().isNotFound());
        internal(post("/internal/meetings/" + meetingId + "/term-corrections"), "{\"corrections\":[{\"heard\":\"\"}]}")
                .andExpect(status().isBadRequest());
    }

    @Test
    void AI_교정이_준_영어의_한글_읽는_소리는_핫워드_발음이_된다() throws Exception {
        start();
        // 회의 중 교정(heardAs)과 회의록 교정(term-corrections)을 합쳐 두 번째에 켠다
        internal(put("/internal/meetings/" + meetingId + "/transcript-terms"),
                "{\"meetingId\":%d,\"version\":1,\"final\":false,\"terms\":[{\"term\":\"Terraform\",\"heardAs\":\"테로폰\",\"reading\":\"테라폼\"}]}"
                        .formatted(meetingId)).andExpect(status().isNoContent());
        internal(post("/internal/meetings/" + meetingId + "/term-corrections"),
                "{\"corrections\":[{\"heard\":\"테로폰\",\"fixed\":\"Terraform\",\"reading\":\"테라폼\"}]}")
                .andExpect(status().isNoContent());

        terms(null).andExpect(jsonPath("$.data.terms.length()").value(2))
                .andExpect(jsonPath("$.data.terms[?(@.pron == '테라폼')].display", contains("Terraform")))
                .andExpect(jsonPath("$.data.terms[?(@.pron == '테라폼')].hotword", contains(true)))
                .andExpect(jsonPath("$.data.terms[?(@.pron == '테로폰')].hotword", contains(false)));
        // reading이 100자를 넘으면 요청을 거절한다
        internal(post("/internal/meetings/" + meetingId + "/term-corrections"),
                "{\"corrections\":[{\"heard\":\"테로폰\",\"fixed\":\"Terraform\",\"reading\":\"%s\"}]}"
                        .formatted("가".repeat(101))).andExpect(status().isBadRequest());
    }

    private void start() throws Exception {
        call(user, post("/api/meetings/" + meetingId + "/start"), null).andExpect(status().isOk());
    }

    private void stt(int seq, String text, String raw) throws Exception {
        internal(post("/internal/meetings/" + meetingId + "/transcripts"), """
                {"segments":[{"seq":%d,"rev":1,"text":"%s","startMs":0,"endMs":1000,"final":true,"raw":"%s"}]}"""
                .formatted(seq, text, raw)).andExpect(status().isNoContent());
    }

    private ResultActions internal(MockHttpServletRequestBuilder request, String body) throws Exception {
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private int hits(String pron) {
        return jdbcTemplate.queryForObject(
                "select hit_count from meeting_terms where scope_type = 'WORKSPACE' and scope_id = ? and pron = ?",
                Integer.class, workspaceId, pron);
    }

    /** stt-service처럼 토큰 없이 부른다 */
    private ResultActions terms(Long since) throws Exception {
        var request = get("/internal/meetings/" + meetingId + "/terms");
        if (since != null) {
            request.param("since", since.toString());
        }
        return mockMvc.perform(request);
    }

    /** usedMinutes가 클수록 최근에 쓴 용어 */
    private void term(String scope, Long scopeId, String pron, String display, boolean hotword, boolean active,
                      int usedMinutes) {
        LocalDateTime usedAt = BASE.plusMinutes(usedMinutes);
        jdbcTemplate.update("""
                insert into meeting_terms (scope_type, scope_id, pron, display, hotword, source, hit_count, active,
                                           last_used_at, created_at, updated_at)
                values (?, ?, ?, ?, ?, 'MANUAL', 1, ?, ?, ?, ?)""",
                scope, scopeId, pron, display, hotword, active, usedAt, usedAt, usedAt);
    }

    private void version(String scope, Long scopeId, long version) {
        jdbcTemplate.update("insert into meeting_term_versions (scope_type, scope_id, version) values (?, ?, ?)",
                scope, scopeId, version);
    }
}
