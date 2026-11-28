package com.triage.agent.devin.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class DevinDomainTest {

    private static DevinSession session(String status, String detail) {
        return new DevinSession("devin-1", "u", null, status, detail, 0, null, null);
    }

    @Test
    void mapsDevinStatusesToStages() {
        assertThat(SessionStage.of(session("new", null), TriageStage.STARTING).stage()).isEqualTo(TriageStage.STARTING);
        assertThat(SessionStage.of(session("running", "working"), TriageStage.STARTING).stage())
                .isEqualTo(TriageStage.RUNNING);
        assertThat(SessionStage.of(session("running", "waiting_for_user"), TriageStage.RUNNING).stage())
                .isEqualTo(TriageStage.NEEDS_YOU);
        assertThat(SessionStage.of(session("running", "finished"), TriageStage.RUNNING).stage())
                .isEqualTo(TriageStage.DONE);
        assertThat(SessionStage.of(session("exit", null), TriageStage.RUNNING).stage()).isEqualTo(TriageStage.DONE);
        assertThat(SessionStage.of(session("error", "error"), TriageStage.RUNNING).stage())
                .isEqualTo(TriageStage.FAILED);
        assertThat(SessionStage.of(session("suspended", "out_of_credits"), TriageStage.RUNNING).note())
                .contains("no capacity");
        // a finished session that later sleeps is still finished
        assertThat(SessionStage.of(session("suspended", "inactivity"), TriageStage.DONE).stage())
                .isEqualTo(TriageStage.DONE);
        assertThat(SessionStage.of(session("suspended", "inactivity"), TriageStage.RUNNING).stage())
                .isEqualTo(TriageStage.SUSPENDED);
    }

    @Test
    void thePlaybookKeyDependsOnReposAndTextNotOnOrder() {
        RepoTarget code = new RepoTarget("acme/checkout", "main", RepoTarget.Role.CODE, true, null);
        RepoTarget cd = new RepoTarget("acme/checkout-cd", null, RepoTarget.Role.DEPLOY, false, null);
        String body = PlaybookTemplate.body(List.of(code, cd));

        assertThat(PlaybookTemplate.key(List.of(code, cd), body)).isEqualTo(PlaybookTemplate.key(List.of(cd, code), body));
        assertThat(PlaybookTemplate.key(List.of(code), body)).isNotEqualTo(PlaybookTemplate.key(List.of(code, cd), body));
        assertThat(PlaybookTemplate.key(List.of(code, cd), body + "!"))
                .isNotEqualTo(PlaybookTemplate.key(List.of(code, cd), body));
        assertThat(PlaybookTemplate.macro(PlaybookTemplate.key(List.of(code), body))).matches("![A-Za-z0-9_-]+");
        assertThat(body).contains("acme/checkout-cd (deploy", "Forbidden Actions", "helm template");
    }

    @Test
    void thePromptSaysWhenADeployRepoCouldNotBeAttached() {
        RepoTarget cd = new RepoTarget("acme/checkout-cd", "release", RepoTarget.Role.DEPLOY, false, null);
        DevinTriageRequest request = new DevinTriageRequest(null, "Pods crash", List.of(), List.of(cd),
                new ClusterTarget(null, "checkout", "app=checkout", null), null, null, false);

        String without = TriagePrompt.build(request, List.of(), List.of(), null);
        String with = TriagePrompt.build(request, List.of(), List.of(new Attachment(RepoArchiveName.of(cd), "u", 1)),
                null);

        assertThat(without).contains("could not package it");
        assertThat(with).contains("attached as repo-acme__checkout-cd@release.zip").contains("pods matching: app=checkout");
        assertThat(TriagePrompt.title(request)).isEqualTo("Triage: Pods crash");
    }
}
