package com.triage.agent.devin.application;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.triage.agent.devin.domain.DevinApiException;

class MessageSizesTest {

    private static final String DEVIN_SAYS = "Message is too long. Must be less than 30000 characters.";

    @Test
    void knowsARefusalForLengthFromAnyOther() {
        assertThat(MessageSizes.tooLong(new DevinApiException(400, DEVIN_SAYS))).isTrue();
        assertThat(MessageSizes.tooLong(new DevinApiException(422, "message: ensure this value has at most 30000 "
                + "characters"))).isTrue();
        // a gateway that stops a large request says so with its own status
        assertThat(MessageSizes.tooLong(new DevinApiException(413, "Request size limit exceeded"))).isTrue();
        assertThat(MessageSizes.tooLong(new DevinApiException(400, "Session is not accepting messages"))).isFalse();
        assertThat(MessageSizes.tooLong(new DevinApiException(404, "no such session, too long ago"))).isFalse();
        assertThat(MessageSizes.tooLong(new DevinApiException(503, "upstream took too long"))).isFalse();
        assertThat(MessageSizes.tooLong(new IllegalStateException("too long"))).isFalse();
    }

    @Test
    void readsTheLimitDevinNames() {
        assertThat(MessageSizes.stated(DEVIN_SAYS)).isEqualTo(30_000);
        assertThat(MessageSizes.stated("at most 30,000 characters")).isEqualTo(30_000);
        assertThat(MessageSizes.stated("Message is too long")).isZero();
        assertThat(MessageSizes.stated(null)).isZero();
    }

    @Test
    void goesUnderTheLimitDevinNamesAndStaysThere() {
        MessageSizes sizes = new MessageSizes(50_000);
        assertThat(sizes.limit()).isEqualTo(50_000);

        assertThat(sizes.refused(48_000, DEVIN_SAYS)).isTrue();

        assertThat(sizes.limit()).isEqualTo(27_000);
        // what was learned is not forgotten when a later answer names a larger number
        sizes.refused(27_000, "Must be less than 90000 characters.");
        assertThat(sizes.limit()).isLessThan(27_000);
    }

    @Test
    void takesAClearStepDownWhenDevinNamesNoNumberOrOneThatDidNotHelp() {
        MessageSizes sizes = new MessageSizes(25_000);

        assertThat(sizes.refused(24_000, "Message is too long.")).isTrue();
        assertThat(sizes.limit()).isEqualTo(14_400);

        // the message was already under the number named: Devin counts another way than the app
        assertThat(sizes.refused(14_000, DEVIN_SAYS)).isTrue();
        assertThat(sizes.limit()).isEqualTo(8_400);
    }

    @Test
    void stopsAtAFloor() {
        MessageSizes sizes = new MessageSizes(25_000);

        assertThat(sizes.refused(2_500, "too long")).isTrue();
        assertThat(sizes.limit()).isEqualTo(MessageSizes.FLOOR);
        // nothing shorter is left to try: the refusal is not about the length
        assertThat(sizes.refused(1_800, "too long")).isFalse();
        assertThat(sizes.limit()).isEqualTo(MessageSizes.FLOOR);
    }
}
