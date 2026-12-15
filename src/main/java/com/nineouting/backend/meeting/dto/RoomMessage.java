package com.nineouting.backend.meeting.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 회의방 WebSocket으로 참석자 화면에 보내는 메시지 (docs/services/meeting-service.md 4.3.2).
 * <ul>
 *   <li>transcript: STT가 보낸 줄이 반영됨 (말하는 중인 줄도 포함, 같은 seq는 통째로 바꾼다)</li>
 *   <li>transcriptEdited: 회의록 작성자가 고침 (REQ-083)</li>
 *   <li>transcriptDeleted: 회의록 작성자가 지움 (seq, rev)</li>
 *   <li>paused / resumed: 회의록 작성자가 회의를 멈춤·재개 (REQ-084)</li>
 *   <li>liveSummary: ai-service가 보낸 회의 중 요약이 바뀜 (REQ-085). 늦게 들어오면 GET /live-summary로 지금 것을 본다</li>
 *   <li>agendaBoard: ai-service가 보낸 안건 보드가 바뀜 (REQ-085~097, 124~126). data = 보드 JSON 그대로
 *       (ai-service docs/api/agenda-*.md). 늦게 들어오면 GET /agenda-board로 지금 것을 본다</li>
 *   <li>agendas: 회의 중 안건·결정할 사항이 바뀜 (추가, 이름 바꾸기, 삭제). 내용은 없다.
 *       받으면 GET /api/meetings/{id}로 안건 목록을 다시 받는다</li>
 *   <li>agendaClassification: 줄별 안건 분류가 바뀜 (REQ-089). data = {version, currentAgendaId, final, lines[{seq, agendaId}]}</li>
 *   <li>lineAgenda: 회의록 작성자가 줄의 안건을 고침. data = {seq, agendaId, corrected: true}</li>
 *   <li>transcriptTerms: ai-service가 보낸 전사 속 용어 목록이 바뀜 (REQ-191). data = 받은 JSON 그대로
 *       (ai-service 전사 속 용어 목록 API 명세). 늦게 들어오면 GET /transcript-terms로 지금 것을 본다</li>
 *   <li>presence: 회의방에 누가 들어오거나 나감 (QA 152). data = 지금 들어와 있는 사용자 번호 목록</li>
 *   <li>finished: 회의가 마무리됨. 서버가 연결을 닫는다</li>
 *   <li>todoChecks: 할 일 완료 체크가 바뀜. data = 체크한 할 일 항목 번호 목록</li>
 *   <li>aiStatus: ai-service가 멈추거나(available=false) 돌아옴 → 화면에 "AI 일시 중단" 표시 (REQ-082).
 *       회의방에 들어오면 지금 상태를 한 번 보낸다</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record RoomMessage(String type, TranscriptLineResponse line, Integer seq, Integer rev, Boolean available,
                          LiveSummaryResponse liveSummary, Object data) {

    public static RoomMessage transcript(TranscriptLineResponse line) {
        return new RoomMessage("transcript", line, null, null, null, null, null);
    }

    public static RoomMessage transcriptEdited(TranscriptLineResponse line) {
        return new RoomMessage("transcriptEdited", line, null, null, null, null, null);
    }

    public static RoomMessage transcriptDeleted(int seq, int rev) {
        return new RoomMessage("transcriptDeleted", null, seq, rev, null, null, null);
    }

    public static RoomMessage paused() {
        return new RoomMessage("paused", null, null, null, null, null, null);
    }

    public static RoomMessage resumed() {
        return new RoomMessage("resumed", null, null, null, null, null, null);
    }

    public static RoomMessage aiStatus(boolean available) {
        return new RoomMessage("aiStatus", null, null, null, available, null, null);
    }

    public static RoomMessage liveSummary(LiveSummaryResponse summary) {
        return new RoomMessage("liveSummary", null, null, null, null, summary, null);
    }

    public static RoomMessage agendaBoard(Object board) {
        return new RoomMessage("agendaBoard", null, null, null, null, null, board);
    }

    public static RoomMessage agendas() {
        return new RoomMessage("agendas", null, null, null, null, null, null);
    }

    public static RoomMessage agendaClassification(Object classification) {
        return new RoomMessage("agendaClassification", null, null, null, null, null, classification);
    }

    public static RoomMessage lineAgenda(Object lineAgenda) {
        return new RoomMessage("lineAgenda", null, null, null, null, null, lineAgenda);
    }

    public static RoomMessage transcriptTerms(Object terms) {
        return new RoomMessage("transcriptTerms", null, null, null, null, null, terms);
    }

    /** 완료로 체크한 할 일 항목 번호 전체 */
    public static RoomMessage todoChecks(Object itemIds) {
        return new RoomMessage("todoChecks", null, null, null, null, null, itemIds);
    }

    /** 지금 회의방에 들어와 있는 사용자 번호 전체 */
    public static RoomMessage presence(Object userIds) {
        return new RoomMessage("presence", null, null, null, null, null, userIds);
    }

    public static RoomMessage finished() {
        return new RoomMessage("finished", null, null, null, null, null, null);
    }
}
