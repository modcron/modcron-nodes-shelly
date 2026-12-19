// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.NodeTypeInfo;
import com.modcron.node.Problem;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What the configuration window and bots see of this plugin's types, and their draft checks. */
class CatalogueTest {

  static List<NodeTypeInfo> load() {
    Engine engine =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(
                ShellyIn.class,
                ShellySwitch.class,
                ShellyCover.class,
                ShellyLight.class,
                ShellyCall.class,
                ShellyDevice.class)
            .build();
    engine.start();
    try {
      return engine.monitor().nodeTypes();
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
  }

  @Test
  void everyTypeIsDescribedAndEveryFieldHasHelp() {
    List<NodeTypeInfo> types = load();
    assertThat(types)
        .extracting(NodeTypeInfo::id)
        .containsExactlyInAnyOrder("shelly-in", "shelly-switch", "shelly-cover", "shelly-light", "shelly-call");
    for (NodeTypeInfo t : types) {
      assertThat(t.category()).as(t.id()).isEqualTo("shelly");
      assertThat(t.description()).as(t.id()).contains("Not yet tried against a real Shelly device");
      var device = t.fields().stream().filter(f -> f.name().equals("device")).findFirst().orElseThrow();
      assertThat(device.kind()).isEqualTo("service");
      assertThat(device.serviceType()).isEqualTo("shelly-device");
      assertThat(device.required()).isTrue();
      for (var f : t.fields()) {
        assertThat(f.label()).as(t.id() + "." + f.name()).isNotBlank();
        assertThat(f.help()).as(t.id() + "." + f.name()).isNotBlank();
        if (f.templates()) {
          assertThat(f.help()).as(t.id() + "." + f.name() + " says {{path}}").contains("{{path}}");
        }
      }
    }
  }

  @Test
  void theChangingNodesSayTheCallIsSentOnceAndWhatSimulatingDoes() {
    for (NodeTypeInfo t : load()) {
      if (t.id().equals("shelly-in")) {
        continue;
      }
      assertThat(t.description()).as(t.id()).contains("may or may not have been carried out").contains("never sent again");
      assertThat(t.description()).as(t.id()).contains("When simulated");
      assertThat(t.simulateSafe()).as(t.id()).isTrue();
    }
  }

  @Test
  void shellyInIsATriggerThatListensForStatusAndEvents() {
    NodeTypeInfo in = load().stream().filter(t -> t.id().equals("shelly-in")).findFirst().orElseThrow();
    assertThat(in.kind()).isEqualTo("trigger");
    var listen = in.fields().stream().filter(f -> f.name().equals("listenFor")).findFirst().orElseThrow();
    assertThat(listen.kind()).isEqualTo("multiselect");
    assertThat(listen.options()).containsExactly("status", "events");
  }

  @Test
  void theDraftCheckSaysWhatIsWrong() {
    var d = (com.modcron.node.DraftView) null;
    List<Problem> p = new ShellySwitch().validate(
        new ShellySwitch.Config("dev", "0", "on for seconds", "", null), d);
    assertThat(p).extracting(Problem::field).contains("seconds");
    p = new ShellyCover().validate(new ShellyCover.Config("dev", "0", "go to position", "", null, null), d);
    assertThat(p).extracting(Problem::field).contains("position");
    p = new ShellyCall().validate(new ShellyCall.Config("dev", "reboot", "{oops", null, null), d);
    assertThat(p).extracting(Problem::field).contains("method", "params");
    p = new ShellyIn().validate(new ShellyIn.Config("dev", List.of("status"), List.of("switch:0", "Bad Thing"), 0), d);
    assertThat(p).extracting(Problem::field).contains("components", "silenceLimitSeconds");
    assertThat(new ShellyIn().validate(new ShellyIn.Config("dev", List.of(), null, null), d))
        .extracting(Problem::field).contains("listenFor");
  }

  @Test
  void theServiceSaysGen2AndNewerAndHoldsThePasswordAsASecret() {
    var s = new ShellyDevice("192.168.1.5", null, "pw", null);
    assertThat(s.getClass().getAnnotation(com.modcron.node.ServiceType.class).description()).contains("Gen1 devices are not supported");
    assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> new ShellyDevice("http://x", null, null, null).settings()))
        .hasMessageContaining("no http://");
    assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> new ShellyDevice("", null, null, null).settings()))
        .hasMessageContaining("no Host");
    assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> new ShellyDevice("x", 70000, null, null).settings()))
        .hasMessageContaining("Port is 1 to 65535");
    assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> new ShellyDevice("x", null, null, 500).settings()))
        .hasMessageContaining("Time limit is 1 to 120");
    // its words never hold the password
    try {
      assertThat(s.settings().toString()).doesNotContain("pw");
    } catch (com.modcron.node.NodeError e) {
      throw new AssertionError(e);
    }
  }

  @Test
  void sizesAreSaidInMbAndKbNeverMibOrKib() {
    for (NodeTypeInfo t : load()) {
      org.assertj.core.api.Assertions.assertThat(String.valueOf(t.description()))
          .as(t.id())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(t.id(), t.fields());
    }
  }

  private static void unitsOf(String where, java.util.List<com.modcron.engine.FieldInfo> fields) {
    if (fields == null) {
      return;
    }
    for (var f : fields) {
      org.assertj.core.api.Assertions.assertThat(f.label() + " / " + f.help())
          .as(where + "." + f.name())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(where + "." + f.name(), f.fields());
    }
  }
}
