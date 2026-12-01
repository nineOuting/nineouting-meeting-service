package com.nineouting.backend.meeting;

import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDateTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;

/** REQ-225 STT 용어 목록: 폴더, 워크스페이스 용어 합치기와 버전 (304) */
class SttTermsTest extends ApiTestSupport {

    private static final LocalDateTime BASE = LocalDateTime.of(2026, 12, 1, 10, 0);

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long workspaceId;
    private Long folderId;
    private Long meetingId;

    @BeforeEach
    void setUp() throws Exception {
        Long user = newId();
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
