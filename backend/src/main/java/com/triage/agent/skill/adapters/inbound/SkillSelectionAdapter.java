package com.triage.agent.skill.adapters.inbound;

import java.util.List;

import org.springframework.stereotype.Component;

import com.triage.agent.bridge.ports.outbound.SelectionPort;
import com.triage.agent.skill.domain.Skill;
import com.triage.agent.skill.ports.inbound.SkillInboundPort;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/** Writes the skills attached to a message out for the model, in front of what the person typed. */
@Component
@RequiredArgsConstructor
public class SkillSelectionAdapter implements SelectionPort {

    private final SkillInboundPort skills;

    @Override
    public String kind() {
        return SKILLS;
    }

    @Override
    public Mono<String> describe(List<String> picks) {
        return skills.find(picks).map(SkillSelectionAdapter::write);
    }

    static String write(List<Skill> skills) {
        StringBuilder text = new StringBuilder(skills.size() == 1
                ? "The user attached a skill to this message. Follow it for the request below.\n"
                : "The user attached these skills to this message. Follow them for the request below.\n");
        for (Skill skill : skills) {
            text.append("\n<skill name=\"").append(skill.name().replace('"', '\'')).append("\">\n")
                    .append(skill.body()).append("\n</skill>\n");
        }
        return text.toString().strip();
    }
}
