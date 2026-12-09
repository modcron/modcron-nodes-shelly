// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The limit test's work, run by {@link LimitTest} in a JVM of its own at 128 MB, the smallest
 * server: in a real engine with working memory sized as a server sizes it ({@link SmallServer}),
 * two at once: Shelly In with a burst of 1,000 notifications, and Shelly Call reading a reply as
 * large as it takes (about 1 MB, under its 1 MiB cap) while a second call asks for one over the cap
 * and is refused in words. Prints what arrived; exits 0 when every notification arrived once, in
 * order, the large reply arrived whole and the refusal came in words; 1 otherwise.
 */
public final class TwoAtTheLimit {
  static final int NOTIFICATIONS = 1_000;
  static final int BIG = 1_000_000;
  static final JsonNodeFactory F = JsonNodeFactory.instance;

  private TwoAtTheLimit() {}

  /** Sends one Modcron message at start. */
  @NodeType(id = "shelly-limit-once", name = "Once", category = "triggers")
  public static class Once implements TriggerNode<Once.Config> {
    public record Config(@Field String bytes) {}

    @Override
    public void start(TriggerHost<Config> host) {
      ObjectNode p = host.json().objectNode();
      p.put("bytes", Integer.parseInt(host.config().bytes()));
      Thread.ofVirtual().start(() -> host.emit("out", host.newMessage(p)));
    }
  }

  /** Puts an error's words in the payload, for the sink, which keeps payloads only. */
  @NodeType(id = "shelly-limit-words", name = "Words", category = "general")
  public static class Words implements ProcessNode<Words.Config> {
    public record Config(@Field String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      ObjectNode p = host.json().objectNode();
      p.put("refused", in.error() == null ? "" : in.error().what());
      return Outputs.to("out", in.withPayload(p));
    }
  }

  public static void main(String[] args) throws Exception {
    boolean ok;
    try (StandInShelly shelly = new StandInShelly();
        SmallServer server =
            SmallServer.start(
                ShellyIn.class, ShellyCall.class, ShellyDevice.class, Once.class, Words.class)) {
      System.out.println("Working memory: " + (server.workBytes() >> 20) + " MiB");
      server.service("dev", new ShellyDevice(shelly.host(), shelly.port(), null, 20));
      server.node("in", "shelly-in", Map.of("device", "dev")).toSink("in", "out");
      server.node("once-big", "shelly-limit-once", Map.of("bytes", Integer.toString(BIG)));
      server.node("once-huge", "shelly-limit-once", Map.of("bytes", "2000000"));
      server.node("call-big", "shelly-call", Map.of("device", "dev", "method", "Big.GetStuff", "params", "{\"bytes\": " + BIG + "}"));
      server.node("call-huge", "shelly-call", Map.of("device", "dev", "method", "Big.GetStuff", "params", "{\"bytes\": 2000000}"));
      server.node("words", "shelly-limit-words", Map.of());
      server.wire("once-big", "out", "call-big").toSink("call-big", "out");
      server.wire("once-huge", "out", "call-huge");
      server.wire("call-huge", "error", "words").toSink("words", "out");
      server.deploy();
      long end = System.nanoTime() + Duration.ofSeconds(30).toNanos();
      while (shelly.asked("Shelly.GetStatus").isEmpty() && System.nanoTime() < end) {
        Thread.sleep(20);
      }
      Thread.sleep(500); // the hello is answered: notifications reach the node
      for (int i = 1; i <= NOTIFICATIONS; i++) {
        shelly.notifyStatus("switch:0", F.objectNode().put("id", 0).put("seq", i));
      }
      server.awaitArrived(NOTIFICATIONS + 2, Duration.ofSeconds(180));
      List<SmallServer.Arrived> arrived = server.arrived();
      long seen = 0;
      long next = 1;
      boolean inOrder = true;
      boolean bigOk = false;
      String refusal = "nothing";
      for (SmallServer.Arrived a : arrived) {
        if (a.payload().path("change").has("seq")) {
          seen++;
          inOrder &= a.payload().path("change").path("seq").asLong() == next++;
        } else if (a.payload().has("refused")) {
          refusal = a.payload().path("refused").asString();
        } else if (a.payload().has("shelly")) {
          bigOk = a.payload().path("shelly").path("result").path("text").asString().length() == BIG;
        }
      }
      System.out.println("Shelly In sent " + seen + " of " + NOTIFICATIONS + (inOrder ? ", in order" : ", NOT in order"));
      System.out.println("The large reply arrived whole: " + bigOk);
      System.out.println("The reply over the cap was refused in words: " + refusal);
      ok = seen == NOTIFICATIONS && inOrder && bigOk && refusal.contains("larger than");
    }
    System.exit(ok ? 0 : 1);
  }
}
