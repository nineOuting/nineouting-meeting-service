package com.nineouting.backend.meeting.service;

import com.nineouting.backend.common.client.UserClient;
import com.nineouting.backend.common.client.UserSummary;
import com.nineouting.backend.common.web.error.BusinessException;
import com.nineouting.backend.meeting.client.AiRejectedException;
import com.nineouting.backend.meeting.client.AiServiceException;
import com.nineouting.backend.meeting.client.ChatStreamListener;
import com.nineouting.backend.meeting.client.MinutesDocsClient;
import com.nineouting.backend.meeting.client.RagClient;
import com.nineouting.backend.meeting.config.AiFeedProperties;
import com.nineouting.backend.meeting.domain.Agenda;
import com.nineouting.backend.meeting.domain.AgendaState;
import com.nineouting.backend.meeting.domain.ChatMessage;
import com.nineouting.backend.meeting.domain.Meeting;
import com.nineouting.backend.meeting.domain.MeetingMaterial;
import com.nineouting.backend.meeting.domain.MeetingStatus;
import com.nineouting.backend.meeting.domain.TranscriptLine;
import com.nineouting.backend.meeting.dto.ChatAnswerResponse;
import com.nineouting.backend.meeting.dto.ChatMessageResponse;
import com.nineouting.backend.meeting.error.MeetingErrorCode;
import com.nineouting.backend.meeting.repository.AgendaRepository;
import com.nineouting.backend.meeting.repository.AgendaStateRepository;
import com.nineouting.backend.meeting.repository.ChatMessageRepository;
import com.nineouting.backend.meeting.repository.LiveSummaryRepository;
import com.nineouting.backend.meeting.repository.MeetingMaterialRepository;
import com.nineouting.backend.meeting.repository.TranscriptLineRepository;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * REQ-185, 186 회의 중 챗봇 (docs/services/rag-chatbot.md 4장, ai-service docs/api/rag-chat-contract.md).
 * 찾는 문서: 이 회의의 사전 자료 + 같은 폴더의 작성 완료 회의록. 진행 중인 회의는 안건 보드, 최근 전사 줄, 실시간 요약으로 넘긴다.
 * 대화 기록은 사용자마다, 회의마다 따로 저장하고 질문할 때 최근 20개를 넘긴다. 실패한 질문은 저장하지 않는다.
 * 질문, 답, 회의 내용은 로그에 남기지 않는다 (챗봇 명세 7장).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatService {

    static final int MAX_DOCS = 1000;
    static final int MAX_HISTORY = 20;
    static final int MAX_HISTORY_TEXT = 4000;
    static final int MAX_AGENDAS = 50;
    static final int MAX_LINES = 500;
    static final int MAX_LINE_CHARS = 30_000;
    static final int MAX_USER_NAME = 100;
    /** 최근 전사 줄 범위 (챗봇 명세 3.1 권장 10분) */
    static final long RECENT_MS = 10 * 60 * 1000L;
    private static final String UNAVAILABLE = "unavailable";
    private static final String NO_RESULT_TEXT = "회의 자료에서 찾을 수 없어요";

    private final MeetingAccess access;
    private final ChatMessageRepository messageRepository;
    private final MeetingMaterialRepository materialRepository;
    private final AgendaRepository agendaRepository;
    private final AgendaStateRepository stateRepository;
    private final TranscriptLineRepository lineRepository;
    private final LiveSummaryRepository liveSummaryRepository;
    private final MinutesDocsClient minutesDocsClient;
    private final RagClient ragClient;
    private final UserClient userClient;
    private final AiFeedProperties aiProperties;
    private final TransactionTemplate transactionTemplate;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    /** 내 대화 (오래된 것부터). 회의 참석자만 */
    public List<ChatMessageResponse> history(Long meetingId, Long userId) {
        return transactionTemplate.execute(status -> {
            access.requireAttendee(meetingId, userId);
            return messageRepository.findByMeetingIdAndUserIdOrderById(meetingId, userId).stream()
                    .map(message -> ChatMessageResponse.of(message, jsonMapper))
                    .toList();
        });
    }

    /** 질문 하나. 진행 중인 회의의 참석자만. ai-service를 기다리는 동안(최대 60초) DB 연결을 잡지 않는다 */
    public ChatAnswerResponse ask(Long meetingId, Long userId, String query) {
        Prepared prepared = prepareQuestion(meetingId, userId, query);
        if (!aiProperties.enabled()) {
            return ChatAnswerResponse.failed(UNAVAILABLE);
        }
        JsonNode result;
        try {
            prepared.body().set("docs", docs(prepared));
            result = ragClient.chat(prepared.body());
        } catch (AiRejectedException e) {
            log.warn("ai-service가 챗봇 질문을 거절했습니다 (meetingId={}): {}", meetingId, e.getMessage());
            return ChatAnswerResponse.failed(UNAVAILABLE);
        } catch (AiServiceException e) {
            log.warn("챗봇 답을 받지 못했습니다 (meetingId={}): {}", meetingId, e.getMessage());
            return ChatAnswerResponse.failed(UNAVAILABLE);
        }
        return finish(prepared, result);
    }

    /**
     * 질문을 받을 수 있는지 보고(참석자, 진행 중인 회의) ai-service에 보낼 본문을 만든다. 흘려 보내기는 이것을 스트림을
     * 열기 전에 불러, 여기서 생기는 오류를 지금처럼 JSON 오류로 답한다
     */
    public Prepared prepareQuestion(Long meetingId, Long userId, String query) {
        return transactionTemplate.execute(status -> prepare(meetingId, userId, query.strip()));
    }

    /**
     * 질문 하나를 흘려 보낸다 (회의 중 챗봇 스트리밍 명세 7장). 답 조각은 받는 대로 listener에 넘기고, 끝나면 {@link #ask}와
     * 같은 규칙으로 저장한 결과를 돌려준다. 저장하는 답은 조각을 모은 글이 아니라 done의 answer다.
     * done 없이 끊기거나 ai-service가 거절하면 failed(unavailable)로 저장하지 않는다.
     * 화면이 연결을 끊으면 ai-service 연결도 닫고 저장하지 않으며 null을 돌려준다.
     * 로그에는 걸린 시간, 조각 수, 끝난 방식만 남긴다 (명세 8장)
     */
    public ChatAnswerResponse askStream(Prepared prepared, ChatStreamListener listener) {
        if (!aiProperties.enabled()) {
            return ChatAnswerResponse.failed(UNAVAILABLE);
        }
        StreamStats stats = new StreamStats(listener, System.nanoTime());
        JsonNode result = null;
        String end;
        try {
            prepared.body().set("docs", docs(prepared));
            result = ragClient.chatStream(prepared.body(), stats);
            end = result == null ? "ai_closed" : "done";
        } catch (ChatStreamClosedException e) {
            end = "client_closed";
        } catch (AiServiceException e) {
            log.warn("챗봇 답을 흘려 받지 못했습니다 (meetingId={}): {}", prepared.meetingId(), e.getMessage());
            end = "ai_error";
        }
        ChatAnswerResponse response = "client_closed".equals(end) ? null : finish(prepared, result);
        log.info("챗봇 흘려 보내기 끝 (meetingId={}, end={}, status={}, errorCode={}, firstDeltaMs={}, deltas={}, tookMs={})",
                prepared.meetingId(), end, response == null ? null : response.status(),
                response == null ? null : response.errorCode(), stats.firstDeltaMs(), stats.deltas(), stats.elapsedMs());
        return response;
    }

    /** ai-service 결과대로 끝낸다. answered, no_result면 질문과 답을 저장하고, 그 밖은 저장하지 않는다 */
    private ChatAnswerResponse finish(Prepared prepared, JsonNode result) {
        String status = result == null ? "failed" : result.path("status").asString("failed");
        if (!"answered".equals(status) && !"no_result".equals(status)) {
            return ChatAnswerResponse.failed(result == null ? UNAVAILABLE : result.path("errorCode").asString(UNAVAILABLE));
        }
        Long meetingId = prepared.meetingId();
        Long userId = prepared.userId();
        String answer = result.path("answer").asString(NO_RESULT_TEXT);
        String basis = result.path("basis").isString() ? result.path("basis").asString() : null;
        String citations = jsonMapper.writeValueAsString(result.path("citations").isArray()
                ? result.path("citations") : jsonMapper.createArrayNode());
        return transactionTemplate.execute(tx -> {
            LocalDateTime now = LocalDateTime.now(clock);
            ChatMessage question = messageRepository.save(ChatMessage.question(meetingId, userId, prepared.query(), now));
            ChatMessage saved = messageRepository.save(ChatMessage.answer(meetingId, userId, answer, status, basis,
                    citations, now));
            return new ChatAnswerResponse(status, null, ChatMessageResponse.of(question, jsonMapper),
                    ChatMessageResponse.of(saved, jsonMapper));
        });
    }

    private Prepared prepare(Long meetingId, Long userId, String query) {
        Meeting meeting = access.requireAttendee(meetingId, userId);
        if (!meeting.is(MeetingStatus.IN_PROGRESS)) {
            throw new BusinessException(MeetingErrorCode.MEETING_NOT_IN_PROGRESS);
        }
        ObjectNode body = jsonMapper.createObjectNode();
        body.put("workspaceId", meeting.getWorkspaceId());
        body.put("meetingId", meetingId);
        body.put("userId", userId);
        String userName = userName(userId, meeting.getWorkspaceId());
        if (userName != null) {
            body.put("userName", userName.length() > MAX_USER_NAME ? userName.substring(0, MAX_USER_NAME) : userName);
        }
        body.put("query", query);
        body.set("history", historyForAi(meetingId, userId));
        AgendaState state = stateRepository.findById(meetingId).orElse(null);
        Long currentAgendaId = state == null ? null : state.getCurrentAgendaId();
        if (currentAgendaId != null) {
            body.put("currentAgendaId", currentAgendaId);
        }
        body.set("liveAgendas", liveAgendas(meetingId, state, currentAgendaId));
        body.set("recentLines", recentLines(meetingId));
        body.set("liveSummary", liveSummary(meetingId));
        List<Long> materialIds = materialRepository.findByMeetingIdAndStatusOrderById(meetingId,
                MeetingMaterial.Status.READY).stream().map(MeetingMaterial::getId).toList();
        return new Prepared(meetingId, userId, query, meeting.getFolderId(), materialIds, body);
    }

    /** 이 회의의 사전 자료를 먼저, 같은 폴더의 작성 완료 회의록은 최근 회의부터 1,000개까지 (챗봇 명세 3.1) */
    private ArrayNode docs(Prepared prepared) {
        ArrayNode docs = jsonMapper.createArrayNode();
        prepared.materialIds().stream().limit(MAX_DOCS)
                .forEach(id -> docs.addObject().put("sourceType", MaterialRagSync.SOURCE_TYPE).put("docId", id));
        minutesDocsClient.confirmedMinutesIds(prepared.folderId()).stream()
                .limit(Math.max(0, MAX_DOCS - docs.size()))
                .forEach(id -> docs.addObject().put("sourceType", "minutes").put("docId", id));
        return docs;
    }

    private ArrayNode historyForAi(Long meetingId, Long userId) {
        List<ChatMessage> recent = new ArrayList<>(messageRepository.findByMeetingIdAndUserIdOrderByIdDesc(meetingId, userId,
                PageRequest.of(0, MAX_HISTORY)));
        Collections.reverse(recent);
        ArrayNode history = jsonMapper.createArrayNode();
        recent.forEach(message -> history.addObject()
                .put("role", message.wireRole())
                .put("text", message.getText().length() > MAX_HISTORY_TEXT
                        ? message.getText().substring(0, MAX_HISTORY_TEXT) : message.getText()));
        return history;
    }

    /** 안건 보드의 모든 안건에 제목을 더한다. 50개를 넘으면 지금 안건을 먼저, 나머지는 안건 순서대로 */
    private ArrayNode liveAgendas(Long meetingId, AgendaState state, Long currentAgendaId) {
        ArrayNode result = jsonMapper.createArrayNode();
        if (state == null || state.getBoard() == null) {
            return result;
        }
        List<Agenda> agendas = agendaRepository.findByMeetingIdOrderByPosition(meetingId);
        Map<String, Agenda> byId = agendas.stream()
                .collect(Collectors.toMap(agenda -> agenda.getId().toString(), agenda -> agenda, (a, b) -> a, LinkedHashMap::new));
        Map<String, ObjectNode> boardAgendas = new LinkedHashMap<>();
        for (JsonNode node : jsonMapper.readTree(state.getBoard()).path("agendas")) {
            String id = node.path("agendaId").asString("");
            if (node.isObject() && byId.containsKey(id)) {
                ObjectNode agenda = ((ObjectNode) node).deepCopy();
                agenda.put("title", byId.get(id).getTitle());
                boardAgendas.put(id, agenda);
            }
        }
        List<ObjectNode> ordered = new ArrayList<>();
        String current = currentAgendaId == null ? null : currentAgendaId.toString();
        if (boardAgendas.size() > MAX_AGENDAS && current != null && boardAgendas.containsKey(current)) {
            ordered.add(boardAgendas.get(current));
        }
        byId.keySet().stream().filter(boardAgendas::containsKey)
                .filter(id -> ordered.isEmpty() || !id.equals(current))
                .map(boardAgendas::get)
                .forEach(ordered::add);
        ordered.stream().limit(MAX_AGENDAS).forEach(result::add);
        return result;
    }

    /** 최근 10분의 확정 전사 줄. 최신 줄부터 500줄, 30,000자까지 고르고 오래된 줄부터 담는다 */
    private ArrayNode recentLines(Long meetingId) {
        List<TranscriptLine> lines = lineRepository.findByMeetingIdAndDeletedFalseOrderByStartMsAscSeqAsc(meetingId).stream()
                .filter(TranscriptLine::isFinalLine)
                .toList();
        ArrayNode result = jsonMapper.createArrayNode();
        if (lines.isEmpty()) {
            return result;
        }
        long lastMs = lines.stream().mapToLong(line -> line.getEndMs() == null ? line.getStartMs() : line.getEndMs())
                .max().orElse(0);
        Deque<TranscriptLine> picked = new ArrayDeque<>();
        int chars = 0;
        for (int i = lines.size() - 1; i >= 0; i--) {
            TranscriptLine line = lines.get(i);
            if (line.getStartMs() < lastMs - RECENT_MS || picked.size() >= MAX_LINES
                    || chars + line.getText().length() > MAX_LINE_CHARS) {
                break;
            }
            chars += line.getText().length();
            picked.addFirst(line);
        }
        picked.stream().sorted((a, b) -> Integer.compare(a.getSeq(), b.getSeq())).forEach(line -> {
            ObjectNode node = result.addObject()
                    .put("seq", line.getSeq())
                    .put("startMs", line.getStartMs())
                    .put("text", line.getText())
                    .put("lowConfidence", line.isLowConfidence());
            if (line.getEndMs() == null) {
                node.putNull("endMs");
            } else {
                node.put("endMs", line.getEndMs());
            }
            if (line.getKind() == null) {
                node.putNull("kind");
            } else {
                node.put("kind", line.getKind());
            }
        });
        return result;
    }

    /**
     * 마지막으로 받은 실시간 요약의 summary[] 그대로 (챗봇 명세 v0.5 3.6). 안건 보드에 들어가지 않고 최근 전사 줄 밖인
     * 회의 초반 이야기를 찾는 데 쓴다. 받을 때 이미 200개, 항목 글 2,000자로 막아서 자르지 않는다. 없으면 빈 배열
     */
    private ArrayNode liveSummary(Long meetingId) {
        return liveSummaryRepository.findById(meetingId)
                .map(saved -> jsonMapper.readTree(saved.getSummary()))
                .filter(JsonNode::isArray)
                .map(ArrayNode.class::cast)
                .orElseGet(jsonMapper::createArrayNode);
    }

    /** 워크스페이스 프로필 이름 ("내 할 일" 같은 질문에 쓴다). 못 가져오면 넘기지 않는다 */
    private String userName(Long userId, Long workspaceId) {
        try {
            UserSummary user = userClient.findUsers(Set.of(userId), workspaceId).get(userId);
            return user == null ? null : user.name();
        } catch (RuntimeException e) {
            log.warn("챗봇 질문자 이름을 가져오지 못했습니다 (userId={}): {}", userId, e.getMessage());
            return null;
        }
    }

    /** ai-service에 보낼 준비를 마친 질문. body에는 질문, 대화 기록, 진행 중 회의 내용이 들어 있다 (로그에 남기지 않는다) */
    public record Prepared(Long meetingId, Long userId, String query, Long folderId, List<Long> materialIds,
                           ObjectNode body) {

        @Override
        public String toString() {
            return "Prepared[meetingId=" + meetingId + ", userId=" + userId + "]";
        }
    }

    /** 흘려 보내기 로그용: 첫 조각까지 걸린 시간과 조각 수를 세며 그대로 넘긴다 */
    private static final class StreamStats implements ChatStreamListener {

        private final ChatStreamListener target;
        private final long startedNanos;
        private long firstDeltaNanos = -1;
        private int deltas;

        StreamStats(ChatStreamListener target, long startedNanos) {
            this.target = target;
            this.startedNanos = startedNanos;
        }

        @Override
        public void delta(String text) {
            if (firstDeltaNanos < 0) {
                firstDeltaNanos = System.nanoTime();
            }
            deltas++;
            target.delta(text);
        }

        @Override
        public void ping() {
            target.ping();
        }

        Long firstDeltaMs() {
            return firstDeltaNanos < 0 ? null : (firstDeltaNanos - startedNanos) / 1_000_000;
        }

        int deltas() {
            return deltas;
        }

        long elapsedMs() {
            return (System.nanoTime() - startedNanos) / 1_000_000;
        }
    }
}
