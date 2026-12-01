package com.nineouting.backend.meeting.repository;

import com.nineouting.backend.meeting.domain.MeetingTerm;
import com.nineouting.backend.meeting.domain.TermScope;
import java.util.List;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface MeetingTermRepository extends JpaRepository<MeetingTerm, Long> {

    /** STT에 줄 켜진 용어. 최근 사용 순 */
    List<MeetingTerm> findByScopeTypeAndScopeIdAndActiveTrueOrderByLastUsedAtDescIdDesc(TermScope scopeType, Long scopeId,
                                                                                        Limit limit);

    /** 회의의 용어 버전 = 폴더 버전 + 워크스페이스 버전 (meeting_term_versions) */
    @Query(value = """
            select coalesce(sum(version), 0) from meeting_term_versions
            where (scope_type = 'FOLDER' and scope_id = :folderId)
               or (scope_type = 'WORKSPACE' and scope_id = :workspaceId)""", nativeQuery = true)
    long sumVersion(Long folderId, Long workspaceId);
}
