-- STT 용어를 폴더가 아니라 워크스페이스에 쌓기로 바꿈 (2026-12-04). 지금까지 폴더에 쌓인 용어를 그 폴더의 워크스페이스로 옮긴다.
-- 폴더의 워크스페이스는 그 폴더 회의에서 찾는다 (용어는 회의에서만 생기므로 용어가 있는 폴더에는 회의가 있다).
-- 같은 워크스페이스의 여러 폴더에 같은 발음이 있으면 하나로 합친다:
--   고친 횟수는 더하고, 하나라도 켜져 있었거나 합친 횟수가 2(AI 교정을 켜는 횟수) 이상이면 켠다.
--   표기, 핫워드 여부, 출처는 가장 최근에 쓰인 행의 것을 쓴다.

WITH folder_workspace AS (SELECT DISTINCT ON (folder_id) folder_id, workspace_id
                          FROM meetings
                          ORDER BY folder_id, id),
     folder_terms AS (SELECT fw.workspace_id,
                             t.*,
                             ROW_NUMBER() OVER (PARTITION BY fw.workspace_id, t.pron
                                 ORDER BY t.last_used_at DESC, t.id DESC) AS latest
                      FROM meeting_terms t
                               JOIN folder_workspace fw ON fw.folder_id = t.scope_id
                      WHERE t.scope_type = 'FOLDER'),
     merged AS (SELECT workspace_id,
                       pron,
                       MAX(display) FILTER (WHERE latest = 1)     AS display,
                       BOOL_OR(hotword) FILTER (WHERE latest = 1) AS hotword,
                       MAX(source) FILTER (WHERE latest = 1)      AS source,
                       SUM(hit_count)                             AS hit_count,
                       BOOL_OR(active)                            AS was_active,
                       MAX(last_used_at)                          AS last_used_at,
                       MIN(created_at)                            AS created_at,
                       MAX(updated_at)                            AS updated_at
                FROM folder_terms
                GROUP BY workspace_id, pron)
INSERT
INTO meeting_terms (scope_type, scope_id, pron, display, hotword, source, hit_count, active,
                    last_used_at, created_at, updated_at)
SELECT 'WORKSPACE', workspace_id, pron, display, hotword, source, hit_count, was_active OR hit_count >= 2,
       last_used_at, created_at, updated_at
FROM merged
ON CONFLICT (scope_type, scope_id, pron) DO UPDATE SET
    hit_count    = meeting_terms.hit_count + excluded.hit_count,
    active       = meeting_terms.active OR excluded.active OR meeting_terms.hit_count + excluded.hit_count >= 2,
    display      = CASE WHEN excluded.last_used_at > meeting_terms.last_used_at
                            THEN excluded.display ELSE meeting_terms.display END,
    hotword      = CASE WHEN excluded.last_used_at > meeting_terms.last_used_at
                            THEN excluded.hotword ELSE meeting_terms.hotword END,
    source       = CASE WHEN excluded.last_used_at > meeting_terms.last_used_at
                            THEN excluded.source ELSE meeting_terms.source END,
    last_used_at = GREATEST(meeting_terms.last_used_at, excluded.last_used_at),
    updated_at   = GREATEST(meeting_terms.updated_at, excluded.updated_at);

-- 회의의 버전은 폴더 버전과 워크스페이스 버전의 합이다. 폴더 버전을 지워도 합이 줄지 않고 커지게,
-- 옮긴 폴더 버전을 워크스페이스에 더하고 1을 더 올린다 (STT가 다시 받게)
WITH folder_workspace AS (SELECT DISTINCT ON (folder_id) folder_id, workspace_id
                          FROM meetings
                          ORDER BY folder_id, id)
INSERT
INTO meeting_term_versions (scope_type, scope_id, version)
SELECT 'WORKSPACE', fw.workspace_id, SUM(v.version) + 1
FROM meeting_term_versions v
         JOIN folder_workspace fw ON fw.folder_id = v.scope_id
WHERE v.scope_type = 'FOLDER'
GROUP BY fw.workspace_id
ON CONFLICT (scope_type, scope_id) DO UPDATE SET version = meeting_term_versions.version + excluded.version;

-- 옮긴 폴더 용어와 버전을 지운다 (회의가 없어 워크스페이스를 모르는 폴더의 것은 남긴다)
DELETE
FROM meeting_terms t
WHERE t.scope_type = 'FOLDER'
  AND EXISTS (SELECT 1 FROM meetings m WHERE m.folder_id = t.scope_id);

DELETE
FROM meeting_term_versions v
WHERE v.scope_type = 'FOLDER'
  AND EXISTS (SELECT 1 FROM meetings m WHERE m.folder_id = v.scope_id);
