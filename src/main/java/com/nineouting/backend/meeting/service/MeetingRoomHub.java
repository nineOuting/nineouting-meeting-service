package com.nineouting.backend.meeting.service;

import com.nineouting.backend.meeting.dto.RoomMessage;
import jakarta.websocket.Session;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.json.JsonMapper;

/**
 * 회의방 WebSocket (REQ-079, 083): 참석자 화면에 전사 텍스트와 수정본을 실시간으로 보낸다.
 * 연결 권한은 RoomTicketInterceptor가 입장권으로 확인한다. 브라우저는 받기만 하고, 보내는 메시지는 무시한다.
 * 이 인스턴스에 연결된 참석자에게만 보낸다. 다른 인스턴스에 붙은 참석자에게는 RoomFanout(Redis Pub/Sub)이 나눠 준다.
 * ai-service 상태(aiStatus)는 인스턴스마다 직접 확인해 자기 연결에 보낸다 (AiHealthMonitor).
 * 들어오고 나가면 알려 지금 접속자와 회의 참여자를 남긴다 (QA 152, RoomPresenceListener).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MeetingRoomHub extends TextWebSocketHandler {

    /** 연결할 때 RoomTicketInterceptor가 넣는 속성 */
    public static final String MEETING_ID = "meetingId";
    public static final String USER_ID = "userId";
    /** 느린 브라우저 하나 때문에 다른 참석자 전송이 밀리지 않게 한다 */
    private static final int SEND_TIME_LIMIT_MS = 5_000;
    private static final int BUFFER_SIZE_LIMIT = 512 * 1024;
    /**
     * Tomcat이 막힌 연결에 보내기를 기다리는 시간 (기본 20초). 보내는 스레드를 다른 회의와 나눠 쓰므로 짧게 둔다.
     * 넘으면 보내기가 실패하고 그 연결을 정리한다 (브라우저는 다시 연결하며 놓친 것을 다시 읽는다)
     */
    static final String BLOCKING_SEND_TIMEOUT = "org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT";
    static final long BLOCKING_SEND_TIMEOUT_MS = 5_000L;

    private final JsonMapper jsonMapper;
    private final ApplicationEventPublisher events;
    private final Map<Long, Set<WebSocketSession>> rooms = new ConcurrentHashMap<>();
    /** 지금 ai-service 상태. 회의방에 들어오면 한 번 보낸다. 아직 모르면 null */
    private volatile RoomMessage aiStatus;

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        Long meetingId = (Long) session.getAttributes().get(MEETING_ID);
        if (session instanceof NativeWebSocketSession nativeSession) {
            Session tomcat = nativeSession.getNativeSession(Session.class);
            if (tomcat != null) {
                tomcat.getUserProperties().put(BLOCKING_SEND_TIMEOUT, BLOCKING_SEND_TIMEOUT_MS);
            }
        }
        WebSocketSession decorated = new ConcurrentWebSocketSessionDecorator(session, SEND_TIME_LIMIT_MS,
                BUFFER_SIZE_LIMIT);
        rooms.computeIfAbsent(meetingId, id -> ConcurrentHashMap.newKeySet()).add(decorated);
        RoomMessage current = aiStatus;
        if (current != null) {
            sendTo(meetingId, decorated, new TextMessage(jsonMapper.writeValueAsString(current)));
        }
        events.publishEvent(new RoomPresenceListener.RoomJoined(meetingId, (Long) session.getAttributes().get(USER_ID), session.getId()));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Long meetingId = (Long) session.getAttributes().get(MEETING_ID);
        remove(meetingId, session);
        events.publishEvent(new RoomPresenceListener.RoomLeft(meetingId, session.getId()));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        // 화면 → 서버로 보낼 것은 없다 (수정·삭제는 REST API)
    }

    public void send(Long meetingId, RoomMessage message) {
        Set<WebSocketSession> sessions = rooms.get(meetingId);
        if (sessions == null || sessions.isEmpty()) {
            return;
        }
        sendText(meetingId, sessions, new TextMessage(jsonMapper.writeValueAsString(message)));
    }

    /** 이미 JSON으로 만든 메시지를 그대로 보낸다 (RoomFanout이 Redis에서 받은 것) */
    public void sendJson(Long meetingId, String json) {
        Set<WebSocketSession> sessions = rooms.get(meetingId);
        if (sessions == null || sessions.isEmpty()) {
            return;
        }
        sendText(meetingId, sessions, new TextMessage(json));
    }

    private void sendText(Long meetingId, Set<WebSocketSession> sessions, TextMessage text) {
        for (WebSocketSession session : sessions) {
            sendTo(meetingId, session, text);
        }
    }

    /** ai-service 상태가 바뀌면 열려 있는 모든 회의방에 알린다 */
    public void changeAiStatus(boolean available) {
        aiStatus = RoomMessage.aiStatus(available);
        rooms.keySet().forEach(meetingId -> send(meetingId, aiStatus));
    }

    private void sendTo(Long meetingId, WebSocketSession session, TextMessage text) {
        try {
            session.sendMessage(text);
        } catch (IOException | IllegalStateException e) {
            log.debug("회의방 전송 실패, 연결을 정리합니다 (meetingId={}): {}", meetingId, e.getMessage());
            remove(meetingId, session);
        }
    }

    /** 회의가 마무리되면 연결을 모두 닫는다 */
    public void close(Long meetingId) {
        Set<WebSocketSession> sessions = rooms.remove(meetingId);
        if (sessions == null) {
            return;
        }
        for (WebSocketSession session : sessions) {
            try {
                session.close(CloseStatus.NORMAL);
            } catch (IOException e) {
                log.debug("회의방 연결 닫기 실패 (meetingId={}): {}", meetingId, e.getMessage());
            }
        }
    }

    int connectionCount(Long meetingId) {
        return rooms.getOrDefault(meetingId, Set.of()).size();
    }

    private void remove(Long meetingId, WebSocketSession session) {
        rooms.computeIfPresent(meetingId, (id, sessions) -> {
            sessions.removeIf(stored -> stored == session || stored.getId().equals(session.getId()));
            return sessions.isEmpty() ? null : sessions;
        });
    }
}
