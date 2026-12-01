package com.nineouting.backend.meeting.controller;

import com.nineouting.backend.common.web.response.ApiResponse;
import com.nineouting.backend.meeting.dto.LiveSummaryRequest;
import com.nineouting.backend.meeting.dto.ProgressEventRequest;
import com.nineouting.backend.meeting.dto.SttTermsResponse;
import com.nineouting.backend.meeting.dto.SttTicketOwnerResponse;
import com.nineouting.backend.meeting.dto.TranscriptSegmentsRequest;
import com.nineouting.backend.meeting.service.ConnectionTicketService;
import com.nineouting.backend.meeting.service.LiveSummaryService;
import com.nineouting.backend.meeting.service.MeetingTermService;
import com.nineouting.backend.meeting.service.ProgressEventService;
import com.nineouting.backend.meeting.service.TranscriptService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * stt-service·ai-service가 클러스터 안에서 부르는 주소 (docs/services/ai-integration.md 2장).
 * Gateway가 /internal을 외부로 열지 않는다.
 */
@RestController
@RequiredArgsConstructor
public class InternalSttController {

    private final ConnectionTicketService ticketService;
    private final TranscriptService transcriptService;
    private final ProgressEventService progressEventService;
    private final LiveSummaryService liveSummaryService;
    private final MeetingTermService meetingTermService;

    /** 2.1 음성 연결 입장권 확인. 한 번 쓰면 지운다. 없거나 만료면 401 INVALID_STT_TICKET */
    @PostMapping("/internal/stt-tickets/{ticket}/consume")
    public ApiResponse<SttTicketOwnerResponse> consumeTicket(@PathVariable String ticket) {
        return ApiResponse.ok(ticketService.consumeStt(ticket));
    }

    /** 2.2 전사 텍스트 저장 */
    @PostMapping("/internal/meetings/{meetingId}/transcripts")
    public ResponseEntity<Void> saveTranscripts(@PathVariable Long meetingId,
                                                @Valid @RequestBody TranscriptSegmentsRequest request) {
        transcriptService.saveFromStt(meetingId, request.segments());
        return ResponseEntity.noContent().build();
    }

    /** REQ-225 STT 용어 목록. since가 지금 버전과 같으면 본문 없이 304 */
    @GetMapping("/internal/meetings/{meetingId}/terms")
    public ResponseEntity<ApiResponse<SttTermsResponse>> terms(@PathVariable Long meetingId,
                                                              @RequestParam(required = false) Long since) {
        return meetingTermService.forStt(meetingId, since)
                .map(terms -> ResponseEntity.ok(ApiResponse.ok(terms)))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_MODIFIED).build());
    }

    /** 2.5 ai-service가 보내는 회의 중 요약 (ai-service docs/api/output-contract.md) */
    @PutMapping("/internal/meetings/{meetingId}/live-summary")
    public ResponseEntity<Void> receiveLiveSummary(@PathVariable Long meetingId,
                                                   @Valid @RequestBody LiveSummaryRequest request) {
        liveSummaryService.receive(meetingId, request);
        return ResponseEntity.noContent().build();
    }

    /** 2.3 회의 진행 알림 */
    @PostMapping("/internal/meetings/{meetingId}/events")
    public ResponseEntity<Void> recordEvent(@PathVariable Long meetingId,
                                            @Valid @RequestBody ProgressEventRequest request) {
        progressEventService.record(meetingId, request.event(), request.atMs());
        return ResponseEntity.noContent().build();
    }
}
