// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class SwitchTest {
  StandInShelly shelly;

  @BeforeEach
  void device() throws Exception {
    shelly = new StandInShelly();
  }

  @AfterEach
  void close() {
    shelly.close();
  }

  NodeHarness.Builder sw(Map<String, ?> config) {
    return Dev.node(ShellySwitch.class, shelly, config);
  }

  @Test
  void turnsASwitchOnAndWritesWhatTheDeviceSaid() {
    try (NodeHarness h = sw(Map.of("operation", "on", "id", "0")).start()) {
      h.send("{}");
      Message out = h.next("out");
      assertThat(shelly.switchOn(0)).isTrue();
      JsonNode r = out.payload().path("shelly");
      assertThat(r.path("device").asString()).isEqualTo(shelly.id);
      assertThat(r.path("component").asString()).isEqualTo("switch:0");
      assertThat(r.path("method").asString()).isEqualTo("Switch.Set");
      assertThat(r.path("params").path("on").asBoolean()).isTrue();
      assertThat(r.path("result").path("was_on").asBoolean()).isFalse();
      assertThat(shelly.asked("Switch.Set")).hasSize(1);
    }
  }

  @Test
  void turnsOffAndToggles() {
    try (NodeHarness h = sw(Map.of("operation", "off", "id", "1")).start()) {
      h.send("{}");
      h.next("out");
      assertThat(shelly.switchOn(1)).isFalse();
    }
    try (NodeHarness h = sw(Map.of("operation", "toggle", "id", "1")).start()) {
      h.send("{}");
      Message out = h.next("out");
      assertThat(shelly.switchOn(1)).isTrue();
      assertThat(out.payload().path("shelly").path("method").asString()).isEqualTo("Switch.Toggle");
    }
  }

  @Test
  void onForSecondsUsesTheDevicesOwnTimer() {
    try (NodeHarness h = sw(Map.of("operation", "on for seconds", "seconds", "{{payload.s}}")).start()) {
      h.send("{\"s\": 90}");
      h.next("out");
      JsonNode p = shelly.asked("Switch.Set").getFirst().params();
      assertThat(p.path("on").asBoolean()).isTrue();
      assertThat(p.path("toggle_after").asDouble()).isEqualTo(90.0);
    }
  }

  @Test
  void theSwitchIdMayComeFromTheMessage() {
    try (NodeHarness h = sw(Map.of("operation", "on", "id", "{{payload.n}}")).start()) {
      h.send("{\"n\": 1}");
      assertThat(h.next("out").payload().path("shelly").path("component").asString()).isEqualTo("switch:1");
    }
  }

  @Test
  void anIdTheDeviceDoesNotHaveNamesTheOnesItHas() {
    for (boolean http400 : new boolean[] {false, true}) {
      shelly.errorsAsHttp400 = http400;
      try (NodeHarness h = sw(Map.of("operation", "on", "id", "5")).start()) {
        h.send("{}");
        String what = h.nextError().error().what();
        assertThat(what).contains("has no switch 5").contains("It has switch:0, switch:1.");
      }
    }
  }

  @Test
  void aCoverIdNamesWhatTheDeviceHasWhenItHasNoSuchKind() {
    try (NodeHarness h = Dev.node(ShellyCover.class, shelly, Map.of("operation", "open", "id", "3")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("has no cover 3").contains("It has cover:0.");
    }
  }

  @Test
  void notANumberIsSaidInWords() {
    try (NodeHarness h = sw(Map.of("operation", "on", "id", "{{payload.n}}")).start()) {
      h.send("{\"n\": \"two\"}");
      assertThat(h.nextError().error().what()).contains("The switch id must be a whole number, not 'two'");
    }
    try (NodeHarness h = sw(Map.of("operation", "on for seconds", "seconds", "{{payload.s}}")).start()) {
      h.send("{\"s\": 0}");
      assertThat(h.nextError().error().what()).contains("seconds must be");
    }
  }

  @Test
  void simulatedItSaysWhatItWouldSendAndSendsNothing() {
    try (NodeHarness h = sw(Map.of("operation", "toggle")).simulating(true).start()) {
      h.send("{}");
      JsonNode r = h.next("out").payload().path("shelly");
      assertThat(r.path("simulated").asBoolean()).isTrue();
      assertThat(r.path("wouldDo").asString()).contains("Would send Switch.Toggle").contains("Nothing was sent");
      assertThat(shelly.asked()).isEmpty();
    }
  }

  @Test
  void aLostAnswerMayHaveBeenCarriedOutAndIsNeverSentAgain() {
    for (StandInShelly.Mode mode : new StandInShelly.Mode[] {StandInShelly.Mode.SILENT, StandInShelly.Mode.DROP}) {
      shelly.mode = mode;
      var before = shelly.asked("Switch.Set").size();
      try (NodeHarness h = Dev.node(ShellySwitch.class, shelly, Map.of("operation", "on")).start()) {
        h.send("{}");
        String what = h.nextError().error().what();
        assertThat(what).contains("may or may not have been carried out");
        assertThat(what).doesNotContain("try again");
        h.expectNothing(java.time.Duration.ofMillis(300));
      }
      assertThat(shelly.asked("Switch.Set").size() - before).as(mode.toString()).isEqualTo(1);
    }
  }

  @Test
  void anAnswerThatIsNotAShellysSaysTheCallMayHaveBeenCarriedOut() {
    shelly.mode = StandInShelly.Mode.NOT_JSON;
    try (NodeHarness h = sw(Map.of("operation", "on")).start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("may have been carried out").contains("check before sending it again");
      assertThat(shelly.asked("Switch.Set")).hasSize(1);
    }
  }

  @Test
  void aDeviceThatIsNotThereIsSaidInWords() throws Exception {
    int port;
    try (var s = new java.net.ServerSocket(0)) {
      port = s.getLocalPort();
    }
    try (NodeHarness h =
        NodeHarness.of(ShellySwitch.class)
            .config(Map.of("device", "dev", "operation", "on"))
            .service("dev", new ShellyDevice("127.0.0.1", port, null, 2))
            .start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("Shelly device 127.0.0.1 could not be reached").contains("Host and Port");
    }
  }

  @Test
  void aGen1DeviceIsRefusedInWords() {
    shelly.gen1 = true;
    try (NodeHarness h = sw(Map.of("operation", "on")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what())
          .contains("answers as a Gen1 device (SHSW-1)")
          .contains("Gen1 is not supported");
      assertThat(shelly.asked()).isEmpty();
    }
  }

  @Test
  void somethingThatIsNotAShellyIsSaidInWords() {
    shelly.notAShelly = true;
    try (NodeHarness h = sw(Map.of("operation", "on")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("does not answer like a Shelly device");
    }
  }
}
