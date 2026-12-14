package com.nineouting.backend.meeting.service;

import com.nineouting.backend.common.event.meeting.MeetingFinished;
import com.nineouting.backend.common.outbox.OutboxEventWriter;
import com.nineouting.backend.common.web.error.BusinessException;
import com.nineouting.backend.common.web.error.CommonErrorCode;
import com.nineouting.backend.meeting.domain.Agenda;
import com.nineouting.backend.meeting.domain.AiFeed;
import com.nineouting.backend.meeting.domain.LineAgenda;
import com.nineouting.backend.meeting.domain.Meeting;
import com.nineouting.backend.meeting.domain.MeetingAttendee;
import com.nineouting.backend.meeting.domain.MeetingStatus;
import com.nineouting.backend.meeting.domain.PendingAgenda;
import com.nineouting.backend.meeting.domain.PendingAgendaStatus;
import com.nineouting.backend.meeting.dto.AddAgendaRequest;
import com.nineouting.backend.meeting.dto.AgendaResponse;
import com.nineouting.backend.meeting.dto.DecisionPoints;
import com.nineouting.backend.meeting.dto.RoomMessage;
import com.nineouting.backend.meeting.error.MeetingErrorCode;
import com.nineouting.backend.meeting.repository.AgendaRepository;
import com.nineouting.backend.meeting.repository.AiFeedRepository;
import com.nineouting.backend.meeting.repository.LineAgendaRepository;
import com.nineouting.backend.meeting.repository.MeetingAttendeeRepository;
import com.nineouting.backend.meeting.repository.MeetingRepository;
import com.nineouting.backend.meeting.repository.PendingAgendaRepository;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 회의 진행 중 상태 바꾸기 (1차): 시작, 안건 추가, 다음 회의로 넘기기, 마무리.
 * 전사 텍스트는 TranscriptService, ai-service로 밀어 주기는 AiFeedJob. 안건 보드는 2차 (docs/services/meeting-service.md 0장).
 */
@Service
@RequiredArgsConstructor
public class MeetingProgressService {

    private final AgendaRepository agendaRepository;
    private final AiFeedRepository aiFeedRepository;
    private final AgendaBoardService agendaBoardService;
    private final LineAgendaRepository lineAgendaRepository;
    private final PendingAgendaRepository pendingAgendaRepository;
    private final MeetingAttendeeRepository attendeeRepository;
    private final MeetingRepository meetingRepository;
    private final MeetingAccess access;
    private final OutboxEventWriter outboxEventWriter;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    /** REQ-076. 회의록 작성자만, 예정 상태면 언제든 */
    @Transactional
    public void start(Long meetingId, Long userId) {
        // 먼저 잠그고 읽는다: 두 탭에서 동시에 눌러도 나중 요청은 앞 요청이 끝난 뒤의 상태(진행 중)를 보고 409를 받는다.
        // 잠그지 않으면 둘 다 '예정'으로 보고 통과해 ai_feeds를 두 번 넣다가 500이 난다
        meetingRepository.findForUpdate(meetingId);
        Meeting meeting = access.requireWriter(meetingId, userId);
        if (!meeting.is(MeetingStatus.SCHEDULED)) {
            throw new BusinessException(MeetingErrorCode.MEETING_ALREADY_STARTED);
        }
        // 회의를 만들 때는 안건을 비워 둘 수 있어 시작할 때 확인한다 (디자인 Version02)
        if (agendaRepository.findByMeetingIdOrderByPosition(meetingId).isEmpty()) {
            throw new BusinessException(MeetingErrorCode.MEETING_NO_AGENDA);
        }
        LocalDateTime now = LocalDateTime.now(clock);
        meeting.start(now);
        // QA 152 참여자는 회의방에 실제로 들어온 사람만 남긴다 (예전에 초대로 넣은 사람은 지운다)
        attendeeRepository.deleteByMeetingIdIn(List.of(meetingId));
        // 회의 알림·전사 줄을 ai-service로 밀어 주기 시작한다 (AiFeedJob). 안건 목록을 먼저 보낸다 (안건 보드)
        aiFeedRepository.save(new AiFeed(meetingId, now));
        agendaBoardService.sendAgendasToAi(meetingId);
    }

    /** REQ-084. 회의록 작성자, 진행 중. 녹음·경과 시간이 멈춘다 (음성은 브라우저가 STT에 멈춤을 보낸다) */
    @Transactional
    public void pause(Long meetingId, Long userId) {
        Meeting meeting = access.requireWriterInProgress(meetingId, userId);
        if (meeting.isPaused()) {
            throw new BusinessException(MeetingErrorCode.MEETING_ALREADY_PAUSED);
        }
        meeting.pause(LocalDateTime.now(clock));
        events.publishEvent(RoomEvent.send(meetingId, RoomMessage.paused()));
    }

    /** REQ-084. 회의록 작성자, 진행 중 */
    @Transactional
    public void resume(Long meetingId, Long userId) {
        Meeting meeting = access.requireWriterInProgress(meetingId, userId);
        if (!meeting.isPaused()) {
            throw new BusinessException(MeetingErrorCode.MEETING_NOT_PAUSED);
        }
        meeting.resume(LocalDateTime.now(clock));
        events.publishEvent(RoomEvent.send(meetingId, RoomMessage.resumed()));
    }

    /** REQ-090. 회의록 작성자, 진행 중. 맨 뒤에 붙인다. */
    @Transactional
    public AgendaResponse addAgenda(Long meetingId, Long userId, AddAgendaRequest request) {
        access.requireWriterInProgress(meetingId, userId);
        List<Agenda> agendas = agendaRepository.findByMeetingIdOrderByPosition(meetingId);
        int position = agendas.isEmpty() ? 0 : agendas.getLast().getPosition() + 1;
        Agenda agenda = agendaRepository.save(new Agenda(meetingId, position, request.title(), request.decisionPoints(),
                null, true));
        // 새 안건 제안을 받아들여 등록한 것도 이것으로 알린다 (ai-service가 떠 있던 제안을 거둔다, REQ-091)
        agendaBoardService.agendasChanged(meetingId);
        return AgendaResponse.from(agenda);
    }

    /** REQ-173 회의 중 안건 이름 고치기. 회의록 작성자만 */
    @Transactional
    public AgendaResponse renameAgenda(Long meetingId, Long userId, Long agendaId, String title) {
        access.requireWriterInProgress(meetingId, userId);
        Agenda agenda = agendaOf(meetingId, agendaId);
        agenda.rename(title);
        agendaBoardService.agendasChanged(meetingId);
        return AgendaResponse.from(agenda);
    }

    /** 회의 중 결정할 사항 더하기. 회의록 작성자만, 안건당 5개까지. ai-service에 안건 목록을 다시 보낸다 */
    @Transactional
    public AgendaResponse addDecisionPoint(Long meetingId, Long userId, Long agendaId, String content) {
        access.requireWriterInProgress(meetingId, userId);
        Agenda agenda = agendaOf(meetingId, agendaId);
        if (agenda.decisionPointCount() >= DecisionPoints.MAX_COUNT) {
            throw new BusinessException(MeetingErrorCode.DECISION_POINT_LIMIT_EXCEEDED);
        }
        agenda.addDecisionPoint(content);
        agendaRepository.flush();
        agendaBoardService.agendasChanged(meetingId);
        return AgendaResponse.from(agenda);
    }

    /**
     * REQ-173 회의 중 안건 삭제. 회의록 작성자만, 1개는 남긴다.
     * 이 안건으로 나뉜 줄은 "해당 없음"으로 돌리고, 남은 안건에서 불러온 안건이면 다시 대기로 돌린다.
     */
    @Transactional
    public void deleteAgenda(Long meetingId, Long userId, Long agendaId) {
        access.requireWriterInProgress(meetingId, userId);
        Agenda agenda = agendaOf(meetingId, agendaId);
        if (agendaRepository.findByMeetingIdOrderByPosition(meetingId).size() <= 1) {
            throw new BusinessException(MeetingErrorCode.LAST_AGENDA_UNDELETABLE);
        }
        lineAgendaRepository.findByMeetingIdAndAgendaId(meetingId, agendaId).forEach(line -> line.correct(null));
        if (agenda.getPendingAgendaId() != null) {
            pendingAgendaRepository.findByIdForUpdate(agenda.getPendingAgendaId())
                    .filter(pending -> pending.isTakenBy(meetingId))
                    .ifPresent(PendingAgenda::release);
        }
        agendaRepository.delete(agenda);
        agendaBoardService.agendasChanged(meetingId);
    }

    private Agenda agendaOf(Long meetingId, Long agendaId) {
        return agendaRepository.findById(agendaId)
                .filter(agenda -> agenda.getMeetingId().equals(meetingId))
                .orElseThrow(() -> new BusinessException(CommonErrorCode.NOT_FOUND));
    }

    /**
     * REQ-094. 고른 안건을 폴더의 남은 안건으로 저장한다.
     * 남은 안건에서 불러온 안건이면 같은 줄을 다시 대기로 돌리고, 이미 넘긴 안건은 다시 넘기지 않는다.
     */
    @Transactional
    public void carryOver(Long meetingId, Long userId, List<Long> agendaIds) {
        Meeting meeting = access.requireWriterInProgress(meetingId, userId);
        Map<Long, Agenda> agendas = agendaRepository.findByMeetingIdOrderByPosition(meetingId).stream()
                .collect(Collectors.toMap(Agenda::getId, Function.identity()));
        LocalDateTime now = LocalDateTime.now(clock);
        for (Long agendaId : agendaIds.stream().distinct().toList()) {
            Agenda agenda = agendas.get(agendaId);
            if (agenda == null) {
                throw new BusinessException(CommonErrorCode.NOT_FOUND);
            }
            if (agenda.getPendingAgendaId() == null) {
                PendingAgenda pending = pendingAgendaRepository.save(new PendingAgenda(meeting.getWorkspaceId(),
                        meeting.getFolderId(), agenda.getTitle(), agenda.decisionPointContents(), meetingId, now));
                agenda.linkPendingAgenda(pending.getId());
                continue;
            }
            pendingAgendaRepository.findByIdForUpdate(agenda.getPendingAgendaId())
                    .filter(pending -> pending.isTakenBy(meetingId))
                    .ifPresent(pending -> pending.carryAgain(meetingId, now));
        }
    }

    /**
     * REQ-098. 회의록 작성자, 진행 중 → 끝남. 불러와서 다시 넘기지 않은 남은 안건은 처리됨.
     * minutes-service가 회의록(작성 중)을 만들도록 MeetingFinished를 남긴다.
     */
    @Transactional
    public void finish(Long meetingId, Long userId) {
        finish(access.requireWriterInProgress(meetingId, userId));
    }

    /** REQ-217. 관리자가 멈춘 회의를 마무리한다. 작성자가 마무리한 것과 같이 회의록을 만들고 회의방을 닫는다 */
    @Transactional
    public void finishByAdmin(Long meetingId) {
        Meeting meeting = meetingRepository.findById(meetingId)
                .filter(found -> !found.isTrashed())
                .orElseThrow(() -> new BusinessException(CommonErrorCode.NOT_FOUND));
        if (!meeting.is(MeetingStatus.IN_PROGRESS)) {
            throw new BusinessException(MeetingErrorCode.MEETING_NOT_IN_PROGRESS);
        }
        finish(meeting);
    }

    private void finish(Meeting meeting) {
        Long meetingId = meeting.getId();
        meeting.finish(LocalDateTime.now(clock));
        pendingAgendaRepository.findByTakenMeetingIdAndStatus(meetingId, PendingAgendaStatus.IN_PROGRESS)
                .forEach(PendingAgenda::done);

        List<Long> attendees = attendeeRepository.findByMeetingIdOrderById(meetingId).stream()
                .map(MeetingAttendee::getUserId)
                .toList();
        // 회의방(전사 텍스트 중계)은 마무리와 함께 닫는다
        events.publishEvent(RoomEvent.closeAfter(meetingId, RoomMessage.finished()));
        outboxEventWriter.append(MeetingFinished.TOPIC, meetingId.toString(), MeetingFinished.TYPE,
                new MeetingFinished(meetingId, meeting.getWorkspaceId(), meeting.getFolderId(), meeting.getTitle(),
                        meeting.getStartAt(), meeting.getLocation(), meeting.getWriterUserId(), attendees,
                        meeting.getTemplateId()));
    }
}
