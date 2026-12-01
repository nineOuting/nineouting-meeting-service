package com.nineouting.backend.meeting.service;

import com.nineouting.backend.common.web.error.BusinessException;
import com.nineouting.backend.common.web.error.CommonErrorCode;
import com.nineouting.backend.meeting.domain.Meeting;
import com.nineouting.backend.meeting.domain.MeetingTerm;
import com.nineouting.backend.meeting.domain.TermScope;
import com.nineouting.backend.meeting.dto.SttTermsResponse;
import com.nineouting.backend.meeting.repository.MeetingRepository;
import com.nineouting.backend.meeting.repository.MeetingTermRepository;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** REQ-225 STT 용어 목록 */
@Service
@RequiredArgsConstructor
public class MeetingTermService {

    /** STT 핫워드 목록이 너무 길면 인식이 흐려진다 (AI팀 요청) */
    static final int MAX_TERMS = 100;

    private final MeetingRepository meetingRepository;
    private final MeetingTermRepository termRepository;

    /**
     * 회의의 폴더, 워크스페이스 용어를 합친다. 켜진 것만, 폴더 먼저(같은 발음이면 폴더 것), 각각 최근 사용 순, 최대 100개.
     *
     * @param since STT가 마지막으로 받은 버전. 지금과 같으면 빈 값 (304)
     */
    @Transactional(readOnly = true)
    public Optional<SttTermsResponse> forStt(Long meetingId, Long since) {
        Meeting meeting = meetingRepository.findById(meetingId)
                .orElseThrow(() -> new BusinessException(CommonErrorCode.NOT_FOUND));
        long version = termRepository.sumVersion(meeting.getFolderId(), meeting.getWorkspaceId());
        if (since != null && since == version) {
            return Optional.empty();
        }
        List<MeetingTerm> merged = new ArrayList<>(active(TermScope.FOLDER, meeting.getFolderId()));
        Set<String> prons = new HashSet<>();
        merged.forEach(term -> prons.add(term.getPron()));
        for (MeetingTerm term : active(TermScope.WORKSPACE, meeting.getWorkspaceId())) {
            if (merged.size() >= MAX_TERMS) {
                break;
            }
            if (prons.add(term.getPron())) {
                merged.add(term);
            }
        }
        return Optional.of(new SttTermsResponse(version, merged.stream().map(SttTermsResponse.Term::from).toList()));
    }

    private List<MeetingTerm> active(TermScope scope, Long scopeId) {
        return termRepository.findByScopeTypeAndScopeIdAndActiveTrueOrderByLastUsedAtDescIdDesc(scope, scopeId,
                Limit.of(MAX_TERMS));
    }
}
