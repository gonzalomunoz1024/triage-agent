package com.triage.agent.skill.application;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.triage.agent.skill.domain.Skill;
import com.triage.agent.skill.ports.inbound.SkillInboundPort;
import com.triage.agent.skill.ports.outbound.SkillSourcePort;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Brings the skills of every source together. Sources are asked in their {@code @Order}; a skill
 * from a later source replaces one with the same id from an earlier one, which is how a file of
 * the person's own takes the place of a built-in skill.
 */
@Slf4j
@Service
public class SkillUseCase implements SkillInboundPort {

    /** More than anyone can pick from; a folder with thousands of files must not flood the page. */
    static final int MAX_SKILLS = 300;

    private final List<SkillSourcePort> sources;

    public SkillUseCase(List<SkillSourcePort> sources) {
        this.sources = List.copyOf(sources);
    }

    @Override
    public Mono<List<Skill>> list() {
        return Mono.fromCallable(this::load).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<List<Skill>> find(List<String> ids) {
        return list().map(all -> {
            List<Skill> found = new ArrayList<>();
            for (String id : ids) {
                found.add(all.stream().filter(skill -> skill.id().equals(id)).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("There is no skill named " + id
                                + ". It may have been renamed or removed: pick it again.")));
            }
            return List.copyOf(found);
        });
    }

    private List<Skill> load() {
        Map<String, Skill> byId = new LinkedHashMap<>();
        for (SkillSourcePort source : sources) {
            try {
                for (Skill skill : source.load()) {
                    // replaced in place, so a skill of the person's own keeps the built-in one's spot
                    byId.put(skill.id(), skill);
                }
            } catch (RuntimeException e) {
                log.warn("could not read skills from {}: {}", source.getClass().getSimpleName(), e.toString());
            }
        }
        return byId.values().stream().limit(MAX_SKILLS).toList();
    }
}
