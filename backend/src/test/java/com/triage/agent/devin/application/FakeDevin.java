package com.triage.agent.devin.application;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.triage.agent.devin.domain.Attachment;
import com.triage.agent.devin.domain.DevinApiException;
import com.triage.agent.devin.domain.DevinMessage;
import com.triage.agent.devin.domain.DevinSession;
import com.triage.agent.devin.domain.MessagePage;
import com.triage.agent.devin.domain.NewSession;
import com.triage.agent.devin.domain.Playbook;
import com.triage.agent.devin.ports.outbound.DevinApiPort;

import reactor.core.publisher.Mono;

/** An in-memory Devin whose session moves one step along {@link #script} on each check. */
class FakeDevin implements DevinApiPort {

    /** One message the app sent, with the files that went with it. */
    record Sent(String message, List<String> attachmentUrls) {
    }

    /** One try at uploading a file, whether it got through or not. */
    record UploadTry(String name, String contentType, int bytes) {
    }

    final List<String> uploads = new CopyOnWriteArrayList<>();
    final List<UploadTry> uploadTries = new CopyOnWriteArrayList<>();
    final List<NewSession> sessions = new CopyOnWriteArrayList<>();
    final List<String> sent = new CopyOnWriteArrayList<>();
    final List<Sent> sentWithFiles = new CopyOnWriteArrayList<>();
    final List<Playbook> createdPlaybooks = new CopyOnWriteArrayList<>();
    final Map<String, Playbook> playbooks = new ConcurrentHashMap<>();
    final List<DevinMessage> messages = new CopyOnWriteArrayList<>();
    final List<String> terminated = new CopyOnWriteArrayList<>();
    final List<String> messageCursors = new CopyOnWriteArrayList<>();
    volatile DevinApiException createPlaybookError;
    volatile DevinApiException getSessionError;
    volatile DevinApiException checkError;
    volatile DevinApiException listPlaybooksError;
    /** Every upload fails with this. */
    volatile DevinApiException uploadError;
    /** The next upload fails with this, then uploads work again. */
    volatile DevinApiException uploadErrorOnce;
    /** An upload of more bytes than this is refused with 413, as a gateway with a small limit does; 0 for no limit. */
    volatile long maxUploadBytes;
    /**
     * A message of this many characters or more is refused with 400, in the words Devin uses; 0 for no
     * limit. Devin's own limit is 30,000.
     */
    volatile int maxMessageChars;
    /** The prompt that starts a session is held to {@link #maxMessageChars} as well. */
    volatile boolean promptsHaveTheLimitToo;
    /** The length of every message the app tried to send, refused or not. */
    final List<Integer> sendTries = new CopyOnWriteArrayList<>();
    /** The lengths of the messages that were refused for their length. */
    final List<Integer> refusedForLength = new CopyOnWriteArrayList<>();
    /** Every message fails with this, as while Devin or the way to it is down. */
    volatile DevinApiException sendError;
    /** The message that is this many sends from now fails once with 502; 0 for none. */
    volatile int failSendNumber;
    /** The next message fails with this, then messages work again. */
    volatile DevinApiException sendErrorOnce;
    /** The next session creation fails with this, then it works. */
    volatile DevinApiException createSessionErrorOnce;
    /** Messages per page; 0 for everything in one page. */
    volatile int pageSize;
    /** What the structured answer holds once the session has an answer. */
    volatile ObjectNode answer = new ObjectMapper().createObjectNode().put("summary", "Wrong port")
            .put("confidence", 85);
    /** The session has its answer although it only says it is waiting. */
    volatile boolean answeredWhileWaiting;

    /**
     * What the structured output holds while Devin works, one per step of the script; a step past the
     * end, or a null, has none. It is how Devin reports its plan before it has an answer.
     */
    volatile List<ObjectNode> working = List.of();

    /** status/detail pairs the session goes through, one per check; the last one repeats. */
    volatile List<String[]> script = List.of(new String[] {"running", "working"},
            new String[] {"running", "finished"});
    private volatile int step = -1;

    @Override
    public Mono<String> check() {
        return checkError != null ? Mono.error(checkError) : Mono.just("An authenticated call worked.");
    }

    @Override
    public Mono<Attachment> upload(String fileName, String contentType, byte[] content) {
        uploadTries.add(new UploadTry(fileName, contentType, content.length));
        DevinApiException once = uploadErrorOnce;
        if (once != null) {
            uploadErrorOnce = null;
            return Mono.error(once);
        }
        if (uploadError != null) {
            return Mono.error(uploadError);
        }
        if (maxUploadBytes > 0 && content.length > maxUploadBytes) {
            return Mono.error(new DevinApiException(413, "Request Entity Too Large"));
        }
        uploads.add(fileName);
        return Mono.just(new Attachment(fileName, "https://files.example/" + fileName, content.length));
    }

    @Override
    public Mono<DevinSession> createSession(NewSession session) {
        if (maxMessageChars > 0 && promptsHaveTheLimitToo && session.prompt().length() >= maxMessageChars) {
            refusedForLength.add(session.prompt().length());
            return Mono.error(new DevinApiException(400, "Message is too long. Must be less than " + maxMessageChars
                    + " characters."));
        }
        sessions.add(session);
        DevinApiException once = createSessionErrorOnce;
        if (once != null) {
            createSessionErrorOnce = null;
            return Mono.error(once);
        }
        return Mono.just(session("new", null));
    }

    @Override
    public Mono<DevinSession> getSession(String sessionId) {
        if (getSessionError != null) {
            return Mono.error(getSessionError);
        }
        step = Math.min(step + 1, script.size() - 1);
        String[] now = script.get(step);
        if (step == 1 && messages.isEmpty()) {
            messages.add(new DevinMessage("e1", "devin", "Found it: PRICING_URL points at the wrong port\nDetails",
                    1_700_000_000));
            messages.add(new DevinMessage("e2", "user", "echo of the prompt", 1_700_000_001));
        }
        return Mono.just(session(now[0], now[1]));
    }

    /** Starts the script again from its first step, as a new message to a real session would. */
    void restart(List<String[]> next) {
        script = next;
        step = -1;
    }

    private DevinSession session(String status, String detail) {
        boolean finished = "finished".equals(detail) || "exit".equals(status)
                || answeredWhileWaiting && "waiting_for_user".equals(detail);
        ObjectNode sofar = step >= 0 && step < working.size() ? working.get(step) : null;
        return new DevinSession("devin-abc", "https://app.devin.example/sessions/abc", "t", status, detail, 2.0,
                finished ? List.of(new DevinSession.PullRequest("https://github.example/acme/checkout-cd/pull/3", "open"))
                        : List.of(),
                finished ? answer : sofar, 1_700_000_000L + Math.max(step, 0));
    }

    @Override
    public Mono<MessagePage> messages(String sessionId, String after) {
        messageCursors.add(String.valueOf(after));
        List<DevinMessage> all = new ArrayList<>(messages);
        if (pageSize <= 0) {
            return Mono.just(new MessagePage(all, false, null));
        }
        int from = after == null ? 0 : Integer.parseInt(after);
        int to = Math.min(all.size(), from + pageSize);
        boolean more = to < all.size();
        return Mono.just(new MessagePage(all.subList(from, to), more, more ? String.valueOf(to) : null));
    }

    @Override
    public Mono<DevinSession> sendMessage(String sessionId, String message, List<String> attachmentUrls) {
        sendTries.add(message.length());
        if (sendError != null) {
            return Mono.error(sendError);
        }
        if (failSendNumber > 0 && --failSendNumber == 0) {
            return Mono.error(new DevinApiException(502, "bad gateway"));
        }
        if (sendErrorOnce != null) {
            DevinApiException error = sendErrorOnce;
            sendErrorOnce = null;
            return Mono.error(error);
        }
        if (maxMessageChars > 0 && message.length() >= maxMessageChars) {
            refusedForLength.add(message.length());
            return Mono.error(new DevinApiException(400, "Message is too long. Must be less than " + maxMessageChars
                    + " characters."));
        }
        sent.add(message);
        sentWithFiles.add(new Sent(message, attachmentUrls == null ? List.of() : List.copyOf(attachmentUrls)));
        return Mono.just(session("running", "working"));
    }

    @Override
    public Mono<DevinSession> terminate(String sessionId) {
        terminated.add(sessionId);
        return Mono.just(session("exit", null));
    }

    @Override
    public Mono<List<Playbook>> playbooks() {
        return listPlaybooksError != null ? Mono.error(listPlaybooksError) : Mono.just(List.copyOf(playbooks.values()));
    }

    @Override
    public Mono<Playbook> playbook(String playbookId) {
        Playbook found = playbooks.get(playbookId);
        return found == null ? Mono.error(new DevinApiException(404, "not found")) : Mono.just(found);
    }

    @Override
    public Mono<Playbook> createPlaybook(String title, String body, String macro) {
        if (createPlaybookError != null) {
            return Mono.error(createPlaybookError);
        }
        Playbook created = new Playbook("playbook-" + (playbooks.size() + 1), title, body, macro);
        playbooks.put(created.playbookId(), created);
        createdPlaybooks.add(created);
        return Mono.just(created);
    }
}
