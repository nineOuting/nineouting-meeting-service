package com.nineouting.backend.meeting.handler;

import com.nineouting.backend.common.event.workspace.FolderDeleted;
import com.nineouting.backend.common.inbox.InboxHandler;
import com.nineouting.backend.common.inbox.InboxMessage;
import com.nineouting.backend.meeting.domain.TermScope;
import com.nineouting.backend.meeting.repository.MeetingRepository;
import com.nineouting.backend.meeting.repository.MeetingTermRepository;
import com.nineouting.backend.meeting.repository.PendingAgendaRepository;
import com.nineouting.backend.meeting.service.MeetingPurger;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * REQ-058: 폴더(하위 폴더 포함)가 지워지면 그 안의 회의·참석자·안건·남은 안건과 전사 텍스트·STT 기록·입장권을 지운다.
 * REQ-225 그 폴더들의 STT 용어도 지우고, 워크스페이스를 지운 것이면 워크스페이스 용어도 지운다.
 * 알림은 보내지 않는다.
 * inbox가 이벤트마다 트랜잭션을 열어 부른다.
 */
@Component
@RequiredArgsConstructor
public class FolderDeletedHandler implements InboxHandler {

    private final JsonMapper jsonMapper;
    private final MeetingRepository meetingRepository;
    private final PendingAgendaRepository pendingAgendaRepository;
    private final MeetingPurger meetingPurger;
    private final MeetingTermRepository termRepository;

    @Override
    public boolean supports(String eventType) {
        return FolderDeleted.TYPE.equals(eventType);
    }

    @Override
    public void handle(InboxMessage message) {
        FolderDeleted event = message.payload(jsonMapper, FolderDeleted.class);
        if (event.folderIds() == null || event.folderIds().isEmpty()) {
            return;
        }
        meetingPurger.purge(meetingRepository.findIdsByFolderIdIn(event.folderIds()));
        pendingAgendaRepository.deleteByFolderIdIn(event.folderIds());
        termRepository.deleteByScope(TermScope.FOLDER.name(), event.folderIds());
        termRepository.deleteVersions(TermScope.FOLDER.name(), event.folderIds());
        // 이 칸이 없던 예전 메시지는 null
        if (Boolean.TRUE.equals(event.workspaceDeleted())) {
            termRepository.deleteByScope(TermScope.WORKSPACE.name(), List.of(event.workspaceId()));
            termRepository.deleteVersions(TermScope.WORKSPACE.name(), List.of(event.workspaceId()));
        }
    }
}
