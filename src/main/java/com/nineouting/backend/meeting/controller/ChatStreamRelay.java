package com.nineouting.backend.meeting.controller;

import com.nineouting.backend.meeting.client.ChatStreamListener;
import com.nineouting.backend.meeting.dto.ChatAnswerResponse;
import com.nineouting.backend.meeting.service.ChatService;
import com.nineouting.backend.meeting.service.ChatStreamClosedException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 회의 중 챗봇 답을 화면에 흘려 보낸다 (SCRUM-472, ai-service docs/api/rag-chat-stream-contract.md 7.1).
 * ai-service를 기다리는 동안(최대 60초) 요청 스레드를 잡지 않도록 이 클래스의 스레드에서 돌린다.
 * 화면에 보내는 것: delta(답 조각), 주석 줄 ping(연결 유지), done(마지막에 한 번, POST /chat의 data와 같은 모양).
 */
@Slf4j
@Component
class ChatStreamRelay {

    /** ai-service는 60초, 읽기 시간 제한(chat-timeout)은 65초. 그보다 조금 길게 둔다 */
    static final Duration TIMEOUT = Duration.ofSeconds(70);
    /** 동시에 흘려 보내는 질문 수 상한 (추정: 회의 중 챗봇 동시 질문이 이보다 많지 않다고 봄). 넘으면 바로 실패로 답한다 */
    static final int MAX_STREAMS = 64;
    private static final String UNAVAILABLE = "unavailable";

    private final ChatService chatService;
    private final ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();

    ChatStreamRelay(ChatService chatService) {
        this.chatService = chatService;
        executor.setThreadNamePrefix("chat-stream-");
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(MAX_STREAMS);
        executor.setQueueCapacity(0);
        executor.initialize();
    }

    SseEmitter start(ChatService.Prepared prepared) {
        SseEmitter emitter = new SseEmitter(TIMEOUT.toMillis());
        Sink sink = new Sink(emitter);
        emitter.onTimeout(sink::close);
        emitter.onError(error -> sink.close());
        emitter.onCompletion(sink::close);
        try {
            executor.execute(() -> run(prepared, sink));
        } catch (TaskRejectedException e) {
            log.warn("챗봇 흘려 보내기가 가득 찼습니다 (meetingId={}, max={})", prepared.meetingId(), MAX_STREAMS);
            sink.finish(ChatAnswerResponse.failed(UNAVAILABLE));
        }
        return emitter;
    }

    private void run(ChatService.Prepared prepared, Sink sink) {
        ChatAnswerResponse result;
        try {
            result = chatService.askStream(prepared, sink);
        } catch (RuntimeException e) {
            log.error("챗봇 흘려 보내기 중 오류 (meetingId={})", prepared.meetingId(), e);
            result = ChatAnswerResponse.failed(UNAVAILABLE);
        }
        if (result != null) {
            sink.finish(result);
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
    }

    /** SseEmitter로 보낸다. 보내지 못하면(화면이 끊음, 시간 다 됨) ChatStreamClosedException을 던져 ai-service 연결을 닫게 한다 */
    private static final class Sink implements ChatStreamListener {

        private final SseEmitter emitter;
        private volatile boolean closed;

        Sink(SseEmitter emitter) {
            this.emitter = emitter;
        }

        @Override
        public void delta(String text) {
            send(SseEmitter.event().name("delta").data(Map.of("text", text), MediaType.APPLICATION_JSON));
        }

        @Override
        public void ping() {
            send(SseEmitter.event().comment("ping"));
        }

        void finish(ChatAnswerResponse result) {
            try {
                send(SseEmitter.event().name("done").data(result, MediaType.APPLICATION_JSON));
                emitter.complete();
            } catch (ChatStreamClosedException ignored) {
                // 화면이 이미 떠났다. 저장한 답은 대화 기록에서 볼 수 있다
            }
        }

        void close() {
            closed = true;
        }

        private void send(SseEmitter.SseEventBuilder event) {
            if (closed) {
                throw new ChatStreamClosedException(null);
            }
            try {
                emitter.send(event);
            } catch (IOException | IllegalStateException e) {
                closed = true;
                throw new ChatStreamClosedException(e);
            }
        }
    }
}
