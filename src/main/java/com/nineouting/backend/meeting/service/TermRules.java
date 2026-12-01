package com.nineouting.backend.meeting.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * REQ-227 고친 단어에서 STT 용어(발음, 표기, 핫워드 여부)를 만드는 규칙. 사용자 수정, AI 교정 모두 이 규칙만 쓴다 (AI팀 합의).
 * <ul>
 *   <li>고친 결과가 한글: 그 말이 발음, 표기 없음, 핫워드. 잘못 들은 말을 고친 경우만 보려고 들은 말도 한글이고
 *       글자 수가 같으며 3글자 이상일 때만 (정리해요 → 정리했어요 같은 문장 다듬기는 넘긴다)</li>
 *   <li>대문자 약어: 알파벳을 한 글자씩 한글로 읽은 것이 발음, 약어가 표기, 핫워드 (LLM → 엘엘엠).
 *       들은 말이 한글이고 그 발음과 다르면 들은 말도 표기 바꾸기에만 쓴다 (엘렘 → LLM, 핫워드 아님. SCRUM-475)</li>
 *   <li>그 밖의 영어: AI 교정이 한글 읽는 소리(reading)를 주면 그것이 발음, 핫워드 (테라폼 → Terraform).
 *       들은 말은 표기 바꾸기에만 쓴다. reading이 없으면 들은 말만, 핫워드 아님 (SCRUM-475)</li>
 * </ul>
 * 핫워드가 아닌 행(잘못 들은 말)은 STT가 인식에는 쓰지 않고, 같은 말로 다시 들었을 때 표기만 바꾼다.
 * 들은 말과 reading의 띄어쓰기는 뺀다 (알고 시디 → 알고시디). STT 전사의 띄어쓰기는 흔들리고, STT 단어장도 띄어쓰기를 무시하고
 * 맞춘다. 영어 표기는 띄어 쓴 여러 낱말도 받는다 (GitHub Actions). 줄 수정은 낱말끼리 맞대므로 영향이 없다 (SCRUM-475)
 * 비교 전에 두 말에 똑같이 붙은 조사를 뗀다 (엘렘을 → LLM을 이면 엘렘 → LLM).
 */
public final class TermRules {

    static final int MAX_LENGTH = 100;

    /** 한 줄에서 이보다 많이 바뀌면 문장을 다듬은 것으로 보고 넘긴다 */
    static final int MAX_CHANGED_WORDS = 3;

    /** 한글을 한글로 고친 것을 용어로 보는 가장 짧은 글자 수. 두 글자는 흔한 말을 고친 경우가 많다 */
    static final int MIN_HANGUL_TERM_LENGTH = 3;

    // 알파벳 읽기와 단어로 읽는 약어는 AI팀이 줄 목록으로 바꾼다. 그 전까지는 흔히 쓰는 읽기를 쓴다
    private static final Map<Character, String> ALPHABET = Map.ofEntries(
            Map.entry('A', "에이"), Map.entry('B', "비"), Map.entry('C', "씨"), Map.entry('D', "디"),
            Map.entry('E', "이"), Map.entry('F', "에프"), Map.entry('G', "지"), Map.entry('H', "에이치"),
            Map.entry('I', "아이"), Map.entry('J', "제이"), Map.entry('K', "케이"), Map.entry('L', "엘"),
            Map.entry('M', "엠"), Map.entry('N', "엔"), Map.entry('O', "오"), Map.entry('P', "피"),
            Map.entry('Q', "큐"), Map.entry('R', "알"), Map.entry('S', "에스"), Map.entry('T', "티"),
            Map.entry('U', "유"), Map.entry('V', "브이"), Map.entry('W', "더블유"), Map.entry('X', "엑스"),
            Map.entry('Y', "와이"), Map.entry('Z', "제트"));
    private static final Set<String> WORD_ACRONYMS = Set.of("NASA", "NATO", "UNESCO", "UNICEF", "COVID", "ASAP");

    /** 긴 것부터 맞춘다 (에서 → 에) */
    private static final List<String> PARTICLES = List.of(
            "이랑", "에서", "에게", "한테", "부터", "까지", "처럼", "보다", "으로", "이나",
            "은", "는", "이", "가", "을", "를", "의", "에", "로", "와", "과", "도", "만", "랑", "께", "나")
            .stream().sorted(Comparator.comparingInt(String::length).reversed()).toList();

    private static final Pattern HANGUL = Pattern.compile("[가-힣]+");
    private static final Pattern ACRONYM = Pattern.compile("[A-Z]{2,10}");
    private static final Pattern ENGLISH = Pattern.compile("[A-Za-z][A-Za-z0-9.+#-]*(?: [A-Za-z][A-Za-z0-9.+#-]*)*");
    private static final Pattern EDGE_PUNCTUATION = Pattern.compile("^[\\p{Punct}…“”‘’]+|[\\p{Punct}…“”‘’]+$");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private TermRules() {
    }

    /** @param display null이면 발음 그대로 */
    public record Term(String pron, String display, boolean hotword) {
    }

    /**
     * 전사 줄을 고친 앞뒤를 단어로 맞대어 바뀐 단어마다 용어를 만든다.
     * 단어 수가 다르거나(띄어쓰기, 문장 다듬기) 너무 많이 바뀌면 아무것도 만들지 않는다.
     */
    public static List<Term> fromEdit(String before, String after) {
        String[] from = WHITESPACE.split(before.strip());
        String[] to = WHITESPACE.split(after.strip());
        if (from.length != to.length) {
            return List.of();
        }
        List<String[]> changed = new ArrayList<>();
        for (int i = 0; i < from.length; i++) {
            if (!from[i].equals(to[i])) {
                changed.add(new String[] {from[i], to[i]});
            }
        }
        if (changed.size() > MAX_CHANGED_WORDS) {
            return List.of();
        }
        return changed.stream().flatMap(pair -> of(pair[0], pair[1]).stream()).toList();
    }

    /** 들은 말(heard)을 고친 말(fixed)로 바꿨을 때의 용어 (reading 없이). 규칙에 맞지 않으면 빈 목록 */
    public static List<Term> of(String heard, String fixed) {
        return of(heard, fixed, null);
    }

    /**
     * 들은 말(heard)을 고친 말(fixed)로 바꿨을 때의 용어. 규칙에 맞지 않으면 빈 목록.
     *
     * @param reading 고친 말이 영어일 때 AI 교정이 준 한글 읽는 소리. 없으면 null
     */
    public static List<Term> of(String heard, String fixed, String reading) {
        if (heard == null || fixed == null) {
            return List.of();
        }
        String h = EDGE_PUNCTUATION.matcher(heard.strip()).replaceAll("");
        String f = EDGE_PUNCTUATION.matcher(fixed.strip()).replaceAll("");
        for (String particle : PARTICLES) {
            if (h.length() > particle.length() && f.length() > particle.length()
                    && h.endsWith(particle) && f.endsWith(particle)) {
                h = h.substring(0, h.length() - particle.length());
                f = f.substring(0, f.length() - particle.length());
                break;
            }
        }
        h = WHITESPACE.matcher(h).replaceAll("");
        f = WHITESPACE.matcher(f).replaceAll(" ");
        if (h.isEmpty() || f.isEmpty() || h.equals(f) || f.length() > MAX_LENGTH || h.length() > MAX_LENGTH) {
            return List.of();
        }
        if (HANGUL.matcher(f).matches()) {
            boolean misheard = HANGUL.matcher(h).matches() && h.length() == f.length()
                    && f.length() >= MIN_HANGUL_TERM_LENGTH;
            return misheard ? List.of(new Term(f, null, true)) : List.of();
        }
        if (ACRONYM.matcher(f).matches() && !WORD_ACRONYMS.contains(f)) {
            StringBuilder pron = new StringBuilder();
            f.chars().forEach(c -> pron.append(ALPHABET.get((char) c)));
            return withHeard(new Term(pron.toString(), f, true), h);
        }
        if (ENGLISH.matcher(f).matches() && HANGUL.matcher(h).matches()) {
            String r = reading == null ? "" : WHITESPACE.matcher(reading).replaceAll("");
            if (HANGUL.matcher(r).matches() && r.length() <= MAX_LENGTH) {
                return withHeard(new Term(r, f, true), h);
            }
            return List.of(new Term(h, f, false));
        }
        return List.of();
    }

    /** 발음 행에 더해, 들은 말이 한글이고 그 발음과 다르면 들은 말을 표기 바꾸기에만 쓰는 행 */
    private static List<Term> withHeard(Term term, String heard) {
        if (!HANGUL.matcher(heard).matches() || heard.equals(term.pron())) {
            return List.of(term);
        }
        return List.of(term, new Term(heard, term.display(), false));
    }
}
