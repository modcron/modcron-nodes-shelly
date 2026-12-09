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

class CoverLightCallTest {
  StandInShelly shelly;

  @BeforeEach
  void device() throws Exception {
    shelly = new StandInShelly();
  }

  @AfterEach
  void close() {
    shelly.close();
  }

  JsonNode run(Class<?> type, Map<String, ?> config, String payload) {
    try (NodeHarness h = Dev.node(type, shelly, config).start()) {
      h.send(payload);
      return h.next("out").payload().path("shelly");
    }
  }

  // ------------------------------------------------------------------ cover

  @Test
  void coverOpensClosesStopsAndGoesToAPosition() {
    run(ShellyCover.class, Map.of("operation", "open"), "{}");
    run(ShellyCover.class, Map.of("operation", "close", "seconds", "2.5"), "{}");
    run(ShellyCover.class, Map.of("operation", "stop"), "{}");
    JsonNode r = run(ShellyCover.class, Map.of("operation", "go to position", "position", "{{payload.p}}"), "{\"p\": 40}");
    assertThat(shelly.asked("Cover.Open").getFirst().params().toString()).isEqualTo("{\"id\":0}");
    assertThat(shelly.asked("Cover.Close").getFirst().params().path("duration").asDouble()).isEqualTo(2.5);
    assertThat(shelly.asked("Cover.Stop")).hasSize(1);
    assertThat(shelly.asked("Cover.GoToPosition").getFirst().params().path("pos").asInt()).isEqualTo(40);
    assertThat(r.path("component").asString()).isEqualTo("cover:0");
    assertThat(r.path("result").isNull()).isTrue();
  }

  @Test
  void aPositionOutOfRangeIsRefusedInWords() {
    try (NodeHarness h = Dev.node(ShellyCover.class, shelly, Map.of("operation", "go to position", "position", "{{payload.p}}")).start()) {
      h.send("{\"p\": 140}");
      assertThat(h.nextError().error().what()).contains("The position must be 0 to 100, not 140");
      assertThat(shelly.asked()).isEmpty();
    }
  }

  // ------------------------------------------------------------------ light

  @Test
  void lightOnOffToggleAndBrightness() {
    run(ShellyLight.class, Map.of("operation", "on", "brightness", "30", "fadeSeconds", "2"), "{}");
    run(ShellyLight.class, Map.of("operation", "off"), "{}");
    run(ShellyLight.class, Map.of("operation", "set brightness", "brightness", "{{payload.b}}"), "{\"b\": 75}");
    run(ShellyLight.class, Map.of("operation", "toggle"), "{}");
    var sets = shelly.asked("Light.Set");
    assertThat(sets.get(0).params().toString()).isEqualTo("{\"id\":0,\"on\":true,\"brightness\":30,\"transition_duration\":2.0}");
    assertThat(sets.get(1).params().toString()).isEqualTo("{\"id\":0,\"on\":false}");
    assertThat(sets.get(2).params().toString()).isEqualTo("{\"id\":0,\"brightness\":75}");
    assertThat(shelly.asked("Light.Toggle")).hasSize(1);
  }

  @Test
  void aBrightnessOutOfRangeIsRefused() {
    try (NodeHarness h = Dev.node(ShellyLight.class, shelly, Map.of("operation", "set brightness", "brightness", "{{payload.b}}")).start()) {
      h.send("{\"b\": 101}");
      assertThat(h.nextError().error().what()).contains("brightness must be 0 to 100");
    }
  }

  // ------------------------------------------------------------------ call

  @Test
  void callSendsAnyMethodWithParameters() {
    JsonNode r = run(ShellyCall.class, Map.of("method", "Switch.GetStatus", "params", "{\"id\": 1}"), "{}");
    assertThat(r.path("result").path("output").asBoolean()).isTrue();
    assertThat(r.path("component").asString()).isEqualTo("switch:1");
  }

  @Test
  void callTakesItsParametersFromTheMessage() {
    run(ShellyCall.class, Map.of("method", "Switch.Set", "paramsFrom", "payload.p"), "{\"p\": {\"id\": 1, \"on\": false}}");
    assertThat(shelly.asked("Switch.Set").getFirst().params().toString()).isEqualTo("{\"id\":1,\"on\":false}");
    assertThat(shelly.switchOn(1)).isFalse();
  }

  @Test
  void callSaysWhatIsWrongWithItsInput() {
    try (NodeHarness h = Dev.node(ShellyCall.class, shelly, Map.of("method", "{{payload.m}}", "params", "{{payload.p}}")).start()) {
      h.send("{\"m\": \"reboot\", \"p\": \"\"}");
      assertThat(h.nextError().error().what()).contains("'reboot' is not a method name").contains("Component.Method");
      h.send("{\"m\": \"Switch.GetStatus\", \"p\": \"{id: oops\"}");
      assertThat(h.nextError().error().what()).contains("not a JSON object once filled in");
      h.send("{\"m\": \"Switch.GetStatus\", \"p\": \"[1]\"}");
      assertThat(h.nextError().error().what()).contains("must be a JSON object");
    }
  }

  @Test
  void aMethodTheDeviceDoesNotHaveIsSaidInWords() {
    for (boolean http400 : new boolean[] {false, true}) {
      shelly.errorsAsHttp400 = http400;
      try (NodeHarness h = Dev.node(ShellyCall.class, shelly, Map.of("method", "Foo.Bar")).start()) {
        h.send("{}");
        assertThat(h.nextError().error().what()).contains("has no method Foo.Bar").contains("Shelly.ListMethods");
      }
    }
  }

  @Test
  void simulatedItReadsButDoesNotChange() {
    try (NodeHarness h = Dev.node(ShellyCall.class, shelly, Map.of("method", "{{payload.m}}", "paramsFrom", "payload.p")).simulating(true).start()) {
      h.send("{\"m\": \"Switch.GetStatus\", \"p\": {\"id\": 0}}");
      JsonNode read = h.next("out").payload().path("shelly");
      assertThat(read.path("result").path("id").asInt()).isEqualTo(0);
      assertThat(read.has("simulated")).isFalse();
      h.send("{\"m\": \"Switch.Set\", \"p\": {\"id\": 0, \"on\": true}}");
      JsonNode change = h.next("out").payload().path("shelly");
      assertThat(change.path("simulated").asBoolean()).isTrue();
      assertThat(shelly.asked("Switch.Set")).isEmpty();
      assertThat(shelly.switchOn(0)).isFalse();
      h.send("{\"m\": \"Shelly.Reboot\", \"p\": {}}");
      assertThat(h.next("out").payload().path("shelly").path("simulated").asBoolean()).isTrue();
      assertThat(shelly.asked("Shelly.Reboot")).isEmpty();
    }
  }

  @Test
  void aReplyOverTheCapIsRefusedInWordsAndAChangingOneSaysItMayHaveBeenCarriedOut() {
    try (NodeHarness h = Dev.node(ShellyCall.class, shelly, Map.of("method", "{{payload.m}}", "params", "{\"bytes\": 2000000}")).start()) {
      h.send("{\"m\": \"Big.GetStuff\"}");
      String read = h.nextError().error().what();
      assertThat(read).contains("larger than");
      h.send("{\"m\": \"Big.MakeStuff\"}");
      String change = h.nextError().error().what();
      assertThat(change).contains("larger than").contains("may have been carried out").contains("check before sending it again");
      assertThat(shelly.asked("Big.MakeStuff")).hasSize(1);
    }
  }

  @Test
  void aReadWhoseAnswerIsLostSaysItCanBeSentAgain() {
    shelly.mode = StandInShelly.Mode.SILENT;
    try (NodeHarness h = Dev.node(ShellyCall.class, shelly, Map.of("method", "Shelly.GetStatus")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("No answer from").contains("only reads, so it can be sent again");
    }
  }
}
