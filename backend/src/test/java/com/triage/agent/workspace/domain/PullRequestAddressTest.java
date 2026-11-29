package com.triage.agent.workspace.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.triage.agent.workspace.domain.PullRequestPlan.HostKind;

class PullRequestAddressTest {

    // ── the repository's page ────────────────────────────────────────────────

    @Test
    void readsThePageFromAnHttpsOrigin() {
        assertThat(PullRequestAddress.web("https://github.com/acme/checkout.git")).isEqualTo("https://github.com/acme/checkout");
        assertThat(PullRequestAddress.web("https://github.com/acme/checkout")).isEqualTo("https://github.com/acme/checkout");
        assertThat(PullRequestAddress.web("https://GitHub.Example.com/acme/checkout.git/"))
                .isEqualTo("https://github.example.com/acme/checkout");
        assertThat(PullRequestAddress.host("https://github.example.com/acme/checkout.git")).isEqualTo("github.example.com");
    }

    @Test
    void keepsThePortOfAnHttpsOriginAndDropsThePortOfAnSshOne() {
        // pages are served where https is; the port in an ssh address is only where ssh listens
        assertThat(PullRequestAddress.web("https://git.example.com:8443/acme/checkout.git"))
                .isEqualTo("https://git.example.com:8443/acme/checkout");
        assertThat(PullRequestAddress.web("ssh://git@git.example.com:7999/acme/checkout.git"))
                .isEqualTo("https://git.example.com/acme/checkout");
        assertThat(PullRequestAddress.host("ssh://git@git.example.com:7999/acme/checkout.git")).isEqualTo("git.example.com");
    }

    @Test
    void readsThePageFromTheShortSshForm() {
        assertThat(PullRequestAddress.web("git@github.example.com:acme/checkout.git"))
                .isEqualTo("https://github.example.com/acme/checkout");
        assertThat(PullRequestAddress.web("ssh://git@github.example.com/acme/checkout.git"))
                .isEqualTo("https://github.example.com/acme/checkout");
        // a group inside a group, as GitLab has them
        assertThat(PullRequestAddress.web("git@gitlab.example.com:shop/backend/checkout.git"))
                .isEqualTo("https://gitlab.example.com/shop/backend/checkout");
    }

    @Test
    void neverCarriesAUserNameOrPasswordOver() {
        assertThat(PullRequestAddress.web("https://dana:s3cret@github.example.com/acme/checkout.git"))
                .isEqualTo("https://github.example.com/acme/checkout");
        assertThat(PullRequestAddress.web("https://x-token@github.example.com/acme/checkout.git"))
                .isEqualTo("https://github.example.com/acme/checkout");
        assertThat(PullRequestAddress.host("https://dana:s3cret@github.example.com/acme/checkout.git"))
                .isEqualTo("github.example.com");
    }

    @Test
    void aFolderOnThisMachineHasNoPage() {
        assertThat(PullRequestAddress.web("file:///tmp/remotes/acme/checkout")).isNull();
        assertThat(PullRequestAddress.web("/tmp/remotes/acme/checkout")).isNull();
        assertThat(PullRequestAddress.host("file:///tmp/remotes/acme/checkout")).isNull();
        assertThat(PullRequestAddress.web(null)).isNull();
        assertThat(PullRequestAddress.web("")).isNull();
        assertThat(PullRequestAddress.web("not a url")).isNull();
    }

    // ── which kind of server ─────────────────────────────────────────────────

    @Test
    void tellsGitHubFromWhatItPrintsAfterAPushWhateverItsName() {
        String printed = """
                remote:\s
                remote: Create a pull request for 'triage/fix-pricing-url' on GitHub by visiting:       \s
                remote:      https://code.example.com/acme/checkout/pull/new/triage/fix-pricing-url       \s
                remote:\s
                To https://code.example.com/acme/checkout.git
                 * [new branch]      triage/fix-pricing-url -> triage/fix-pricing-url
                """;
        assertThat(PullRequestAddress.kindPrinted(printed)).isEqualTo(HostKind.GITHUB);
    }

    @Test
    void tellsGitLabAndBitbucketFromWhatTheyPrint() {
        assertThat(PullRequestAddress.kindPrinted("""
                remote:
                remote: To create a merge request for triage/fix, visit:
                remote:   https://code.example.com/shop/checkout/-/merge_requests/new?merge_request%5Bsource_branch%5D=triage%2Ffix
                remote:
                """)).isEqualTo(HostKind.GITLAB);
        assertThat(PullRequestAddress.kindPrinted("""
                remote:
                remote: Create pull request for triage/fix:
                remote:   https://code.example.org/acme/checkout/pull-requests/new?source=triage/fix&t=1
                remote:
                """)).isEqualTo(HostKind.BITBUCKET);
    }

    @Test
    void aServerThatSaysNothingIsNotGuessedAtFromThePush() {
        assertThat(PullRequestAddress.kindPrinted("To file:///tmp/x\n * [new branch]      a -> a\n")).isEqualTo(HostKind.UNKNOWN);
        assertThat(PullRequestAddress.kindPrinted("")).isEqualTo(HostKind.UNKNOWN);
        assertThat(PullRequestAddress.kindPrinted(null)).isEqualTo(HostKind.UNKNOWN);
        // only what the server said counts, not a commit subject that happens to hold the words
        assertThat(PullRequestAddress.kindPrinted("To https://x/y.git\n   1a2b3c4..5d6e7f8  docs/pull/new/ -> docs/pull/new/\n"))
                .isEqualTo(HostKind.UNKNOWN);
    }

    @Test
    void guessesByNameOnlyWhenTheServerNeverSaid() {
        assertThat(PullRequestAddress.kindByName("gitlab.example.com")).isEqualTo(HostKind.GITLAB);
        assertThat(PullRequestAddress.kindByName("bitbucket.org")).isEqualTo(HostKind.BITBUCKET);
        assertThat(PullRequestAddress.kindByName("github.com")).isEqualTo(HostKind.GITHUB);
        assertThat(PullRequestAddress.kindByName("code.example.com")).isEqualTo(HostKind.GITHUB);
        assertThat(PullRequestAddress.kindByName(null)).isEqualTo(HostKind.UNKNOWN);
    }

    // ── the address ──────────────────────────────────────────────────────────

    @Test
    void makesGitHubsComparePageFilledIn() {
        String url = PullRequestAddress.create(HostKind.GITHUB, "https://github.example.com/acme/checkout", "feature/dev",
                "triage/fix-pricing-url", "Point checkout at port 8081", "Pricing moved.\n\nSee the config & the README.");

        assertThat(url).isEqualTo("https://github.example.com/acme/checkout/compare/feature/dev...triage/fix-pricing-url"
                + "?expand=1&title=Point%20checkout%20at%20port%208081"
                + "&body=Pricing%20moved.%0A%0ASee%20the%20config%20%26%20the%20README.");
    }

    @Test
    void makesGitLabsNewMergeRequestPageFilledIn() {
        String url = PullRequestAddress.create(HostKind.GITLAB, "https://gitlab.example.com/shop/backend/checkout", "main",
                "triage/fix", "Fix it", "Why");

        assertThat(url).isEqualTo("https://gitlab.example.com/shop/backend/checkout/-/merge_requests/new"
                + "?merge_request%5Bsource_branch%5D=triage%2Ffix&merge_request%5Btarget_branch%5D=main"
                + "&merge_request%5Btitle%5D=Fix%20it&merge_request%5Bdescription%5D=Why");
    }

    @Test
    void makesBitbucketsPageWithTheTwoBranches() {
        String url = PullRequestAddress.create(HostKind.BITBUCKET, "https://bitbucket.org/acme/checkout", "main", "triage/fix",
                "Fix it", "Why");

        assertThat(url).isEqualTo("https://bitbucket.org/acme/checkout/pull-requests/new?source=triage%2Ffix&dest=main");
    }

    @Test
    void leavesOutATitleOrDescriptionThatIsNotThere() {
        assertThat(PullRequestAddress.create(HostKind.GITHUB, "https://github.com/acme/checkout", "main", "triage/fix", null, null))
                .isEqualTo("https://github.com/acme/checkout/compare/main...triage/fix?expand=1");
        assertThat(PullRequestAddress.create(HostKind.GITHUB, "https://github.com/acme/checkout", "main", "triage/fix", "T", " "))
                .isEqualTo("https://github.com/acme/checkout/compare/main...triage/fix?expand=1&title=T");
    }

    @Test
    void encodesWhatCouldBreakAnAddress() {
        String url = PullRequestAddress.create(HostKind.GITHUB, "https://github.com/acme/checkout", "release/1.4+hotfix",
                "triage/fix@2", "50% off? #1 & more = \"déjà vu\"", "a+b\tc");

        assertThat(url).isEqualTo("https://github.com/acme/checkout/compare/release/1.4%2Bhotfix...triage/fix%402?expand=1"
                + "&title=50%25%20off%3F%20%231%20%26%20more%20%3D%20%22d%C3%A9j%C3%A0%20vu%22&body=a%2Bb%09c");
        assertThat(url).doesNotContain(" ").doesNotContain("\"").doesNotContain("#");
    }

    @Test
    void leavesTheDescriptionOutWhenTheAddressWouldBeTooLong() {
        String longText = "word ".repeat(2_000);

        String url = PullRequestAddress.create(HostKind.GITHUB, "https://github.com/acme/checkout", "main", "triage/fix",
                "Fix it", longText);

        assertThat(url).isEqualTo("https://github.com/acme/checkout/compare/main...triage/fix?expand=1&title=Fix%20it");
        // one that still fits is kept whole
        String fits = PullRequestAddress.create(HostKind.GITHUB, "https://github.com/acme/checkout", "main", "triage/fix",
                "Fix it", "word ".repeat(500));
        assertThat(fits).contains("&body=word%20word").hasSizeLessThanOrEqualTo(PullRequestAddress.MAX_CHARS);
        // and a title too long by itself goes as well
        assertThat(PullRequestAddress.create(HostKind.GITLAB, "https://gitlab.com/a/b", "main", "x", longText, longText))
                .isEqualTo("https://gitlab.com/a/b/-/merge_requests/new?merge_request%5Bsource_branch%5D=x"
                        + "&merge_request%5Btarget_branch%5D=main");
    }

    @Test
    void makesNoAddressWithoutAServerOrABranch() {
        assertThat(PullRequestAddress.create(HostKind.UNKNOWN, "https://x.example.com/a/b", "main", "x", "t", "d")).isNull();
        assertThat(PullRequestAddress.create(HostKind.GITHUB, null, "main", "x", "t", "d")).isNull();
        assertThat(PullRequestAddress.create(HostKind.GITHUB, "https://github.com/a/b", null, "x", "t", "d")).isNull();
        assertThat(PullRequestAddress.create(HostKind.GITHUB, "https://github.com/a/b", "main", " ", "t", "d")).isNull();
        assertThat(PullRequestAddress.create(null, "https://github.com/a/b", "main", "x", "t", "d")).isNull();
    }

    @Test
    void namesItsKindsInSmallLetters() {
        assertThat(HostKind.GITHUB.word()).isEqualTo("github");
        assertThat(HostKind.of("GitLab")).isEqualTo(HostKind.GITLAB);
        assertThat(HostKind.of("bitbucket ")).isEqualTo(HostKind.BITBUCKET);
        assertThat(HostKind.of("unknown")).isNull();
        assertThat(HostKind.of("sourcehut")).isNull();
        assertThat(HostKind.of(null)).isNull();
    }
}
