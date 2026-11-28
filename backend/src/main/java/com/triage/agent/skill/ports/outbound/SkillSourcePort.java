package com.triage.agent.skill.ports.outbound;

import java.util.List;

import com.triage.agent.skill.domain.Skill;

/** One place skills are kept. */
public interface SkillSourcePort {

    /**
     * Reads the skills kept here. May touch the disk, so it is called off the event loop. A place
     * that cannot be read has no skills; it never fails the others.
     */
    List<Skill> load();
}
