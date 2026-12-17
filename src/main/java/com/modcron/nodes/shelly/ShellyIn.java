// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import com.modcron.node.ConnectionNeed;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.NodeError;
import com.modcron.node.NodeType;
import com.modcron.node.Overloaded;
import com.modcron.node.Problem;
import com.modcron.node.Registration;
import com.modcron.node.ServiceView;
import com.modcron.node.TriggerDisabled;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.node.WebSocketConnection;
import com.modcron.node.WebSocketHandler;
import com.modcron.nodes.shelly.ShellyDevice.Settings;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Shelly In: what a Shelly device tells over its WebSocket ({@code NotifyStatus} and {@code
 * NotifyEvent}), one Modcron message per component change or event. Keeps the connection: when it
 * drops, the node raises an alarm in words and reconnects with a growing wait, and after a
 * reconnect sends the device's current status once, marked {@code catchUp: true}, so a flow does
 * not miss what changed while it was away.
 */
@NodeType(
    id = "shelly-in",
    name = "Shelly In",
    category = "shelly",
    icon = "bolt",
    description =
        "Starts a flow whenever a Shelly device tells something: a component's status changed (a"
            + " switch turned on, a power reading, a temperature) or an event happened (a button"
            + " pushed). Listens on the device's own WebSocket, on your network, with no cloud. Each"
            + " Modcron message has the device, kind (status or event), component (such as"
            + " switch:0), change (what the device sent), timestamp and catchUp. If the connection"
            + " drops, the node raises an alarm saying so, tries again with a growing wait, and"
            + " after it is back sends the device's whole status once with catchUp true (component"
            + " null), so nothing is missed unseen. Narrow Components to the ones you need: a"
            + " device also reports Wi-Fi, system and cloud changes."
            + Help.NOT_TRIED)
public class ShellyIn implements TriggerNode<ShellyIn.Config> {

  static final String STATUS = "status";
  static final String EVENTS = "events";

  /** The largest notification taken, in characters; a larger one is dropped, said in the log. */
  static final int MAX_FRAME = 1024 * 1024;

  /** How long a lasting connection must have been up for the waits to start again from 1 s. */
  static final Duration LASTING = Duration.ofSeconds(30);

  static final Duration LONGEST_WAIT = Duration.ofSeconds(60);

  /** How long a device that is wrongly set up (Gen1, a wrong password) is left between tries. */
  static final Duration SLOW_WAIT = Duration.ofMinutes(5);

  private static final JsonMapper JSON = JsonMapper.builder().build();

  public record Config(
      @Field(
              label = "Device",
              kind = FieldKind.SERVICE,
              serviceType = "shelly-device",
              required = true,
              help = Help.DEVICE)
          String device,
      @Field(
              label = "Listen for",
              kind = FieldKind.MULTISELECT,
              required = true,
              options = {STATUS, EVENTS},
              defaultValue = "[\"" + STATUS + "\",\"" + EVENTS + "\"]",
              help =
                  "status: a component's status changed (NotifyStatus). events: something happened"
                      + " that is not a status (NotifyEvent), such as a button push.")
          List<String> listenFor,
      @Field(
              label = "Components",
              help =
                  "Optional. Only these components, such as switch:0 or input:1; a type alone"
                      + " (switch) means every one of that type. Empty: everything the device"
                      + " tells, which includes Wi-Fi, cloud and system changes.")
          List<String> components,
      @Field(
              label = "Silence limit (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "60",
              help =
                  "If the device says nothing for this long (1 to 3600), the node asks it a small"
                      + " question; if that too gets no answer in this time, the connection is"
                      + " taken to be dead and is made again. A device that does not change often"
                      + " is quiet; the question keeps the connection honest.")
          Integer silenceLimitSeconds) {}

  private volatile boolean stopped;
  private Thread supervisor;
  private volatile Registration registration;

  // alarm state, guarded by this
  private String connectionTrouble;
  private String busyTrouble;
  private final AtomicLong refused = new AtomicLong();

  @Override
  public void start(TriggerHost<Config> host) throws Exception {
    ShellyDevice.of(host, host.config().device()); // a missing or unusable service stops the start, in words
    stopped = false;
    supervisor =
        Thread.ofVirtual()
            .name("shelly-in")
            .start(
                () -> {
                  try {
                    run(host);
                  } catch (TriggerDisabled | InterruptedException ignored) {
                    // stopping
                  } catch (Throwable e) {
                    if (!stopped) {
                      host.fail(e);
                    }
                  }
                });
  }

  @Override
  public void stop(TriggerHost<Config> host) {
    stopped = true;
    Registration r = registration;
    if (r != null) {
      r.close();
    }
    Thread t = supervisor;
    if (t != null) {
      t.interrupt();
    }
  }

  @Override
  public List<ConnectionNeed> connections(Config config, ServiceView services) {
    return List.of(ConnectionNeed.outboundWebSocket(false));
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    if (c.listenFor() == null || c.listenFor().isEmpty()) {
      problems.add(Problem.error("listenFor", "Choose status, events or both."));
    }
    if (c.silenceLimitSeconds() != null
        && (c.silenceLimitSeconds() < 1 || c.silenceLimitSeconds() > 3600)) {
      problems.add(Problem.error("silenceLimitSeconds", "The silence limit is 1 to 3600 seconds."));
    }
    if (c.components() != null) {
      for (String k : c.components()) {
        if (!Support.blank(k) && !k.strip().matches("[a-z][a-z0-9_]*(:[0-9]+)?")) {
          problems.add(
              Problem.error(
                  "components",
                  "'"
                      + Support.cut(k, 40)
                      + "' is not a component: write its type and id, such as switch:0, or a type"
                      + " such as switch."));
        }
      }
    }
    return problems;
  }

  // ------------------------------------------------------------------ the connection loop

  /** How one connection to the device ended. */
  private record Outcome(String reason, boolean slow, boolean wasUp, Duration lasted) {}

  private void run(TriggerHost<Config> host) throws InterruptedException {
    int failures = 0;
    boolean connectedBefore = false;
    Instant downSince = null;
    while (!stopped) {
      Outcome o = oneConnection(host, connectedBefore);
      if (stopped) {
        return;
      }
      if (o.wasUp()) {
        connectedBefore = true;
        downSince = null;
        if (o.lasted().compareTo(LASTING) >= 0) {
          failures = 0;
        }
      }
      if (downSince == null) {
        downSince = host.now();
      }
      Duration wait =
          o.slow()
              ? SLOW_WAIT
              : Duration.ofMillis(
                  (long) (Math.min(LONGEST_WAIT.toMillis(), 1000L << Math.min(failures, 6)) * jitter()));
      failures++;
      String reason = o.reason().endsWith(".") ? o.reason() : o.reason() + ".";
      host.log().warn(reason + " Trying again in " + seconds(wait) + ".");
      trouble(
          host,
          "Not connected to the Shelly device since "
              + downSince.toString().replaceAll("\\.\\d+Z$", "Z")
              + " (next try in "
              + seconds(wait)
              + "): "
              + reason);
      Thread.sleep(wait);
    }
  }

  private static double jitter() {
    return 0.8 + ThreadLocalRandom.current().nextDouble() * 0.4;
  }

  private static String seconds(Duration d) {
    long s = Math.max(1, Math.round(d.toMillis() / 1000.0));
    return s >= 120 ? (s / 60) + " min" : s + " s";
  }

  /** Looks at the device, connects, and holds the connection until it ends. */
  private Outcome oneConnection(TriggerHost<Config> host, boolean catchUp) throws InterruptedException {
    long began = System.nanoTime();
    Settings s;
    Rpc.Identity who;
    try {
      s = ShellyDevice.of(host, host.config().device());
      try (Rpc rpc = Rpc.open(host, s, d -> Thread.sleep(d))) {
        who = rpc.identity();
        if (who.authEnabled() && !s.hasPassword()) {
          throw rpc.needsPassword();
        }
      }
    } catch (Rpc.Misconfigured e) {
      return new Outcome(e.getMessage(), true, false, Duration.ZERO);
    } catch (NodeError e) {
      return new Outcome(e.getMessage(), false, false, Duration.ZERO);
    }
    Session session = new Session(host, s, who, catchUp);
    Registration reg;
    try {
      reg = host.webSocket().connect(URI.create(s.webSocket()), Map.of(), session);
    } catch (RuntimeException e) {
      return new Outcome(
          "The server would not open a connection to the device now: " + com.modcron.kit.Why.of(e) + ".",
          false,
          false,
          Duration.ZERO);
    }
    registration = reg;
    try {
      long quiet = TimeUnit.SECONDS.toNanos(silence(host.config()));
      long helloLimit = TimeUnit.SECONDS.toNanos(s.timeoutSeconds()) + quiet;
      boolean asked = false;
      while (!session.closed.await(Math.max(1, quiet / 1_000_000), TimeUnit.MILLISECONDS)) {
        long now = System.nanoTime();
        if (!session.ready && now - began > helloLimit) {
          session.end("The device did not answer when the connection was opened.");
          break;
        }
        if (now - session.lastFrame >= quiet) {
          if (asked && session.lastFrame <= session.askedAt) {
            session.end(
                "The device has said nothing for "
                    + seconds(Duration.ofNanos(now - session.lastFrame))
                    + ", not even to a question.");
            break;
          }
          asked = true;
          session.ask();
        } else {
          asked = false;
        }
      }
    } finally {
      reg.close();
      if (registration == reg) {
        registration = null;
      }
    }
    Duration lasted = Duration.ofNanos(System.nanoTime() - began);
    String why = session.endedBecause != null ? session.endedBecause : "The connection to the device closed.";
    return new Outcome(why, session.slow, session.ready, lasted);
  }

  private static long silence(Config c) {
    return c.silenceLimitSeconds() == null ? 60 : c.silenceLimitSeconds();
  }

  // ------------------------------------------------------------------ alarms

  private synchronized void trouble(TriggerHost<Config> host, String connection) {
    connectionTrouble = connection;
    show(host);
  }

  private synchronized void connected(TriggerHost<Config> host) {
    connectionTrouble = null;
    show(host);
  }

  private synchronized void flowBusy(TriggerHost<Config> host, Settings s) {
    long n = refused.incrementAndGet();
    if (n == 1 || Long.bitCount(n) == 1) {
      host.log().warn("The flow is full: " + n + " notification(s) from the Shelly device dropped so far.");
    }
    busyTrouble =
        "The nodes after Shelly In are full: "
            + n
            + " notification"
            + (n == 1 ? "" : "s")
            + " from "
            + s.name()
            + " dropped so far. Still listening.";
    show(host);
  }

  private synchronized void flowTookIt(TriggerHost<Config> host) {
    if (busyTrouble != null) {
      busyTrouble = null;
      refused.set(0);
      show(host);
    }
  }

  private void show(TriggerHost<Config> host) {
    try {
      if (connectionTrouble != null) {
        host.alarm(connectionTrouble);
      } else if (busyTrouble != null) {
        host.alarm(busyTrouble);
      } else {
        host.clearAlarm();
      }
    } catch (TriggerDisabled e) {
      // the engine has moved on from this instance
    }
  }

  // ------------------------------------------------------------------ one WebSocket connection

  /** One connection: signs in, says hello (which also subscribes to notifications), and relays. */
  private final class Session implements WebSocketHandler {
    final CountDownLatch closed = new CountDownLatch(1);
    final TriggerHost<Config> host;
    final Settings settings;
    final Rpc.Identity who;
    final boolean catchUp;
    final Digest digest;
    final List<String> components;
    final boolean wantStatus;
    final boolean wantEvents;

    volatile WebSocketConnection connection;
    volatile long lastFrame = System.nanoTime();
    volatile long askedAt;
    volatile boolean ready;
    volatile boolean slow;
    volatile String endedBecause;

    private final AtomicLong frameIds = new AtomicLong();
    private long helloId;
    private boolean signedInAfresh;

    Session(TriggerHost<Config> host, Settings settings, Rpc.Identity who, boolean catchUp) {
      this.host = host;
      this.settings = settings;
      this.who = who;
      this.catchUp = catchUp;
      this.digest = new Digest(settings.password());
      List<String> c = new ArrayList<>();
      if (host.config().components() != null) {
        for (String k : host.config().components()) {
          if (!Support.blank(k)) {
            c.add(k.strip());
          }
        }
      }
      this.components = c;
      List<String> want = host.config().listenFor() == null ? List.of(STATUS, EVENTS) : host.config().listenFor();
      this.wantStatus = want.contains(STATUS);
      this.wantEvents = want.contains(EVENTS);
    }

    /** Ends the connection, saying why. */
    void end(String why) {
      if (endedBecause == null) {
        endedBecause = why;
      }
      WebSocketConnection c = connection;
      if (c != null) {
        c.close();
      }
      closed.countDown();
    }

    /** Asks the device something small (it needs no password), to see that it is there. */
    void ask() {
      askedAt = System.nanoTime();
      send("Shelly.GetDeviceInfo", null);
    }

    private long send(String method, ObjectNode auth) {
      WebSocketConnection c = connection;
      if (c == null) {
        return -1;
      }
      ObjectNode f = Support.F.objectNode();
      long id = frameIds.incrementAndGet();
      f.put("id", id);
      f.put("src", "modcron");
      f.put("method", method);
      if (auth != null) {
        f.set("auth", auth);
      }
      if (!c.send(f.toString())) {
        end("The connection to the device closed while sending to it.");
      }
      return id;
    }

    @Override
    public void opened(WebSocketConnection c) {
      connection = c;
      lastFrame = System.nanoTime();
      // the first frame with a source subscribes this connection to notifications
      helloId = send("Shelly.GetStatus", null);
    }

    @Override
    public void closed(WebSocketConnection c, int code, String reason) {
      if (endedBecause == null) {
        endedBecause =
            code == 1006 && !ready
                ? "Could not open a connection to the device"
                    + (Support.blank(reason) ? "." : " (" + Support.cut(reason, 160) + ").")
                : "The connection to the device closed (code "
                    + code
                    + (Support.blank(reason) ? "" : ", " + Support.cut(reason, 120))
                    + ").";
      }
      closed.countDown();
    }

    @Override
    public void binary(WebSocketConnection c, byte[] data) {
      lastFrame = System.nanoTime();
    }

    @Override
    public void text(WebSocketConnection c, String text) {
      lastFrame = System.nanoTime();
      if (text.length() > MAX_FRAME) {
        if (text.substring(0, Math.min(64, text.length())).contains("\"id\":" + helloId)) {
          slow = true;
          end(
              "The device's status is larger than "
                  + MAX_FRAME / 1024 / 1024
                  + " MiB, more than this node takes.");
          return;
        }
        host.log().warn("Dropped a notification of " + text.length() + " characters: over " + MAX_FRAME + ".");
        return;
      }
      JsonNode j;
      try {
        j = JSON.readTree(text);
      } catch (RuntimeException e) {
        host.log().warn("The device sent something that is not JSON; ignored.");
        return;
      }
      if (j.has("method") && j.path("method").isString()) {
        notification(j.path("method").asString(), j.path("params"));
      } else if (j.has("id") && j.path("id").asLong(-1) == helloId) {
        hello(j);
      }
    }

    private void hello(JsonNode j) {
      JsonNode err = j.path("error");
      if (err.isObject()) {
        if (err.path("code").asInt(0) == 401) {
          if (!settings.hasPassword()) {
            slow = true;
            end(
                "Shelly device "
                    + settings.name()
                    + " has a password set, and the Shelly device service has none.");
            return;
          }
          Digest.Challenge ch = Digest.fromMessage(err.path("message").asString(""));
          if (signedInAfresh || ch == null) {
            slow = true;
            end(
                "Shelly device "
                    + settings.name()
                    + " refused the password of the Shelly device service (its user is always"
                    + " admin). Check the password; after many wrong tries the device makes callers"
                    + " wait.");
            return;
          }
          signedInAfresh = true;
          digest.use(ch);
          if (digest.unsupportedAlgorithm() != null) {
            slow = true;
            end("The device asks for the digest algorithm " + ch.algorithm() + "; only SHA-256 is supported.");
            return;
          }
          helloId = send("Shelly.GetStatus", digest.frame());
          return;
        }
        end(
            "The device answered error "
                + err.path("code").asInt(0)
                + " to the first question: "
                + Support.cut(err.path("message").asString(""), 200));
        return;
      }
      ready = true;
      connected(host);
      host.log().info("Connected to Shelly " + who.id() + " (" + settings.name() + ").");
      if (catchUp && wantStatus) {
        JsonNode status = j.path("result");
        ObjectNode change = Support.F.objectNode();
        for (var e : status.properties()) {
          if (matches(e.getKey())) {
            change.set(e.getKey(), e.getValue());
          }
        }
        emit(message("status", null, change, null, true, null));
      }
    }

    private void notification(String method, JsonNode params) {
      JsonNode ts = params.path("ts");
      switch (method) {
        case "NotifyStatus", "NotifyFullStatus" -> {
          if (!wantStatus) {
            return;
          }
          for (var e : params.properties()) {
            if (!e.getKey().equals("ts") && matches(e.getKey())) {
              emit(message("status", e.getKey(), e.getValue(), ts, false, null));
            }
          }
        }
        case "NotifyEvent" -> {
          if (!wantEvents) {
            return;
          }
          for (JsonNode ev : params.path("events")) {
            String component = ev.path("component").asString("");
            if (matches(component)) {
              emit(message("event", component, ev, ev.has("ts") ? ev.get("ts") : ts, false, ev.path("event").asString(null)));
            }
          }
        }
        default -> {
          // other notifications (such as a script's own) are not ours
        }
      }
    }

    /** True when the component is wanted: no filter, its key, or its type. */
    private boolean matches(String key) {
      if (components.isEmpty()) {
        return true;
      }
      for (String want : components) {
        if (want.equals(key) || (!want.contains(":") && key.startsWith(want + ":"))) {
          return true;
        }
      }
      return false;
    }

    private ObjectNode message(
        String kind, String component, JsonNode change, JsonNode deviceTs, boolean catchUp, String event) {
      ObjectNode p = Support.F.objectNode();
      p.put("device", who.id().isEmpty() ? settings.name() : who.id());
      p.put("kind", kind);
      if (component == null) {
        p.putNull("component");
      } else {
        p.put("component", component);
      }
      if (event != null) {
        p.put("event", event);
      }
      p.set("change", change);
      p.put("timestamp", host.now().toString());
      if (deviceTs != null && deviceTs.isNumber()) {
        p.set("deviceTimestamp", deviceTs);
      } else {
        p.putNull("deviceTimestamp");
      }
      p.put("catchUp", catchUp);
      return p;
    }

    private void emit(ObjectNode payload) {
      try {
        host.emit("out", host.newMessage(payload));
        flowTookIt(host);
      } catch (Overloaded e) {
        flowBusy(host, settings);
      } catch (TriggerDisabled e) {
        // stopping or disabled: nothing to do
      }
    }
  }
}
