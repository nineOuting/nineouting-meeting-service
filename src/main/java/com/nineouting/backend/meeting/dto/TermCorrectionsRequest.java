package com.nineouting.backend.meeting.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/** REQ-227 minutes-service → AI 회의록 초안이 고친 받아쓰기 (ai-service draft-result의 corrections 그대로) */
public record TermCorrectionsRequest(
        @NotNull @Size(max = 200, message = "한 번에 200개까지 보낼 수 있습니다")
        List<@Valid @NotNull Correction> corrections
) {

    /**
     * @param heard STT가 들은 말
     * @param fixed AI가 고친 말
     * @param reading 고친 말이 영어일 때 한글 읽는 소리 (Terraform → 테라폼). 없어도 된다 (SCRUM-475)
     */
    public record Correction(@NotBlank @Size(max = 100) String heard, @NotBlank @Size(max = 100) String fixed,
                             @Size(max = 100) String reading) {
    }
}
