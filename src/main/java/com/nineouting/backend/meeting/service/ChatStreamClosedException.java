package com.nineouting.backend.meeting.service;

/** 화면이 챗봇 흘려 보내기 연결을 끊었거나 시간이 다 됨. ai-service로 가는 연결도 닫고, 저장하지 않는다 */
public class ChatStreamClosedException extends RuntimeException {

    public ChatStreamClosedException(Throwable cause) {
        super("챗봇 흘려 보내기 연결이 닫혔습니다", cause);
    }
}
