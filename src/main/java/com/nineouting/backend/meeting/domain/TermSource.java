package com.nineouting.backend.meeting.domain;

/** REQ-225, 227 용어가 처음 생긴 곳 */
public enum TermSource {
    /** 회의 중 전사 수정 (REQ-083) */
    USER,
    /** 회의 중 AI 용어 교정 (REQ-191 heardAs) */
    LLM_LIVE,
    /** 회의록 초안의 AI 받아쓰기 교정 */
    LLM_MINUTES,
    /** 사람이 직접 넣음 */
    MANUAL
}
