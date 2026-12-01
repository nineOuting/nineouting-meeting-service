package com.nineouting.backend.meeting.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.nineouting.backend.meeting.service.TermRules.Term;
import org.junit.jupiter.api.Test;

/** REQ-227 고친 단어 → STT 용어 규칙 (AI팀 합의) */
class TermRulesTest {

    @Test
    void 한글로_고치면_고친_말이_발음이고_핫워드다() {
        assertThat(TermRules.of("플라워드", "플라우드")).contains(new Term("플라우드", null, true));
    }

    @Test
    void 대문자_약어는_알파벳을_한글로_읽어_발음을_만든다() {
        assertThat(TermRules.of("엘렘", "LLM")).contains(new Term("엘엘엠", "LLM", true));
    }

    @Test
    void 대문자_약어의_잘못_들은_말은_표기_바꾸기에만_쓴다() {
        assertThat(TermRules.of("엘렘", "LLM"))
                .containsExactly(new Term("엘엘엠", "LLM", true), new Term("엘렘", "LLM", false));
        assertThat(TermRules.of("엘엘에이", "LLM"))
                .containsExactly(new Term("엘엘엠", "LLM", true), new Term("엘엘에이", "LLM", false));
        // 두 말의 조사가 다르면(엘엘에이가 → LLM이) 지금처럼 만들지 않는다
        assertThat(TermRules.of("엘엘에이가", "LLM이")).isEmpty();
        // 들은 말이 알파벳 발음 그대로면 한 행만
        assertThat(TermRules.of("엘엘엠", "LLM")).containsExactly(new Term("엘엘엠", "LLM", true));
        // 들은 말이 한글이 아니면 발음 행만
        assertThat(TermRules.of("LMM", "LLM")).containsExactly(new Term("엘엘엠", "LLM", true));
    }

    @Test
    void 영어의_한글_읽는_소리가_있으면_발음으로_쓰고_핫워드다() {
        assertThat(TermRules.of("테로폰", "Terraform", "테라폼"))
                .containsExactly(new Term("테라폼", "Terraform", true), new Term("테로폰", "Terraform", false));
        // 읽는 소리의 띄어쓰기는 뺀다
        assertThat(TermRules.of("피지백터", "pgvector", "피지 벡터"))
                .containsExactly(new Term("피지벡터", "pgvector", true), new Term("피지백터", "pgvector", false));
        // 들은 말이 읽는 소리 그대로면 한 행만
        assertThat(TermRules.of("테라폼", "Terraform", "테라폼")).containsExactly(new Term("테라폼", "Terraform", true));
        // 읽는 소리가 없거나 한글이 아니면 지금처럼 들은 말만, 핫워드 아님
        assertThat(TermRules.of("테로폰", "Terraform", null)).containsExactly(new Term("테로폰", "Terraform", false));
        assertThat(TermRules.of("테로폰", "Terraform", "terraform")).containsExactly(new Term("테로폰", "Terraform", false));
        assertThat(TermRules.of("테로폰", "Terraform", " ")).containsExactly(new Term("테로폰", "Terraform", false));
        // 대문자 약어와 한글은 읽는 소리를 쓰지 않는다
        assertThat(TermRules.of("엘렘", "LLM", "엘엘엠")).contains(new Term("엘엘엠", "LLM", true));
        assertThat(TermRules.of("플라워드", "플라우드", "플라우드")).containsExactly(new Term("플라우드", null, true));
    }

    @Test
    void 그_밖의_영어는_들은_말이_발음이고_핫워드가_아니다() {
        assertThat(TermRules.of("피지백터", "pgvector")).contains(new Term("피지백터", "pgvector", false));
        // 단어로 읽는 약어도 발음을 몰라 같은 방식
        assertThat(TermRules.of("나사", "NASA")).contains(new Term("나사", "NASA", false));
    }

    @Test
    void 두_말에_똑같이_붙은_조사와_문장부호는_떼고_본다() {
        assertThat(TermRules.of("엘렘을", "LLM을")).contains(new Term("엘엘엠", "LLM", true));
        assertThat(TermRules.of("테로폰에서,", "Terraform에서")).contains(new Term("테로폰", "Terraform", false));
        // 조사가 아닌 같은 끝 글자는 떼지 않는다
        assertThat(TermRules.of("플라워드", "플라우드")).contains(new Term("플라우드", null, true));
    }

    @Test
    void 규칙에_맞지_않으면_만들지_않는다() {
        assertThat(TermRules.of("배포", "배포")).isEmpty();
        assertThat(TermRules.of("배포.", "배포")).isEmpty();
        assertThat(TermRules.of("pg", "pgvector")).isEmpty();
        assertThat(TermRules.of("엘엘엠", "LLM 모델")).isEmpty();
        // 한글끼리는 잘못 들은 말을 고친 것만 (글자 수 같고 3글자 이상)
        assertThat(TermRules.of("정리해요", "정리했어요")).isEmpty();
        assertThat(TermRules.of("갔다", "간다")).isEmpty();
        assertThat(TermRules.of("LLM", "엘엘엠")).isEmpty();
    }

    @Test
    void 들은_말의_띄어쓰기는_빼고_영어_표기는_여러_낱말도_받는다() {
        assertThat(TermRules.of("테로 폰", "Terraform")).containsExactly(new Term("테로폰", "Terraform", false));
        assertThat(TermRules.of("알고 시디", "ArgoCD", "아르고 시디"))
                .containsExactly(new Term("아르고시디", "ArgoCD", true), new Term("알고시디", "ArgoCD", false));
        assertThat(TermRules.of("깃 허브 액션", "GitHub  Actions", "깃허브 액션스"))
                .containsExactly(new Term("깃허브액션스", "GitHub Actions", true), new Term("깃허브액션", "GitHub Actions", false));
        // 약어도 띄어 쓴 들은 말을 붙여 본다: 알파벳 발음과 같으면 한 행
        assertThat(TermRules.of("에이 더블유 에스", "AWS")).containsExactly(new Term("에이더블유에스", "AWS", true));
        // 한글끼리도 붙여서 글자 수를 센다
        assertThat(TermRules.of("쿠버 내티스", "쿠버네티스")).containsExactly(new Term("쿠버네티스", null, true));
        // 한글이 섞인 표기는 여전히 받지 않는다
        assertThat(TermRules.of("엘엘엠 모델", "LLM 모델")).isEmpty();
    }

    @Test
    void 줄을_고친_앞뒤는_단어끼리_맞대어_바뀐_것만_본다() {
        assertThat(TermRules.fromEdit("엘렘을 써서 플라워드에 넣어요", "LLM을 써서 플라우드에 넣어요"))
                .containsExactly(new Term("엘엘엠", "LLM", true), new Term("엘렘", "LLM", false),
                        new Term("플라우드", null, true));
    }

    @Test
    void 띄어쓰기를_바꾸거나_문장을_많이_다듬으면_넘긴다() {
        assertThat(TermRules.fromEdit("배포 는 목요일", "배포는 목요일")).isEmpty();
        assertThat(TermRules.fromEdit("가 나 다 라", "마 바 사 아")).isEmpty();
    }
}
