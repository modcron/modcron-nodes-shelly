// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The device's digest sign-in (SHA-256), checked by the stand-in with code of its own. */
class SignInTest {
  static final String SECRET = "s3cret-pass-9";
  StandInShelly shelly;

  @BeforeEach
  void device() throws Exception {
    shelly = new StandInShelly();
    shelly.password = SECRET;
  }

  @AfterEach
  void close() {
    shelly.close();
  }

  @Test
  void signsInWithTheServicesPasswordAndReusesTheNonce() {
    try (NodeHarness h = Dev.node(ShellySwitch.class, shelly, SECRET, Map.of("operation", "toggle")).start()) {
      for (int i = 0; i < 3; i++) {
        h.send("{}");
        Message out = h.next("out");
        assertThat(out.payload().path("shelly").path("result").has("was_on")).isTrue();
      }
      assertThat(shelly.asked("Switch.Toggle")).hasSize(3);
      assertThat(shelly.wrongSignIns).as("one challenge, then the nonce is reused with a growing count").isEqualTo(1);
    }
  }

  @Test
  void aWrongPasswordIsSaidInWordsAndNeverQuoted() {
    try (NodeHarness h = Dev.node(ShellySwitch.class, shelly, "not-the-password", Map.of("operation", "on")).start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("refused the password").contains("always admin").doesNotContain("not-the-password");
      assertThat(shelly.asked()).isEmpty();
      assertThat(h.log().toString()).doesNotContain("not-the-password");
    }
  }

  @Test
  void aDeviceWithAPasswordAndNoneGivenSaysSo() {
    try (NodeHarness h = Dev.node(ShellySwitch.class, shelly, null, Map.of("operation", "on")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("has a password set").contains("Password");
      assertThat(shelly.asked()).isEmpty();
    }
  }

  @Test
  void aPasswordSetOnTheDeviceAfterTheNodeStartedIsMet() {
    shelly.password = null;
    try (NodeHarness h = Dev.node(ShellySwitch.class, shelly, SECRET, Map.of("operation", "toggle")).start()) {
      h.send("{}");
      h.next("out"); // no password then: the service's is not used
      shelly.password = SECRET; // set on the device meanwhile
      h.send("{}");
      h.next("out"); // refused with 401 (nothing done), signed in afresh, sent once more
      assertThat(shelly.asked("Switch.Toggle")).hasSize(2);
    }
  }

  @Test
  void aPasswordChangedOnTheDeviceMeansANewSignInOnTheNextCall() {
    try (NodeHarness h = Dev.node(ShellySwitch.class, shelly, SECRET, Map.of("operation", "toggle")).start()) {
      h.send("{}");
      h.next("out");
      shelly.password = "another";
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("refused the password");
      assertThat(shelly.asked("Switch.Toggle")).hasSize(1);
    }
  }

  @Test
  void theDevicesErrorForAMissingIdIsStillNamedWhenSignedIn() {
    try (NodeHarness h = Dev.node(ShellySwitch.class, shelly, SECRET, Map.of("operation", "on", "id", "9")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("has no switch 9").contains("It has switch:0, switch:1.");
    }
  }
}
