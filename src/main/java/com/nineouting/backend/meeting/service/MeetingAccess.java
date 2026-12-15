package com.nineouting.backend.meeting.service;

import com.nineouting.backend.common.client.FolderAccess;
import com.nineouting.backend.common.client.WorkspaceClient;
import com.nineouting.backend.common.web.error.BusinessException;
import com.nineouting.backend.common.web.error.CommonErrorCode;
import com.nineouting.backend.meeting.domain.Meeting;
import com.nineouting.backend.meeting.domain.MeetingStatus;
import com.nineouting.backend.meeting.error.MeetingErrorCode;
import com.nineouting.backend.meeting.repository.MeetingRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 회의 권한 규칙 (docs/requirements.md "권한", docs/services/meeting-service.md 3장).
 * 회의를 보려면 회의가 있는 폴더에 들어갈 수 있어야 한다. 폴더 권한은 workspace-service에 묻는다.
 */
@Component
@RequiredArgsConstructor
public class MeetingAccess {

    private final MeetingRepository meetingRepository;
    private final WorkspaceClient workspaceClient;

    /** 폴더에 들어갈 수 없으면 FOLDER_ACCESS_DENIED, 폴더가 없으면 NOT_FOUND */
    public FolderAccess requireFolderAccess(Long folderId, Long userId) {
        FolderAccess access = workspaceClient.access(folderId, userId);
        if (!access.allowed()) {
            throw new BusinessException(MeetingErrorCode.FOLDER_ACCESS_DENIED);
        }
        return access;
    }

    /** 회의가 있는 폴더에 들어갈 수 있는 사람만 회의를 볼 수 있다 */
    public Meeting requireViewable(Long meetingId, Long userId) {
        Meeting meeting = meetingRepository.findById(meetingId)
                .orElseThrow(() -> new BusinessException(CommonErrorCode.NOT_FOUND));
        requireFolderAccess(meeting.getFolderId(), userId);
        // 쓰레기통에 있는 회의는 열 수 없다 (REQ-166). 링크로 들어온 사람에게 삭제됐다고 알린다 (REQ-206)
        if (meeting.isTrashed()) {
            boolean restorable = userId.equals(meeting.getDeletedByUserId()) || meeting.isOwnedBy(userId);
            throw new BusinessException(restorable ? MeetingErrorCode.MEETING_DELETED_RESTORABLE : MeetingErrorCode.MEETING_DELETED);
        }
        return meeting;
    }

    /** 폴더 이동: 회의를 만든 사람만 */
    public Meeting requireOwner(Long meetingId, Long userId) {
        Meeting meeting = requireViewable(meetingId, userId);
        if (!meeting.isOwnedBy(userId)) {
            throw new BusinessException(MeetingErrorCode.NOT_MEETING_OWNER);
        }
        return meeting;
    }

    /**
     * 회의 삭제(쓰레기통으로): 회의를 만든 사람이나 폴더 소유자 (REQ-166, REQ-160 회의록 삭제는 폴더 소유자).
     * 시작 전(예정, 진행 안 됨) 회의는 폴더 멤버 누구나 (QA 153)
     */
    public Meeting requireDeletable(Long meetingId, Long userId) {
        Meeting meeting = requireViewable(meetingId, userId);
        if (meeting.is(MeetingStatus.SCHEDULED)) {
            return meeting;
        }
        if (!meeting.isOwnedBy(userId) && !workspaceClient.access(meeting.getFolderId(), userId).owner()) {
            throw new BusinessException(MeetingErrorCode.NOT_MEETING_OWNER);
        }
        return meeting;
    }

    /** 수정·취소: 폴더 멤버 누구나, 시작 전에만 (REQ-064, 073, QA 153) */
    public Meeting requireEditable(Long meetingId, Long userId) {
        Meeting meeting = requireAttendee(meetingId, userId);
        if (!meeting.is(MeetingStatus.SCHEDULED)) {
            throw new BusinessException(MeetingErrorCode.MEETING_NOT_EDITABLE);
        }
        return meeting;
    }

    /**
     * 회의에 들어오기, 안건, 자료, 채팅처럼 회의에 참여하는 일: 폴더 멤버 누구나 (QA 153, 회의 초대를 없앰).
     * 회의를 볼 수 있으면(폴더에 들어갈 수 있으면) 된다
     */
    public Meeting requireAttendee(Long meetingId, Long userId) {
        return requireViewable(meetingId, userId);
    }

    /** 회의록 양식 고르기: 회의록 작성자만, 시작 전에만 (QA 153) */
    public Meeting requireWriterEditable(Long meetingId, Long userId) {
        Meeting meeting = requireWriter(meetingId, userId);
        if (!meeting.is(MeetingStatus.SCHEDULED)) {
            throw new BusinessException(MeetingErrorCode.MEETING_NOT_EDITABLE);
        }
        return meeting;
    }

    /**
     * stt-service가 보내는 전사 텍스트·회의 진행 알림: 시작한 회의만.
     * 마무리 직후 STT가 마지막 줄을 확정해 보낼 수 있으므로 끝난 회의도 받는다.
     */
    public Meeting requireStarted(Long meetingId) {
        Meeting meeting = meetingRepository.findById(meetingId)
                .orElseThrow(() -> new BusinessException(CommonErrorCode.NOT_FOUND));
        if (!meeting.is(MeetingStatus.IN_PROGRESS) && !meeting.is(MeetingStatus.FINISHED)) {
            throw new BusinessException(MeetingErrorCode.MEETING_NOT_IN_PROGRESS);
        }
        return meeting;
    }

    /** 회의 시작: 회의록 작성자만 (REQ-076) */
    public Meeting requireWriter(Long meetingId, Long userId) {
        Meeting meeting = requireViewable(meetingId, userId);
        if (!meeting.isWriter(userId)) {
            throw new BusinessException(MeetingErrorCode.NOT_MEETING_WRITER);
        }
        return meeting;
    }

    /** 회의 중 안건 추가·다음 회의로 넘기기·마무리: 회의록 작성자만, 진행 중에만 */
    public Meeting requireWriterInProgress(Long meetingId, Long userId) {
        Meeting meeting = requireWriter(meetingId, userId);
        if (!meeting.is(MeetingStatus.IN_PROGRESS)) {
            throw new BusinessException(MeetingErrorCode.MEETING_NOT_IN_PROGRESS);
        }
        return meeting;
    }
}
