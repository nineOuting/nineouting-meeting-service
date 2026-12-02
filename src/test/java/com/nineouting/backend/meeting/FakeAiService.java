package com.nineouting.backend.meeting;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 테스트용 가짜 ai-service. 받은 요청(성공한 것만)을 쌓아 두고, 정한 대로 응답한다.
 * 모든 API 테스트가 같은 서버를 쓰므로 요청은 회의 ID로 골라 본다.
 */
public final class FakeAiService {

    private static final HttpServer SERVER;
    private static final List<Received> RECEIVED = new CopyOnWriteArrayList<>();
    private static final AtomicInteger STATUS = new AtomicInteger(200);
    /** 0보다 크면 다음 줄 묶음 한 번을 409로 거절하고 이 번호를 기다린다고 답한다 */
    private static final AtomicInteger CONFLICT_ONCE = new AtomicInteger();
    /** 0보다 크면 다음 요청 한 번을 이 상태 코드로 거절한다 (kind별: events / batches) */
    private static final Map<String, AtomicInteger> REJECT_ONCE = Map.of(
            "events", new AtomicInteger(), "batches", new AtomicInteger());
    /** REQ-185 챗봇 답 (POST /internal/rag/chat). 상태 코드가 200이 아니면 그 코드로 거절한다 */
    private static final AtomicReference<String> CHAT_ANSWER = new AtomicReference<>(
            "{\"status\":\"no_result\",\"basis\":null,\"answer\":\"회의 자료에서 찾을 수 없어요\",\"citations\":[],\"errorCode\":null}");
    private static final AtomicInteger CHAT_STATUS = new AtomicInteger(200);
    /** 흘려 보내기에서 이 자리에 오면 받는 쪽이 끊을 때까지 ping을 보낸다 (최대 30초) */
    public static final String HOLD = "HOLD";
    /** SCRUM-472 챗봇 흘려 보내기 (POST /internal/rag/chat/stream). 200이면 이 조각들을 차례로 보낸다 */
    private static final AtomicReference<List<String>> CHAT_STREAM = new AtomicReference<>(List.of());
    private static final AtomicInteger CHAT_STREAM_STATUS = new AtomicInteger(200);
    /** 흘려 보내다 받는 쪽이 연결을 끊으면 내려간다 */
    private static final AtomicReference<CountDownLatch> CHAT_STREAM_CLOSED = new AtomicReference<>(new CountDownLatch(1));
    /** null이 아니면 문서 넣기를 이 본문의 400으로 거절한다 */
    private static final AtomicReference<String> INGEST_REJECT = new AtomicReference<>();
    /** minutes-service 대신: 폴더 번호 → 작성 완료 회의록 번호 (GET /internal/minutes/rag-docs) */
    private static final Map<Long, String> MINUTES_DOCS = new java.util.concurrent.ConcurrentHashMap<>();

    static {
        try {
            SERVER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        SERVER.createContext("/", FakeAiService::handle);
        // 흘려 보내기는 연결을 붙잡고 있으므로 요청마다 따로 처리한다 (다른 테스트의 요청이 막히지 않게)
        SERVER.setExecutor(Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "fake-ai-service");
            thread.setDaemon(true);
            return thread;
        }));
        SERVER.start();
    }

    private FakeAiService() {
    }

    public static String baseUrl() {
        return "http://127.0.0.1:" + SERVER.getAddress().getPort();
    }

    /** ai-service가 장애일 때처럼 응답하게 한다 (200으로 되돌릴 때도 쓴다) */
    public static void respondWith(int status) {
        STATUS.set(status);
    }

    public static void conflictOnce(int expectedBatch) {
        CONFLICT_ONCE.set(expectedBatch);
    }

    /** kind(events / batches)의 다음 요청 한 번을 status로 거절한다 */
    public static void rejectOnce(String kind, int status) {
        REJECT_ONCE.get(kind).set(status);
    }

    public static void chatAnswer(int status, String body) {
        CHAT_STATUS.set(status);
        CHAT_ANSWER.set(body);
    }

    /** 흘려 보내기 응답. 200이면 parts(SSE 원문 조각, 또는 HOLD)를 차례로 보내고 닫는다 */
    public static void chatStream(int status, String... parts) {
        CHAT_STREAM_STATUS.set(status);
        CHAT_STREAM.set(List.of(parts));
        CHAT_STREAM_CLOSED.set(new CountDownLatch(1));
    }

    /** 흘려 보내던 중 받는 쪽이 연결을 끊었는지 (seconds 안에) */
    public static boolean awaitChatStreamClosed(long seconds) throws InterruptedException {
        return CHAT_STREAM_CLOSED.get().await(seconds, TimeUnit.SECONDS);
    }

    public static void rejectIngest(String body) {
        INGEST_REJECT.set(body);
    }

    public static void minutesDocs(Long folderId, String idsJson) {
        MINUTES_DOCS.put(folderId, idsJson);
    }

    /** RAG 요청 중 경로가 path로 시작하는 것 (메서드와 함께: "POST /internal/rag/documents") */
    public static List<String> receivedRag(String methodAndPath) {
        return RECEIVED.stream().filter(received -> received.path().startsWith(methodAndPath))
                .map(Received::body).toList();
    }

    /** 이 회의로 받은 요청 본문. kind: events / batches */
    public static List<String> received(Long meetingId, String kind) {
        String path = "/internal/meetings/" + meetingId + "/" + kind;
        return RECEIVED.stream().filter(received -> received.path().equals(path)).map(Received::body).toList();
    }

    /** 이 회의로 받은 요청 종류(events / batches)를 받은 순서대로 */
    public static List<String> receivedKinds(Long meetingId) {
        String prefix = "/internal/meetings/" + meetingId + "/";
        return RECEIVED.stream().filter(received -> received.path().startsWith(prefix))
                .map(received -> received.path().substring(prefix.length())).toList();
    }

    private static void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (path.startsWith("/internal/rag/") || path.startsWith("/internal/minutes/")) {
            handleRag(exchange, path, body);
            return;
        }
        String kind = path.substring(path.lastIndexOf('/') + 1);
        int reject = REJECT_ONCE.containsKey(kind) ? REJECT_ONCE.get(kind).getAndSet(0) : 0;
        if (reject > 0) {
            respond(exchange, reject, "{\"error\":\"INVALID_INPUT\",\"detail\":\"시험용 거절\"}");
            return;
        }
        int conflict = path.endsWith("/batches") ? CONFLICT_ONCE.getAndSet(0) : 0;
        if (conflict > 0) {
            respond(exchange, 409, "{\"expectedBatch\":" + conflict + "}");
            return;
        }
        int status = STATUS.get();
        if (status < 300) {
            RECEIVED.add(new Received(path, body));
        }
        respond(exchange, status, "");
    }

    private static void handleRag(HttpExchange exchange, String path, String body) throws IOException {
        String method = exchange.getRequestMethod();
        if (path.equals("/internal/minutes/rag-docs")) {
            String query = exchange.getRequestURI().getQuery();
            Long folderId = Long.valueOf(query.substring(query.indexOf('=') + 1));
            respond(exchange, 200, MINUTES_DOCS.getOrDefault(folderId, "[]"));
            return;
        }
        String reject = INGEST_REJECT.get();
        if (reject != null && path.equals("/internal/rag/documents") && "POST".equals(method)) {
            respond(exchange, 400, reject);
            return;
        }
        int status = switch (path) {
            case "/internal/rag/chat" -> CHAT_STATUS.get();
            case "/internal/rag/chat/stream" -> CHAT_STREAM_STATUS.get();
            default -> STATUS.get();
        };
        if (status >= 300) {
            respond(exchange, status, "{\"error\":\"NOT_READY\"}");
            return;
        }
        RECEIVED.add(new Received(method + " " + path, body));
        switch (method + " " + path.replaceAll("/\\d+$", "/{id}")) {
            case "POST /internal/rag/documents" -> respond(exchange, 202, "{\"status\":\"accepted\"}");
            case "POST /internal/rag/chat" -> respond(exchange, 200, CHAT_ANSWER.get());
            case "POST /internal/rag/chat/stream" -> stream(exchange);
            case "GET /internal/rag/documents/upload/{id}" -> respond(exchange, 404, "{\"error\":\"NOT_FOUND\"}");
            default -> respond(exchange, 204, "");
        }
    }

    private static void stream(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
        exchange.sendResponseHeaders(200, 0);
        OutputStream out = exchange.getResponseBody();
        try {
            for (String part : CHAT_STREAM.get()) {
                if (HOLD.equals(part)) {
                    hold(out);
                } else {
                    out.write(part.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            }
        } catch (IOException e) {
            CHAT_STREAM_CLOSED.get().countDown();
        } finally {
            exchange.close();
        }
    }

    private static void hold(OutputStream out) throws IOException {
        long until = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < until) {
            out.write(": ping\n\n".getBytes(StandardCharsets.UTF_8));
            out.flush();
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    private record Received(String path, String body) {
    }
}
