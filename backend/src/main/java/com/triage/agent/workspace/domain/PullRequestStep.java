package com.triage.agent.workspace.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * How one step towards a pull request went: the commit, or the push.
 *
 * <p>Every field is written out, the empty ones as null.
 *
 * @param plan    where the repository stands afterwards
 * @param done    the step was carried out
 * @param problem a sentence the person can act on when it was not
 * @param output  the last lines git printed, without credentials, when git said something worth
 *                reading: why it refused, or what a hook wrote
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record PullRequestStep(PullRequestPlan plan, boolean done, String problem, String output) {
}
