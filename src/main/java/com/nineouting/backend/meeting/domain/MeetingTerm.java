package com.nineouting.backend.meeting.domain;

import com.nineouting.backend.common.web.entity.BaseTimeEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/** REQ-225 STT 용어 하나. 같은 범위 안에서 발음(pron)이 겹치지 않는다 */
@Getter
@Entity
@Table(name = "meeting_terms")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MeetingTerm extends BaseTimeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(name = "scope_type", nullable = false, length = 20)
    private TermScope scopeType;

    @Column(name = "scope_id", nullable = false)
    private Long scopeId;

    @Column(nullable = false, length = 100)
    private String pron;

    @Column(length = 100)
    private String display;

    @Column(nullable = false)
    private boolean hotword;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private TermSource source;

    @Column(name = "hit_count", nullable = false)
    private int hitCount;

    @Column(nullable = false)
    private boolean active;

    @Column(name = "last_used_at", nullable = false)
    private LocalDateTime lastUsedAt;
}
