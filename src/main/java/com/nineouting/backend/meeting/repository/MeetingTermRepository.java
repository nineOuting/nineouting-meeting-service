package com.nineouting.backend.meeting.repository;

import com.nineouting.backend.meeting.domain.MeetingTerm;
import com.nineouting.backend.meeting.domain.TermScope;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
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

    /**
     * REQ-227 고친 단어를 용어로 넣거나 횟수를 더한다. 표기, 핫워드 여부는 마지막 것으로 바꾼다.
     * 처음부터 켜는 것(사용자 수정)이 아니면 출처를 합쳐 activeHits번째에 켠다. 한 문장이라 동시에 와도 안전하다
     */
    @Modifying
    @Query(value = """
            insert into meeting_terms (scope_type, scope_id, pron, display, hotword, source, hit_count, active,
                                       last_used_at, created_at, updated_at)
            values (:scopeType, :scopeId, :pron, :display, :hotword, :source, 1, :active, :now, :now, :now)
            on conflict (scope_type, scope_id, pron) do update set
                display = excluded.display, hotword = excluded.hotword, hit_count = meeting_terms.hit_count + 1,
                active = meeting_terms.active or excluded.active or meeting_terms.hit_count + 1 >= :activeHits,
                last_used_at = excluded.last_used_at, updated_at = excluded.updated_at""", nativeQuery = true)
    void upsert(String scopeType, Long scopeId, String pron, String display, boolean hotword, String source,
                boolean active, int activeHits, LocalDateTime now);

    /** 범위의 용어가 바뀌면 버전을 1 올린다 (STT가 다시 받게) */
    @Modifying
    @Query(value = """
            insert into meeting_term_versions (scope_type, scope_id, version) values (:scopeType, :scopeId, 1)
            on conflict (scope_type, scope_id) do update set version = meeting_term_versions.version + 1""",
            nativeQuery = true)
    void bumpVersion(String scopeType, Long scopeId);

    /** 지운 범위의 용어 (REQ-058 폴더 삭제) */
    @Modifying
    @Query(value = "delete from meeting_terms where scope_type = :scopeType and scope_id in (:scopeIds)", nativeQuery = true)
    void deleteByScope(String scopeType, Collection<Long> scopeIds);

    /** 지운 범위의 버전. 같은 번호의 범위가 다시 생기지 않으니 0부터 다시 세도 된다 */
    @Modifying
    @Query(value = "delete from meeting_term_versions where scope_type = :scopeType and scope_id in (:scopeIds)",
            nativeQuery = true)
    void deleteVersions(String scopeType, Collection<Long> scopeIds);
}
