package com.nineouting.backend.meeting.client;

/**
 * 챗봇 흘려 보내기에서 ai-service가 보낸 것을 받는 쪽 (회의 중 챗봇 스트리밍 명세 3장).
 * 받는 쪽이 더 받을 수 없으면(화면이 연결을 끊음) 예외를 던진다. 그러면 ai-service로 가는 연결도 닫는다 (명세 6장).
 */
public interface ChatStreamListener {

    /** 답 글의 다음 조각. 앞 조각 뒤에 그대로 이어 붙인다 */
    void delta(String text);

    /** ai-service가 10초 동안 보낼 것이 없을 때 오는 신호. 연결을 살려 두는 용도다 */
    void ping();
}
