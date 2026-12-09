// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class ShellyInTest {
  StandInShelly shelly;

  @BeforeEach
  void device() throws Exception {
    shelly = new StandInShelly();
  }

  @AfterEach
  void close() {
    shelly.close();
  }

  NodeHarness.Builder in(String password, Map<String, ?> config) {
    return Dev.node(ShellyIn.class, shelly, password, config);
  }

  void waitFor(java.util.function.BooleanSupplier done, String what) {
    // on the condition, with a generous ceiling that fails if it is never reached
    long end = System.nanoTime() + Duration.ofSeconds(60).toNanos();
    while (!done.getAsBoolean()) {
      if (System.nanoTime() > end) {
        throw new AssertionError("Not within 60 s: " + what);
      }
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }
    }
  }

  /**
   * The text of the first alarm the node raised, seen in its alarm history. A lost connection's alarm
   * ends at the reconnect, about a second later, so looking for the live alarm (awaitAlarm) can miss
   * it on a busy machine; the history keeps every raise.
   */
  String firstAlarmRaised(NodeHarness h) {
    String[] text = new String[1];
    waitFor(
        () -> {
          var raised = h.alarmHistory().stream().filter(e -> e.kind().equals("node-alarm")).findFirst();
          raised.ifPresent(e -> text[0] = e.text());
          return raised.isPresent();
        },
        "the node to raise its alarm");
    return text[0];
  }

  void subscribed() {
    waitFor(() -> shelly.webSocketsOpen() >= 1 && !shelly.asked("Shelly.GetStatus").isEmpty(), "the node to say hello");
    waitForHello();
  }

  void waitForHello() {
    // the hello is answered, so a notification sent now reaches the node
    try {
      Thread.sleep(150);
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }
  }

  @Test
  void aStatusChangeBecomesAMessage() {
    try (NodeHarness h = in(null, Map.of("components", List.of("switch:0"))).start()) {
      subscribed();
      shelly.pressButton(1, false); // not wanted
      shelly.pressButton(0, true);
      Message m = h.next("out");
      JsonNode p = m.payload();
      assertThat(p.path("device").asString()).isEqualTo(shelly.id);
      assertThat(p.path("kind").asString()).isEqualTo("status");
      assertThat(p.path("component").asString()).isEqualTo("switch:0");
      assertThat(p.path("change").path("output").asBoolean()).isTrue();
      assertThat(p.path("change").path("source").asString()).isEqualTo("button");
      assertThat(p.path("timestamp").asString()).isNotEmpty();
      assertThat(p.path("deviceTimestamp").asDouble()).isEqualTo(1631186545.04);
      assertThat(p.path("catchUp").asBoolean()).isFalse();
      h.expectNothing(Duration.ofMillis(300));
      assertThat(h.alarm()).isNull();
    }
  }

  @Test
  void anEventBecomesAMessageAndATypeAloneMatchesEveryOneOfIt() {
    try (NodeHarness h = in(null, Map.of("components", List.of("input"), "listenFor", List.of("events"))).start()) {
      subscribed();
      shelly.pressButton(0, true); // a status: not asked for
      shelly.notifyEvent("input:1", "single_push");
      shelly.notifyEvent("sys", "sys_btn_push"); // not an input
      JsonNode p = h.next("out").payload();
      assertThat(p.path("kind").asString()).isEqualTo("event");
      assertThat(p.path("component").asString()).isEqualTo("input:1");
      assertThat(p.path("event").asString()).isEqualTo("single_push");
      assertThat(p.path("change").path("id").asInt()).isEqualTo(0);
      h.expectNothing(Duration.ofMillis(300));
    }
  }

  @Test
  void whenTheConnectionDropsTheNodeSaysSoAndAfterTheReconnectSendsTheStatusOnceWithCatchUp() {
    try (NodeHarness h = in(null, Map.of()).start()) {
      subscribed();
      shelly.pressButton(0, true);
      assertThat(h.next("out").payload().path("catchUp").asBoolean()).isFalse();
      shelly.dropWebSockets();
      String alarm = firstAlarmRaised(h);
      assertThat(alarm).contains("Not connected to the Shelly device since").contains("(next try in");
      // something changes while the node is away: the notification cannot reach it
      shelly.switchOnQuietly(1, false);
      waitFor(() -> h.alarm() == null, "the alarm to end after the reconnect");
      Message catchUp = h.next("out");
      JsonNode p = catchUp.payload();
      assertThat(p.path("catchUp").asBoolean()).isTrue();
      assertThat(p.path("kind").asString()).isEqualTo("status");
      assertThat(p.path("component").isNull()).isTrue();
      assertThat(p.path("change").path("switch:0").path("output").asBoolean()).isTrue();
      assertThat(p.path("change").path("switch:1").path("output").asBoolean()).as("the change made during the gap").isFalse();
      h.expectNothing(Duration.ofMillis(400));
      assertThat(shelly.webSocketsOpened()).isEqualTo(2);
      // and notifications go on
      waitForHello();
      shelly.pressButton(0, false);
      assertThat(h.next("out").payload().path("catchUp").asBoolean()).isFalse();
    }
  }

  @Test
  void aDeviceThatIsOffRaisesTheAlarm() throws Exception {
    shelly.close();
    try (NodeHarness h = in(null, Map.of()).start()) {
      String alarm = h.awaitAlarm().text();
      assertThat(alarm).contains("Not connected to the Shelly device since").contains("could not be reached");
    }
  }

  @Test
  void aWebSocketThatGoesSilentIsGivenUpOnAndMadeAgain() {
    try (NodeHarness h = in(null, Map.of("silenceLimitSeconds", 1)).start()) {
      subscribed();
      shelly.wsAnswersNothing = true; // the connection stays up but the device says nothing, not even to a question
      waitFor(() -> h.alarm() != null, "the alarm for a silent device");
      assertThat(h.alarm().text()).contains("said nothing").contains("not even to a question");
      shelly.wsAnswersNothing = false;
      waitFor(() -> h.alarm() == null, "the reconnect");
      assertThat(shelly.webSocketsOpened()).isGreaterThanOrEqualTo(2);
    }
  }

  @Test
  void signsInOnTheWebSocketWithThePassword() {
    shelly.password = "pw-ws-1";
    try (NodeHarness h = in("pw-ws-1", Map.of()).start()) {
      subscribed();
      shelly.pressButton(0, true);
      assertThat(h.next("out").payload().path("component").asString()).isEqualTo("switch:0");
      assertThat(h.alarm()).isNull();
    }
  }

  @Test
  void aWrongPasswordRaisesAnAlarmInWordsWithoutShowingIt() {
    shelly.password = "pw-ws-1";
    try (NodeHarness h = in("wrong-one", Map.of()).start()) {
      String alarm = h.awaitAlarm().text();
      assertThat(alarm).contains("refused the password").doesNotContain("wrong-one");
      assertThat(h.log().toString()).doesNotContain("wrong-one");
    }
  }

  @Test
  void aMissingPasswordRaisesAnAlarmInWords() {
    shelly.password = "pw-ws-1";
    try (NodeHarness h = in(null, Map.of()).start()) {
      assertThat(h.awaitAlarm().text()).contains("has a password set");
    }
  }

  @Test
  void aGen1DeviceRaisesAnAlarmInWords() {
    shelly.gen1 = true;
    try (NodeHarness h = in(null, Map.of()).start()) {
      assertThat(h.awaitAlarm().text()).contains("answers as a Gen1 device (SHSW-1)");
      assertThat(shelly.webSocketsOpened()).isZero();
    }
  }

  @Test
  void stoppedItLeavesNoConnection() {
    NodeHarness h = in(null, Map.of()).start();
    subscribed();
    h.close();
    waitFor(() -> shelly.webSocketsOpen() == 0, "the connection to close");
  }

  @Test
  void nothingIsSentAtTheFirstConnectionNotEvenACatchUp() {
    try (NodeHarness h = in(null, Map.of()).start()) {
      subscribed();
      h.expectNothing(Duration.ofMillis(300));
      assertThat(h.received("out")).isEmpty();
    }
  }
}
