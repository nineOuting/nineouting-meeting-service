package com.nineouting.backend.meeting.service;

import com.nineouting.backend.common.web.error.BusinessException;
import com.nineouting.backend.common.web.error.CommonErrorCode;
import com.nineouting.backend.meeting.domain.Meeting;
import com.nineouting.backend.meeting.domain.MeetingTerm;
import com.nineouting.backend.meeting.domain.TermScope;
import com.nineouting.backend.meeting.domain.TermSource;
import com.nineouting.backend.meeting.dto.SttTermsResponse;
import com.nineouting.backend.meeting.dto.TermCorrectionsRequest;
import com.nineouting.backend.meeting.repository.MeetingRepository;
import com.nineouting.backend.meeting.repository.MeetingTermRepository;
import java.time.Clock;
import java.time.LocalDateTime;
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

    /** AI 교정은 한 번만으로는 믿지 않고 출처를 합쳐 이 횟수에 켠다. 사용자 수정은 바로 켠다 (AI팀 합의) */
    static final int ACTIVE_HITS = 2;

    private final MeetingRepository meetingRepository;
    private final MeetingTermRepository termRepository;
    private final Clock clock;

    /**
     * 회의의 폴더, 워크스페이스 용어를 합친다. 켜진 것만, 폴더 먼저(같은 발음이면 폴더 것), 각각 최근 사용 순, 최대 100개.
     * 고친 단어는 이제 워크스페이스에 쌓으므로(2026-12-04) 폴더 용어는 비어 있지만, 폴더 범위를 다시 쓸 수 있게 합치는 길은 남긴다.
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

    /**
     * REQ-227 고친 단어를 회의 워크스페이스의 용어로 쌓는다. 하나라도 넣었으면 워크스페이스 버전을 올린다.
     * 같은 워크스페이스의 모든 폴더 회의가 함께 배운다 (2026-12-04. 전에는 폴더마다 따로 쌓았고 V22에서 옮김).
     * 워크스페이스끼리는 나누지 않는다: 한 회사의 제품명, 사람 이름이 다른 회사 회의에 들어가지 않게
     */
    @Transactional
    public void learn(Long meetingId, List<TermRules.Term> terms, TermSource source) {
        Meeting meeting = meetingRepository.findById(meetingId)
                .orElseThrow(() -> new BusinessException(CommonErrorCode.NOT_FOUND));
        if (terms.isEmpty()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now(clock);
        String scope = TermScope.WORKSPACE.name();
        for (TermRules.Term term : terms) {
            termRepository.upsert(scope, meeting.getWorkspaceId(), term.pron(), term.display(), term.hotword(),
                    source.name(), source == TermSource.USER, ACTIVE_HITS, now);
        }
        termRepository.bumpVersion(scope, meeting.getWorkspaceId());
    }

    /** REQ-227 AI 회의록 초안의 받아쓰기 교정. 규칙에 맞는 것만 쌓는다 */
    @Transactional
    public void learnMinutesCorrections(Long meetingId, List<TermCorrectionsRequest.Correction> corrections) {
        learn(meetingId, corrections.stream()
                .flatMap(correction -> TermRules.of(correction.heard(), correction.fixed(), correction.reading()).stream())
                .distinct()
                .toList(), TermSource.LLM_MINUTES);
    }

    private List<MeetingTerm> active(TermScope scope, Long scopeId) {
        return termRepository.findByScopeTypeAndScopeIdAndActiveTrueOrderByLastUsedAtDescIdDesc(scope, scopeId,
                Limit.of(MAX_TERMS));
    }
}
