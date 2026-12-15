package com.nineouting.backend.meeting.service;

import com.nineouting.backend.meeting.domain.MeetingAttendee;
import com.nineouting.backend.meeting.dto.RoomMessage;
import com.nineouting.backend.meeting.repository.MeetingAttendeeRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

/**
 * QA 152 회의방에 들어오고 나갈 때 (MeetingRoomHub가 알린다).
 * 들어온 사람은 회의 참여자(meeting_attendees)로 남기고, 바뀐 접속자를 회의방 모두에게 알린다.
 * 끝난 회의의 참여자는 이 기록이다 (회의록 참석자, MeetingFinished).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RoomPresenceListener {

    private final RoomPresence presence;
    private final MeetingAttendeeRepository attendeeRepository;
    private final RoomFanout fanout;

    @EventListener
    public void joined(RoomJoined event) {
        record(event.meetingId(), event.userId());
        presence.join(event.meetingId(), event.userId(), event.connectionId())
                .ifPresent(userIds -> fanout.publish(RoomEvent.send(event.meetingId(), RoomMessage.presence(userIds))));
    }

    @EventListener
    public void left(RoomLeft event) {
        presence.leave(event.connectionId())
                .ifPresent(userIds -> fanout.publish(RoomEvent.send(event.meetingId(), RoomMessage.presence(userIds))));
    }

    private void record(Long meetingId, Long userId) {
        if (attendeeRepository.existsByMeetingIdAndUserId(meetingId, userId)) {
            return;
        }
        try {
            attendeeRepository.save(new MeetingAttendee(meetingId, userId));
        } catch (DataIntegrityViolationException e) {
            // 같은 사람이 두 탭으로 동시에 들어오면 한쪽만 남는다
            log.debug("이미 기록된 회의 참여자 (meetingId={}, userId={})", meetingId, userId);
        }
    }

    /** 회의방 연결이 열림 */
    public record RoomJoined(Long meetingId, Long userId, String connectionId) {
    }

    /** 회의방 연결이 닫힘 */
    public record RoomLeft(Long meetingId, String connectionId) {
    }
}
