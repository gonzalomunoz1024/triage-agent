package com.triage.agent.workspace.domain;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * What is different in the repositories that were asked about.
 *
 * @param repos one entry for each name asked for, in the order asked
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record Changes(List<RepoChanges> repos) {
}
