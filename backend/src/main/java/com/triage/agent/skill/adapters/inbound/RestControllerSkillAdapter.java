package com.triage.agent.skill.adapters.inbound;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.triage.agent.skill.adapters.outbound.FolderSkillsAdapter;
import com.triage.agent.skill.domain.Skill;
import com.triage.agent.skill.ports.inbound.SkillInboundPort;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

@RestController
@RequiredArgsConstructor
@RequestMapping("/v1")
public class RestControllerSkillAdapter {

    private final SkillInboundPort useCase;
    private final FolderSkillsAdapter folders;

    /**
     * @param folder where the person puts skills of their own
     */
    public record Skills(List<Skill> skills, String folder) {
    }

    /** The skills that can be attached to a message, read from disk now. */
    @GetMapping("/skills")
    public Mono<Skills> skills() {
        return useCase.list().map(skills -> new Skills(skills, folders.ownFolder().toString()));
    }
}
