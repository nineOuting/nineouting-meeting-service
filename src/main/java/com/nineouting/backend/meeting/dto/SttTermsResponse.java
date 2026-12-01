package com.nineouting.backend.meeting.dto;

import com.nineouting.backend.meeting.domain.MeetingTerm;
import java.util.List;

/**
 * REQ-225 STT가 받는 회의의 용어 목록. 바뀐 것만이 아니라 늘 전체를 준다.
 *
 * @param version 폴더, 워크스페이스 용어가 바뀔 때마다 커진다. 다음 조회 때 since로 보내면 같을 때 304
 */
public record SttTermsResponse(long version, List<Term> terms) {

    /**
     * @param display 바꿀 표기. null이면 발음 그대로 쓴다
     * @param hotword false면 핫워드로 쓰지 않고 표기 바꾸기에만 쓴다
     */
    public record Term(String pron, String display, boolean hotword) {

        public static Term from(MeetingTerm term) {
            return new Term(term.getPron(), term.getDisplay(), term.isHotword());
        }
    }
}
