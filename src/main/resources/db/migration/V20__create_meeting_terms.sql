-- REQ-225 STT 용어 목록. 워크스페이스, 폴더마다 용어를 모아 두고 STT가 회의 시작 때 받아 핫워드와 표기 바꾸기에 쓴다
-- pron: 한글 발음 (같은 범위 안에서 겹치지 않음), display: 바꿀 표기 (없으면 발음 그대로)
-- hotword: false면 발음을 알 수 없는 영어라 표기 바꾸기에만 쓴다
CREATE TABLE meeting_terms
(
    id           BIGSERIAL PRIMARY KEY,
    scope_type   VARCHAR(20)  NOT NULL,
    scope_id     BIGINT       NOT NULL,
    pron         VARCHAR(100) NOT NULL,
    display      VARCHAR(100),
    hotword      BOOLEAN      NOT NULL,
    source       VARCHAR(20)  NOT NULL,
    hit_count    INT          NOT NULL DEFAULT 0,
    active       BOOLEAN      NOT NULL DEFAULT FALSE,
    last_used_at TIMESTAMP(6) NOT NULL,
    created_at   TIMESTAMP(6) NOT NULL,
    updated_at   TIMESTAMP(6) NOT NULL,
    CONSTRAINT uk_meeting_terms_scope_pron UNIQUE (scope_type, scope_id, pron)
);

-- STT가 받는 목록은 켜진 용어를 최근 사용 순으로 자른다
CREATE INDEX ix_meeting_terms_active ON meeting_terms (scope_type, scope_id, last_used_at DESC) WHERE active;

-- 범위마다 용어가 바뀔 때 1씩 올린다. 회의의 버전은 폴더와 워크스페이스 버전의 합이라
-- 둘 중 하나만 바뀌어도 커진다 (지운 용어도 놓치지 않게 시각이 아닌 숫자로 센다)
CREATE TABLE meeting_term_versions
(
    scope_type VARCHAR(20) NOT NULL,
    scope_id   BIGINT      NOT NULL,
    version    BIGINT      NOT NULL,
    PRIMARY KEY (scope_type, scope_id)
);
