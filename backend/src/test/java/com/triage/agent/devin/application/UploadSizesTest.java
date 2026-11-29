package com.triage.agent.devin.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class UploadSizesTest {

    private static final long FLOOR = DevinTriageUseCase.SMALLEST_PICTURE_BYTES;

    private final UploadSizes sizes = new UploadSizes();

    @Test
    void eachCopyAimsAClearStepUnderTheSizeJustRefusedDownToTheFloor() {
        assertThat(FLOOR).isEqualTo(64 * 1024);

        // the 561 KB screenshot this was written for, on a connection that takes nothing
        List<Long> tried = new ArrayList<>();
        long refused = 561 * 1024;
        while (true) {
            sizes.refused(refused);
            long next = sizes.next(refused, FLOOR);
            if (next == 0) {
                break;
            }
            assertThat(next).isLessThan(refused);
            tried.add(next);
            // a copy as large as it may be
            refused = next;
        }

        assertThat(tried).containsExactly(344_678L, 206_806L, 124_083L, 74_449L, FLOOR);
    }

    @Test
    void theCopyThatGetsThroughIsMoreThanHalfOfWhatTheConnectionTakes() {
        // a 2.2 MB screenshot and a connection that takes 300 KB: the old fixed sizes fell to 64 KB here
        long limit = 300 * 1024;
        long refused = 2_234_110;
        long sent;
        int uploads = 1;
        while (true) {
            sizes.refused(refused);
            long next = sizes.next(refused, FLOOR);
            uploads++;
            if (next <= limit) {
                sent = next;
                sizes.took(next);
                break;
            }
            refused = next;
        }

        assertThat(sent).isGreaterThan((long) (limit * UploadSizes.STEP)).isLessThanOrEqualTo(limit);
        assertThat(uploads).isEqualTo(5);

        // the next picture is refused as it is, and then goes at the size that is known to pass
        sizes.refused(2_000_000);
        assertThat(sizes.next(2_000_000, FLOOR)).isEqualTo(sent);
    }

    @Test
    void aSmallUploadThatWentThroughDoesNotHoldTheNextCopyDown() {
        // a 10 KB text file says little about where the limit is
        sizes.took(10_000);
        sizes.refused(561 * 1024);

        assertThat(sizes.next(561 * 1024, FLOOR)).isEqualTo(344_678L);
    }

    @Test
    void nothingSmallerThanTheFloorIsTried() {
        sizes.refused(100 * 1024);
        assertThat(sizes.next(100 * 1024, FLOOR)).isEqualTo(FLOOR);
        // a picture already that small is not made smaller
        assertThat(sizes.next(FLOOR, FLOOR)).isZero();
        assertThat(sizes.next(10_000, FLOOR)).isZero();
    }

    @Test
    void aLimitThatWasRaisedOrLoweredSinceIsNoticed() {
        sizes.refused(500_000);
        sizes.took(200_000);
        assertThat(sizes.next(900_000, FLOOR)).isEqualTo(300_000L);

        // raised: a larger upload went through, so the old refusal no longer counts
        sizes.took(800_000);
        assertThat(sizes.next(2_000_000, FLOOR)).isEqualTo(1_200_000L);
        sizes.refused(2_000_000);
        assertThat(sizes.next(2_000_000, FLOOR)).isEqualTo(1_200_000L);

        // lowered: something smaller than what once went through is refused
        sizes.refused(400_000);
        assertThat(sizes.next(400_000, FLOOR)).isEqualTo(240_000L);
    }
}
