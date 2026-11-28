package com.triage.agent.skill.ports.inbound;

import java.util.List;

import com.triage.agent.skill.domain.Skill;

import reactor.core.publisher.Mono;

/** The skills the person can attach to a message. */
public interface SkillInboundPort {

    /** Every skill there is now, read from disk on each call so an edited file counts at once. */
    Mono<List<Skill>> list();

    /**
     * @param ids skill ids, in the order they were attached
     * @return those skills; errors with IllegalArgumentException naming an id there is no skill for
     */
    Mono<List<Skill>> find(List<String> ids);
}
