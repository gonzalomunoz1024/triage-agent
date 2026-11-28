package com.triage.agent.bridge.adapters.outbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.GeneralSecurityException;
import java.util.Base64;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SealedChannelTest {

    private static final byte[] KEY = new byte[32];
    static {
        for (int i = 0; i < KEY.length; i++) {
            KEY[i] = (byte) (i * 7 + 1);
        }
    }

    private SealedChannel app;
    private SealedChannel bridge;

    @BeforeEach
    void setUp() {
        app = SealedChannel.forApp(KEY);
        bridge = SealedChannel.forBridge(KEY);
    }

    @Test
    void carriesMessagesBothWaysInOrder() throws Exception {
        assertThat(bridge.open(app.seal("{\"type\":\"prompt\"}"))).isEqualTo("{\"type\":\"prompt\"}");
        assertThat(bridge.open(app.seal("ünïcödé ✓"))).isEqualTo("ünïcödé ✓");
        assertThat(app.open(bridge.seal("hello"))).isEqualTo("hello");
        assertThat(app.open(bridge.seal(""))).isEmpty();
    }

    @Test
    void theSameTextNeverLooksTheSameTwice() {
        String first = app.seal("invoke");
        String second = app.seal("invoke");

        assertThat(first).isNotEqualTo(second).doesNotContain("invoke");
    }

    @Test
    void refusesAFrameThatIsReplayedOrOutOfOrder() throws Exception {
        String first = app.seal("one");
        String second = app.seal("two");

        assertThatThrownBy(() -> bridge.open(second)).isInstanceOf(GeneralSecurityException.class);
        assertThat(bridge.open(first)).isEqualTo("one");
        assertThatThrownBy(() -> bridge.open(first)).as("replay").isInstanceOf(GeneralSecurityException.class);
        assertThat(bridge.open(second)).as("a refused frame does not use up a turn").isEqualTo("two");
    }

    @Test
    void refusesAFrameSentBackTheWayItCame() {
        String fromBridge = bridge.seal("tool_call");

        assertThatThrownBy(() -> bridge.open(fromBridge)).isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    void refusesAnAlteredFrame() {
        byte[] bytes = Base64.getDecoder().decode(app.seal("{\"command\":\"ls\"}"));
        bytes[bytes.length - 20] ^= 1;
        String altered = Base64.getEncoder().encodeToString(bytes);

        assertThatThrownBy(() -> bridge.open(altered)).isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> bridge.open("not base64 !!")).isInstanceOf(GeneralSecurityException.class);
        assertThatThrownBy(() -> bridge.open("")).isInstanceOf(GeneralSecurityException.class);
    }

    @Test
    void refusesAFrameSealedWithAnotherKey() {
        byte[] other = KEY.clone();
        other[0] ^= 1;
        String foreign = SealedChannel.forApp(other).seal("invoke_tool");

        assertThatThrownBy(() -> bridge.open(foreign)).isInstanceOf(GeneralSecurityException.class);
    }
}
