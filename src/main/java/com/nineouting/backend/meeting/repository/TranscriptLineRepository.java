package com.nineouting.backend.meeting.repository;

import com.nineouting.backend.meeting.domain.TranscriptLine;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface TranscriptLineRepository extends JpaRepository<TranscriptLine, Long> {

    /**
     * stt-service가 보낸 줄을 넣거나 바꾼다 (docs/services/ai-integration.md 2.2).
     * rev가 더 클 때만 바꾸고, 확정되거나 지운 줄은 그대로 둔다 (확정 뒤 변경은 모두 작성자 수정).
     * 한 문장이라 같은 줄이 동시에 와도 안전하다.
     *
     * @return 반영했으면 1, 무시했으면 0
     */
    @Modifying
    @Query(value = """
            insert into transcript_lines (meeting_id, seq, rev, speaker_label, text, start_ms, end_ms, is_final,
                                          low_confidence, kind, recovered, deleted, raw_text, updated_at)
            values (:meetingId, :seq, :rev, :speakerLabel, :text, :startMs, :endMs, :isFinal,
                    :lowConfidence, :kind, :recovered, false, :rawText, :now)
            on conflict (meeting_id, seq) do update set
                rev = excluded.rev, speaker_label = excluded.speaker_label, text = excluded.text,
                start_ms = excluded.start_ms, end_ms = excluded.end_ms, is_final = excluded.is_final,
                low_confidence = excluded.low_confidence, kind = excluded.kind, recovered = excluded.recovered,
                raw_text = excluded.raw_text, updated_at = excluded.updated_at
            where transcript_lines.rev < excluded.rev
              and not transcript_lines.is_final
              and not transcript_lines.deleted""", nativeQuery = true)
    int upsertFromStt(Long meetingId, int seq, int rev, String speakerLabel, String text, long startMs, Long endMs,
                       boolean isFinal, boolean lowConfidence, String kind, boolean recovered, String rawText,
                       LocalDateTime now);

    /**
     * stt-service가 확정하지 않고 버린 말하는 중 줄을 지운다. 덮어쓰기와 같은 조건이다
     * (rev가 더 클 때만, 확정되거나 이미 지운 줄은 그대로). 줄이 없으면 아무것도 하지 않는다.
     *
     * @return 지웠으면 1, 무시했으면 0
     */
    @Modifying
    @Query(value = """
            update transcript_lines set deleted = true, rev = :rev, updated_at = :now
            where meeting_id = :meetingId and seq = :seq
              and rev < :rev and not is_final and not deleted""", nativeQuery = true)
    int deleteFromStt(Long meetingId, int seq, int rev, LocalDateTime now);

    /** 화면·저장 순서는 startMs 기준 (보완 줄이 앞 시각에 끼워진다) */
    List<TranscriptLine> findByMeetingIdAndDeletedFalseOrderByStartMsAscSeqAsc(Long meetingId);

    /** 작성자 수정이 STT 갱신과 엇갈리지 않게 잠근다 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from TranscriptLine l where l.meetingId = :meetingId and l.seq = :seq")
    Optional<TranscriptLine> findForUpdate(Long meetingId, int seq);

    /** ai-service로 넘길 후보: 아직 안 넘긴 확정 줄, 넘긴 뒤 바뀐 줄 */
    @Query("""
            select l from TranscriptLine l
            where l.meetingId = :meetingId
              and ((l.finalLine = true and l.sentRev is null and l.deleted = false)
                   or (l.sentRev is not null and l.rev > l.sentRev))
            order by l.startMs, l.seq""")
    List<TranscriptLine> findPendingForAi(Long meetingId);

    /**
     * ai-service에 넘긴 rev를 기록한다. 줄 전체를 저장하지 않고 이 칸만 바꿔서,
     * 그사이 작성자가 고치거나 지운 내용을 덮어쓰지 않는다 (고친 줄은 rev가 커서 다음 묶음에 다시 간다).
     */
    @Modifying
    @Query("update TranscriptLine l set l.sentRev = :rev where l.id = :id")
    void markSentToAi(Long id, int rev);

    /** 지금까지 받은 줄의 마지막 음성 시각(ms). 줄이 없으면 null (새 안건 제안 무시 시각, ai-service 재시작 복구용) */
    @Query("select max(coalesce(l.endMs, l.startMs)) from TranscriptLine l where l.meetingId = :meetingId")
    Long findLastMs(Long meetingId);

    @Modifying
    @Query("delete from TranscriptLine l where l.meetingId in :meetingIds")
    void deleteByMeetingIdIn(Collection<Long> meetingIds);
}
