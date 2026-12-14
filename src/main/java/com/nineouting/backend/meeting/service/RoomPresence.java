package com.nineouting.backend.meeting.service;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * QA 152 지금 회의방에 들어와 있는 사람 (Redis).
 * 인스턴스가 여러 개라 연결마다 Redis 정렬 집합(회의별)에 "사용자:연결" 을 넣고, 점수는 만료 시각으로 둔다.
 * 연결이 열려 있는 동안 인스턴스가 주기적으로 만료 시각을 늘린다. 인스턴스가 죽어 나가기를 못 지워도 만료 시각이 지나면 빠진다.
 * Redis가 안 되면 화면에 못 보일 뿐 회의는 이어 가야 해서, 실패는 로그만 남기고 넘어간다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RoomPresence {

    static final String KEY_PREFIX = "nineouting:meeting:presence:";
    /** 늘리는 주기(30초)의 세 배. 두 번 놓쳐도 빠지지 않는다 */
    static final Duration TTL = Duration.ofSeconds(90);

    private final StringRedisTemplate redis;
    private final Clock clock;
    /** 이 인스턴스에 열린 연결: 연결 ID → (회의, 사용자) */
    private final Map<String, Connection> local = new ConcurrentHashMap<>();

    /** @return 들어온 뒤 지금 회의방에 있는 사람. Redis가 안 되면 빈 값 */
    public Optional<List<Long>> join(Long meetingId, Long userId, String connectionId) {
        Connection connection = new Connection(meetingId, userId, connectionId);
        local.put(connectionId, connection);
        try {
            touch(connection);
            return Optional.of(read(meetingId));
        } catch (DataAccessException e) {
            log.warn("회의방 접속자 기록 실패 (meetingId={}): {}", meetingId, e.getMessage());
            return Optional.empty();
        }
    }

    /** @return 나간 뒤 지금 회의방에 있는 사람. Redis가 안 되면 빈 값 */
    public Optional<List<Long>> leave(String connectionId) {
        Connection connection = local.remove(connectionId);
        if (connection == null) {
            return Optional.empty();
        }
        try {
            redis.opsForZSet().remove(key(connection.meetingId()), connection.member());
            return Optional.of(read(connection.meetingId()));
        } catch (DataAccessException e) {
            log.warn("회의방 접속자 지우기 실패 (meetingId={}): {}", connection.meetingId(), e.getMessage());
            return Optional.empty();
        }
    }

    /** 지금 회의방에 있는 사람 (사용자 번호 순). Redis가 안 되면 빈 값 */
    public Optional<List<Long>> present(Long meetingId) {
        try {
            return Optional.of(read(meetingId));
        } catch (DataAccessException e) {
            log.warn("회의방 접속자 조회 실패 (meetingId={}): {}", meetingId, e.getMessage());
            return Optional.empty();
        }
    }

    /** 열려 있는 연결의 만료 시각을 늘린다 */
    @Scheduled(fixedDelayString = "${nineouting.meeting.presence-refresh-interval:30s}")
    public void refresh() {
        for (Connection connection : local.values()) {
            try {
                touch(connection);
            } catch (DataAccessException e) {
                log.warn("회의방 접속자 갱신 실패 (meetingId={}): {}", connection.meetingId(), e.getMessage());
                return;
            }
        }
    }

    private void touch(Connection connection) {
        String key = key(connection.meetingId());
        redis.opsForZSet().add(key, connection.member(), clock.millis() + TTL.toMillis());
        redis.expire(key, TTL);
    }

    private List<Long> read(Long meetingId) {
        Set<String> members = redis.opsForZSet().rangeByScore(key(meetingId), clock.millis(), Double.POSITIVE_INFINITY);
        if (members == null) {
            return List.of();
        }
        return members.stream()
                .map(member -> Long.valueOf(member.substring(0, member.indexOf(':'))))
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .toList();
    }

    private static String key(Long meetingId) {
        return KEY_PREFIX + meetingId;
    }

    private record Connection(Long meetingId, Long userId, String connectionId) {

        String member() {
            return userId + ":" + connectionId;
        }
    }
}
