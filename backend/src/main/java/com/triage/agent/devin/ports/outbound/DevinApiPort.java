package com.triage.agent.devin.ports.outbound;

import java.util.List;

import com.triage.agent.devin.domain.Attachment;
import com.triage.agent.devin.domain.DevinSession;
import com.triage.agent.devin.domain.MessagePage;
import com.triage.agent.devin.domain.NewSession;
import com.triage.agent.devin.domain.Playbook;

import reactor.core.publisher.Mono;

/**
 * Devin's v3 organization API. Every method fails with
 * {@link com.triage.agent.devin.domain.DevinApiException}, whose status says whether trying again
 * later can help.
 */
public interface DevinApiPort {

    /** One cheap authenticated call, to prove the settings work. Answers with what was proved. */
    Mono<String> check();

    Mono<Attachment> upload(String fileName, String contentType, byte[] content);

    Mono<DevinSession> createSession(NewSession session);

    Mono<DevinSession> getSession(String sessionId);

    /** @param after the cursor from the previous page, or null for the first */
    Mono<MessagePage> messages(String sessionId, String after);

    /** @param attachmentUrls files uploaded earlier that go with the message; may be empty */
    Mono<DevinSession> sendMessage(String sessionId, String message, List<String> attachmentUrls);

    Mono<DevinSession> terminate(String sessionId);

    Mono<List<Playbook>> playbooks();

    Mono<Playbook> playbook(String playbookId);

    Mono<Playbook> createPlaybook(String title, String body, String macro);
}
