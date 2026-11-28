package com.triage.agent.skill.adapters.outbound;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.springframework.core.annotation.Order;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import com.triage.agent.skill.domain.Skill;
import com.triage.agent.skill.ports.outbound.SkillSourcePort;

import lombok.extern.slf4j.Slf4j;

/** The skills that ship with the app: {@code src/main/resources/skills/*.md}. */
@Slf4j
@Component
@Order(1)
public class BuiltInSkillsAdapter implements SkillSourcePort {

    private static final String PATTERN = "classpath:/skills/*.md";

    /** They cannot change while the app runs, so they are read once. */
    private volatile List<Skill> loaded;

    @Override
    public List<Skill> load() {
        List<Skill> skills = loaded;
        if (skills == null) {
            skills = read();
            loaded = skills;
        }
        return skills;
    }

    private static List<Skill> read() {
        List<Skill> skills = new ArrayList<>();
        try {
            Resource[] files = new PathMatchingResourcePatternResolver().getResources(PATTERN);
            for (Resource file : files) {
                String name = file.getFilename();
                if (name == null) {
                    continue;
                }
                try (var in = file.getInputStream()) {
                    skills.add(Skill.parse(name.substring(0, name.length() - ".md".length()), Skill.BUILT_IN,
                            new String(in.readAllBytes(), StandardCharsets.UTF_8)));
                }
            }
        } catch (IOException e) {
            log.warn("could not read the built-in skills: {}", e.toString());
        }
        skills.sort(Comparator.comparing(Skill::id));
        return List.copyOf(skills);
    }
}
