package com.nineouting.backend.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.nineouting.backend.common.event.EventEnvelope;
import com.nineouting.backend.common.event.workspace.FolderDeleted;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

/** 실제 SNS 토픽에 FolderDeleted를 넣고 inbox → 처리기 → 삭제까지 확인한다 (REQ-058) */
class FolderDeletedTest extends ApiTestSupport {

    private static final Duration WAIT = Duration.ofSeconds(20);

    @Autowired
    LocalMessaging messaging;

    @Autowired
    JsonMapper jsonMapper;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Test
    void 폴더가_지워지면_그_안의_회의와_남은_안건과_STT_용어를_지운다() throws Exception {
        Long workspaceId = newId();
        Long user = newId();
        Long deleted = folder(workspaceId, "지울 폴더", user);
        Long kept = folder(workspaceId, "남길 폴더", user);
        Long deletedMeeting = createMeeting(deleted, user, user);
        Long keptMeeting = createMeeting(kept, user, user);
        call(user, post("/api/meetings/" + deletedMeeting + "/start"), null);
        Long agendaId = id(call(user, get("/api/meetings/" + deletedMeeting), null), "$.data.agendas[0].agendaId");
        call(user, post("/api/meetings/" + deletedMeeting + "/carry-over"), "{\"agendaIds\":[%d]}".formatted(agendaId));

        term(deleted);
        term(kept);

        messaging.publish(FolderDeleted.TOPIC, null, jsonMapper.writeValueAsString(EventEnvelope.of(FolderDeleted.TYPE,
                "test", null, new FolderDeleted(workspaceId, List.of(deleted)))));

        await(deletedMeeting, user);
        call(user, get("/api/folders/" + deleted + "/pending-agendas"), null)
                .andExpect(jsonPath("$.data.length()").value(0));
        call(user, get("/api/meetings/" + keptMeeting), null).andExpect(status().isOk());
        assertThat(termCount(deleted)).isZero();
        assertThat(termCount(kept)).isEqualTo(2);
    }

    private void term(Long folderId) {
        term("FOLDER", folderId);
    }

    /** 용어 1개와 버전 1줄 */
    private void term(String scope, Long scopeId) {
        jdbcTemplate.update("""
                insert into meeting_terms (scope_type, scope_id, pron, display, hotword, source, hit_count, active,
                                           last_used_at, created_at, updated_at)
                values (?, ?, '엘엘엠', 'LLM', true, 'USER', 1, true, now(), now(), now())""", scope, scopeId);
        jdbcTemplate.update("insert into meeting_term_versions (scope_type, scope_id, version) values (?, ?, 1)",
                scope, scopeId);
    }

    private int termCount(Long folderId) {
        return termCount("FOLDER", folderId);
    }

    private int termCount(String scope, Long scopeId) {
        return jdbcTemplate.queryForObject("""
                select (select count(*) from meeting_terms where scope_type = ? and scope_id = ?)
                     + (select count(*) from meeting_term_versions where scope_type = ? and scope_id = ?)""",
                Integer.class, scope, scopeId, scope, scopeId);
    }

    @Test
    void 워크스페이스를_지운_것이면_워크스페이스_STT_용어도_지운다() throws Exception {
        Long workspaceId = newId();
        Long user = newId();
        Long folderId = folder(workspaceId, "지울 폴더", user);
        Long meetingId = createMeeting(folderId, user, user);
        Long keptWorkspace = newId();
        term("WORKSPACE", workspaceId);
        term("WORKSPACE", keptWorkspace);

        // 칸이 없던 예전 메시지(폴더만 지움)는 워크스페이스 용어를 두고
        Long otherFolder = folder(workspaceId, "다른 폴더", user);
        Long otherMeeting = createMeeting(otherFolder, user, user);
        messaging.publish(FolderDeleted.TOPIC, null, """
                {"eventId":"%s","eventType":"FolderDeleted","source":"test","occurredAt":"2026-12-01T10:00:00Z",
                 "payload":{"workspaceId":%d,"folderIds":[%d]}}""".formatted(java.util.UUID.randomUUID(), workspaceId,
                otherFolder));
        await(otherMeeting, user);
        assertThat(termCount("WORKSPACE", workspaceId)).isEqualTo(2);

        messaging.publish(FolderDeleted.TOPIC, null, jsonMapper.writeValueAsString(EventEnvelope.of(FolderDeleted.TYPE,
                "test", null, new FolderDeleted(workspaceId, List.of(folderId), true))));
        await(meetingId, user);
        assertThat(termCount("WORKSPACE", workspaceId)).isZero();
        assertThat(termCount("WORKSPACE", keptWorkspace)).isEqualTo(2);
    }

    private void await(Long meetingId, Long userId) throws Exception {
        Instant deadline = Instant.now().plus(WAIT);
        while (Instant.now().isBefore(deadline)) {
            int status = call(userId, get("/api/meetings/" + meetingId), null).andReturn().getResponse().getStatus();
            if (status == 404) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError(WAIT + " 안에 회의가 지워지지 않았습니다");
    }
}
