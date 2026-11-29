package com.triage.agent.devin.adapters.outbound;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.util.UriBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.devin.config.DevinProperties;
import com.triage.agent.devin.domain.Attachment;
import com.triage.agent.devin.domain.DevinApiException;
import com.triage.agent.devin.domain.DevinMessage;
import com.triage.agent.devin.domain.DevinSession;
import com.triage.agent.devin.domain.MessagePage;
import com.triage.agent.devin.domain.NewSession;
import com.triage.agent.devin.domain.Playbook;
import com.triage.agent.devin.ports.outbound.DevinApiPort;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

/**
 * Devin's v3 organization API over HTTP. Paths are {@code {base-url}/v3/organizations/{org-id}/...},
 * so the base URL can be Devin's own API or a company gateway in front of it.
 * <ul>
 *   <li>Every call has the configured timeout (30 seconds by default).</li>
 *   <li>A 401 drops the cached OAuth token and the call is tried once more with a new one.</li>
 *   <li>Reads are retried twice on network errors, 429 and 5xx. Writes are not, so a session or a
 *       message is never created twice.</li>
 * </ul>
 */
@Slf4j
@Component
public class DevinHttpAdapter implements DevinApiPort {

    static final int MESSAGE_PAGE = 200;
    static final int PLAYBOOK_PAGES = 3;
    private static final int MAX_UPLOAD_BYTES = 120 * 1024 * 1024;
    static final String PROBE_SESSION = "devin-triage-agent-connection-check";

    private final DevinProperties properties;
    private final DevinTokenProvider tokens;
    private final ObjectMapper mapper;
    private final WebClient http;
    private final Duration retryBackoff;

    @Autowired
    public DevinHttpAdapter(DevinProperties properties, DevinTokenProvider tokens, ObjectMapper mapper,
            WebClient.Builder builder) {
        this(properties, tokens, mapper, builder, Duration.ofSeconds(1));
    }

    DevinHttpAdapter(DevinProperties properties, DevinTokenProvider tokens, ObjectMapper mapper,
            WebClient.Builder builder, Duration retryBackoff) {
        this.properties = properties;
        this.tokens = tokens;
        this.mapper = mapper;
        this.retryBackoff = retryBackoff;
        this.http = DevinTrust.apply(builder, properties)
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
                .build();
    }

    // ── port ─────────────────────────────────────────────────────────────────

    /**
     * Lists one session. A gateway may route only the calls a company uses and answer 404 or 405 for
     * the list; then a session that cannot exist is asked for instead, where "not found" still proves
     * that the gateway let an authenticated call through.
     */
    @Override
    public Mono<String> check() {
        return read(HttpMethod.GET, "/sessions", uri -> uri.queryParam("first", 1))
                .thenReturn("An authenticated call worked.")
                .onErrorResume(DevinApiException.class, error -> error.status() != 404 && error.status() != 405
                        ? Mono.error(error)
                        : read(HttpMethod.GET, "/sessions/" + PROBE_SESSION, Function.identity())
                                .thenReturn("An authenticated call worked.")
                                .onErrorResume(DevinApiException.class, probe -> probe.status() == 404
                                        || probe.status() == 400 || probe.status() == 422
                                                ? Mono.just("The connection does not allow listing sessions, but an "
                                                        + "authenticated call got through.")
                                                : Mono.error(probe)));
    }

    /**
     * Uploads one file as a multipart form with the field {@code file}. The body is put together
     * here and sent in one piece, so the request says its length up front (Content-Length). Left to
     * the HTTP client, a multipart body goes out in chunks of unknown total length, and a gateway
     * that has to know the size before it lets a body through refuses that with 413 or 411, whatever
     * the size of the file.
     */
    @Override
    public Mono<Attachment> upload(String fileName, String contentType, byte[] content) {
        if (content.length > MAX_UPLOAD_BYTES) {
            return Mono.error(new DevinApiException(413, fileName + " is too large to upload."));
        }
        String boundary = "triage-agent-" + HexFormat.of().formatHex(randomBytes(12));
        byte[] body = multipart(boundary, fileName, contentType, content);
        return call(HttpMethod.POST, "/attachments", Function.identity(), spec -> spec
                .header(HttpHeaders.CONTENT_TYPE, MediaType.MULTIPART_FORM_DATA_VALUE + "; boundary=" + boundary)
                .contentLength(body.length)
                .bodyValue(body), false)
                .map(json -> new Attachment(json.path("name").asText(fileName), required(json, "url"),
                        content.length));
    }

    /** One file as a multipart form: the part's headers, the bytes as they are, and the closing boundary. */
    static byte[] multipart(String boundary, String fileName, String contentType, byte[] content) {
        // a quote or a line break in the name would end the header early
        String name = fileName == null || fileName.isBlank() ? "file"
                : fileName.replaceAll("[\"\\\\\\r\\n]", "_");
        byte[] head = ("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + name + "\"\r\n"
                + "Content-Type: " + contentType + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] tail = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        byte[] body = new byte[head.length + content.length + tail.length];
        System.arraycopy(head, 0, body, 0, head.length);
        System.arraycopy(content, 0, body, head.length, content.length);
        System.arraycopy(tail, 0, body, head.length + content.length, tail.length);
        return body;
    }

    private static byte[] randomBytes(int count) {
        byte[] bytes = new byte[count];
        java.util.concurrent.ThreadLocalRandom.current().nextBytes(bytes);
        return bytes;
    }

    @Override
    public Mono<DevinSession> createSession(NewSession session) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("prompt", session.prompt());
        putIfPresent(body, "repos", session.repos());
        putIfPresent(body, "title", session.title());
        putIfPresent(body, "tags", session.tags());
        putIfPresent(body, "max_acu_limit", session.maxAcuLimit());
        putIfPresent(body, "playbook_id", session.playbookId());
        putIfPresent(body, "attachment_urls", session.attachmentUrls() == null || session.attachmentUrls().isEmpty()
                ? null : session.attachmentUrls());
        putIfPresent(body, "structured_output_schema", session.structuredOutputSchema());
        putIfPresent(body, "devin_mode", session.devinMode());
        return write(HttpMethod.POST, "/sessions", body).map(this::session);
    }

    @Override
    public Mono<DevinSession> getSession(String sessionId) {
        return read(HttpMethod.GET, "/sessions/" + segment(sessionId), Function.identity()).map(this::session);
    }

    @Override
    public Mono<MessagePage> messages(String sessionId, String after) {
        return read(HttpMethod.GET, "/sessions/" + segment(sessionId) + "/messages", uri -> {
            uri.queryParam("first", MESSAGE_PAGE);
            if (after != null) {
                uri.queryParam("after", after);
            }
            return uri;
        }).map(json -> {
            List<DevinMessage> items = new ArrayList<>();
            for (JsonNode item : json.path("items")) {
                items.add(new DevinMessage(item.path("event_id").asText(""), item.path("source").asText(""),
                        item.path("message").asText(""), item.path("created_at").asLong(0)));
            }
            String cursor = json.path("end_cursor").isTextual() ? json.path("end_cursor").asText() : null;
            return new MessagePage(items, json.path("has_next_page").asBoolean(false), cursor);
        });
    }

    @Override
    public Mono<DevinSession> sendMessage(String sessionId, String message, List<String> attachmentUrls) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", message);
        putIfPresent(body, "attachment_urls", attachmentUrls == null || attachmentUrls.isEmpty() ? null
                : attachmentUrls);
        return write(HttpMethod.POST, "/sessions/" + segment(sessionId) + "/messages", body).map(this::session);
    }

    @Override
    public Mono<DevinSession> terminate(String sessionId) {
        return call(HttpMethod.DELETE, "/sessions/" + segment(sessionId), Function.identity(), spec -> spec, false)
                .map(this::session);
    }

    @Override
    public Mono<List<Playbook>> playbooks() {
        return read(HttpMethod.GET, "/playbooks", uri -> uri.queryParam("first", 200))
                .expand(page -> page.path("has_next_page").asBoolean(false) && page.path("end_cursor").isTextual()
                        ? read(HttpMethod.GET, "/playbooks", uri -> uri.queryParam("first", 200)
                                .queryParam("after", page.path("end_cursor").asText()))
                        : Mono.empty())
                .take(PLAYBOOK_PAGES)
                .flatMapIterable(page -> page.path("items"))
                .map(this::playbook)
                .collectList();
    }

    @Override
    public Mono<Playbook> playbook(String playbookId) {
        return read(HttpMethod.GET, "/playbooks/" + segment(playbookId), Function.identity()).map(this::playbook);
    }

    @Override
    public Mono<Playbook> createPlaybook(String title, String body, String macro) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("title", title);
        request.put("body", body);
        putIfPresent(request, "macro", macro);
        return write(HttpMethod.POST, "/playbooks", request).map(this::playbook);
    }

    // ── plumbing ─────────────────────────────────────────────────────────────

    private Mono<JsonNode> read(HttpMethod method, String path, Function<UriBuilder, UriBuilder> query) {
        return call(method, path, query, spec -> spec, true);
    }

    private Mono<JsonNode> write(HttpMethod method, String path, Object body) {
        return call(method, path, Function.identity(), spec -> spec.contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body), false);
    }

    private Mono<JsonNode> call(HttpMethod method, String path, Function<UriBuilder, UriBuilder> query,
            Function<WebClient.RequestBodySpec, WebClient.RequestHeadersSpec<?>> body, boolean retryable) {
        if (!properties.configured()) {
            return Mono.error(new DevinApiException(0, "Devin is not set up. " + properties.missing()));
        }
        Mono<JsonNode> once = Mono.defer(() -> tokens.token().flatMap(token -> body.apply(http.method(method)
                .uri(properties.baseUrl() + "/v3/organizations/" + properties.orgId().trim() + path,
                        uri -> query.apply(uri).build())
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .accept(MediaType.APPLICATION_JSON))
                .retrieve()
                .bodyToMono(String.class)
                .defaultIfEmpty("{}")
                .timeout(properties.requestTimeout())
                .map(this::parse)))
                .onErrorMap(error -> translate(method, path, error));

        Mono<JsonNode> withAuthRetry = once.onErrorResume(DevinApiException.class, error -> {
            if (error.status() == 401 && tokens.renewable()) {
                log.info("Devin answered 401; getting a new token and trying once more");
                tokens.invalidate();
                return once;
            }
            return Mono.error(error);
        });
        if (!retryable) {
            return withAuthRetry;
        }
        return withAuthRetry.retryWhen(Retry.backoff(2, retryBackoff)
                .filter(error -> error instanceof DevinApiException api && api.transientFailure())
                .onRetryExhaustedThrow((spec, signal) -> signal.failure()));
    }

    private JsonNode parse(String text) {
        try {
            JsonNode node = mapper.readTree(text);
            return node == null ? mapper.createObjectNode() : node;
        } catch (Exception e) {
            throw new DevinApiException(502, "Devin answered with something that is not JSON: " + clip(text));
        }
    }

    private Throwable translate(HttpMethod method, String path, Throwable error) {
        if (error instanceof DevinApiException) {
            return error;
        }
        if (error instanceof WebClientResponseException response) {
            int status = response.getStatusCode().value();
            log.info("Devin {} {} answered {}", method, path, status);
            return new DevinApiException(status, reason(response.getResponseBodyAsString(), status));
        }
        if (error instanceof WebClientRequestException request) {
            return new DevinApiException(0, connectionProblem(request.getMostSpecificCause()), error);
        }
        if (error instanceof TimeoutException) {
            return new DevinApiException(0, "no answer within " + properties.requestTimeout().toSeconds()
                    + " seconds", error);
        }
        return new DevinApiException(0, String.valueOf(error.getMessage()), error);
    }

    /** A certificate Java does not trust is the usual first failure behind a company gateway: say what to do. */
    public static String connectionProblem(Throwable cause) {
        String message = String.valueOf(cause.getMessage());
        if (cause instanceof java.security.cert.CertificateException || message.contains("PKIX")
                || message.contains("certification path") || message.contains("unable to find valid cert")) {
            return "Java does not trust the server's certificate. Set triage.devin.ca-file to your company's "
                    + "certificate authority file (a .pem), then restart the app.";
        }
        if (cause instanceof java.net.UnknownHostException) {
            return "the host name " + message + " could not be found. Check triage.devin.base-url, and that you are "
                    + "on the company network or VPN.";
        }
        return message;
    }

    /** Devin errors are usually {@code {"detail": "..."}}; gateways use other shapes. */
    private String reason(String body, int status) {
        if (body == null || body.isBlank()) {
            return "HTTP " + status;
        }
        try {
            JsonNode json = mapper.readTree(body);
            for (String field : List.of("detail", "message", "error_description", "error")) {
                JsonNode value = json.path(field);
                if (value.isTextual() && !value.asText().isBlank()) {
                    return clip(value.asText());
                }
                if (value.isArray() || value.isObject()) {
                    return clip(value.toString());
                }
            }
        } catch (Exception ignored) {
            // not JSON
        }
        return clip(body);
    }

    private DevinSession session(JsonNode json) {
        List<DevinSession.PullRequest> prs = new ArrayList<>();
        for (JsonNode pr : json.path("pull_requests")) {
            String url = pr.path("pr_url").asText("");
            if (!url.isEmpty()) {
                prs.add(new DevinSession.PullRequest(url, text(pr, "pr_state")));
            }
        }
        JsonNode output = json.path("structured_output");
        return new DevinSession(required(json, "session_id"), text(json, "url"), text(json, "title"),
                text(json, "status"), text(json, "status_detail"), json.path("acus_consumed").asDouble(0), prs,
                output.isMissingNode() || output.isNull() ? null : output, json.path("updated_at").asLong(0));
    }

    private Playbook playbook(JsonNode json) {
        return new Playbook(required(json, "playbook_id"), text(json, "title"), text(json, "body"), text(json, "macro"));
    }

    private static String required(JsonNode json, String field) {
        String value = text(json, field);
        if (value == null) {
            throw new DevinApiException(502, "Devin's answer has no " + field + ".");
        }
        return value;
    }

    private static String text(JsonNode json, String field) {
        JsonNode value = json.path(field);
        return value.isValueNode() && !value.isNull() && !value.asText().isEmpty() ? value.asText() : null;
    }

    private static void putIfPresent(Map<String, Object> body, String key, Object value) {
        if (value != null) {
            body.put(key, value);
        }
    }

    /** Ids go into the path; refuse anything that could change it. */
    private static String segment(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_.:-]+")) {
            throw new DevinApiException(400, "Not a valid Devin id: " + id);
        }
        return id;
    }

    private static String clip(String text) {
        String flat = text.replaceAll("\\s+", " ").strip();
        return flat.length() > 300 ? flat.substring(0, 297) + "..." : flat;
    }
}
