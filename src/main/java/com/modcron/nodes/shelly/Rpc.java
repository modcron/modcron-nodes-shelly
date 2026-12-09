// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import com.modcron.kit.CallFailed;
import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.kit.Sleeper;
import com.modcron.kit.Why;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.nodes.shelly.ShellyDevice.Settings;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Calls to one Shelly device (Gen2 or newer) over its HTTP interface: {@code /shelly} to tell what
 * it is, {@code POST /rpc} for a method and its parameters, with the device's digest sign-in when
 * it has a password.
 *
 * <p>A call is sent once. When the device does not answer, or its answer cannot be read, a call
 * that changes something may have been carried out and is never sent again; the error says so. The
 * one repeat is after a 401, where the device says it did nothing: the call is signed in afresh and
 * sent again once.
 */
final class Rpc implements AutoCloseable {
  /** The largest answer read from a device, in bytes. */
  static final long MAX_ANSWER = 1024 * 1024;

  /**
   * The most tries of one call to a device on the local network: a device that is off is told so
   * after about 3 s of waits, not 15.
   */
  static final int MAX_TRIES = 3;

  /** The most pages of components read to name a missing one. */
  private static final int MAX_PAGES = 20;

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /**
   * A refusal that waiting does not mend: a device that is not a Gen2 or newer Shelly, a missing or
   * wrong password. A trigger tries such a device only now and then.
   */
  static final class Misconfigured extends NodeError {
    private static final long serialVersionUID = 1L;

    Misconfigured(String what) {
      super(what);
    }

    Misconfigured(String what, Throwable cause) {
      super(what, cause);
    }
  }

  /** What {@code /shelly} says about a device. */
  record Identity(String id, int gen, boolean authEnabled, String model) {}

  private final Settings settings;
  private final KitHttp http;
  private final Digest digest;
  private final AtomicLong frames = new AtomicLong();
  private HttpClient probeClient;
  private Identity identity;
  private final NodeHost<?> host;
  private boolean noPasswordNoted;

  private Rpc(NodeHost<?> host, Settings settings, KitHttp http) {
    this.host = host;
    this.settings = settings;
    this.http = http;
    this.digest = new Digest(settings.password());
  }

  /**
   * A client for the device. Its waits go through {@code waits}, or the node's own ({@code
   * host::sleep}, a processing node's handler only) when it is null.
   */
  static Rpc open(NodeHost<?> host, Settings settings, Sleeper waits) {
    KitHttp.Builder b =
        KitHttp.of(host, settings.base())
            .service("Shelly device " + settings.name())
            .timeout(Duration.ofSeconds(settings.timeoutSeconds()))
            .answerCap(MAX_ANSWER)
            .maxTries(MAX_TRIES);
    if (settings.hasPassword()) {
      b.secret(settings.password());
    }
    if (waits != null) {
      b.waits(waits);
    }
    return new Rpc(host, settings, b.build());
  }

  Settings settings() {
    return settings;
  }

  /** The device's name in words: its id from {@code /shelly} if known, else its host. */
  synchronized String name() {
    return identity != null && !identity.id().isEmpty()
        ? "Shelly " + identity.id() + " (" + settings.name() + ")"
        : "Shelly device " + settings.name();
  }

  @Override
  public synchronized void close() {
    http.close();
    if (probeClient != null) {
      probeClient.shutdownNow();
      probeClient = null;
    }
  }

  // ------------------------------------------------------------------ who is it

  /**
   * Asks the device what it is ({@code /shelly}, which needs no password) and refuses anything
   * that is not a Gen2 or newer Shelly device, in words. Remembered until a call is refused with
   * 401 (the password may have been set or changed on the device).
   */
  synchronized Identity identity() throws NodeError {
    if (identity != null) {
      return identity;
    }
    JsonNode j;
    try (KitAnswer a = http.send(KitRequest.get("/shelly"))) {
      j = a.json();
    } catch (CallFailed e) {
      if (e.kind() == CallFailed.Kind.REFUSED || e.kind() == CallFailed.Kind.NOT_JSON) {
        throw new Misconfigured(
            "Shelly device "
                + settings.name()
                + " is there but does not answer like a Shelly device ("
                + Why.of(e)
                + "). Check the Host and Port of the Shelly device service.",
            e);
      }
      throw unreachable(e);
    }
    if (!j.isObject()) {
      throw new Misconfigured(
          "Shelly device "
              + settings.name()
              + " is there but does not answer like a Shelly device: check the Host and Port of the"
              + " Shelly device service.");
    }
    int gen = j.path("gen").asInt(0);
    if (gen < 2) {
      boolean gen1 = j.has("type") || j.has("mac") || j.has("fw");
      if (!gen1) {
        throw new Misconfigured(
            "Shelly device "
                + settings.name()
                + " is there but does not answer like a Shelly device: check the Host and Port of"
                + " the Shelly device service.");
      }
      String type = j.path("type").asString("");
      throw new Misconfigured(
          "Shelly device "
              + settings.name()
              + " answers as a Gen1 device"
              + (type.isEmpty() ? "" : " (" + type + ")")
              + ". This plugin works with Gen2 and newer Shelly devices (Plus, Pro, Gen3, Gen4)"
              + " only; Gen1 is not supported.");
    }
    identity =
        new Identity(
            j.path("id").asString(""),
            gen,
            j.path("auth_en").asBoolean(false),
            j.path("model").asString(""));
    return identity;
  }

  // ------------------------------------------------------------------ calls

  /**
   * Calls a method on the device and returns its result (JSON null when it has none).
   *
   * @throws NodeError in words: the device unreachable, a wrong or missing password, an error the
   *     device answered, a component id it does not have (naming the ones it has), or an answer
   *     that was lost or unreadable (saying a changing call may have been carried out)
   */
  synchronized JsonNode call(String method, JsonNode params) throws NodeError {
    boolean changes = !Methods.reads(method);
    ObjectNode frame = Support.F.objectNode();
    frame.put("id", frames.incrementAndGet());
    frame.put("src", "modcron");
    frame.put("method", method);
    if (params != null && !params.isNull() && !(params.isObject() && params.isEmpty())) {
      frame.set("params", params);
    }
    boolean signedInAfresh = false;
    while (true) {
      Identity who = identity();
      String authorization = null;
      if (who.authEnabled()) {
        if (!settings.hasPassword()) {
          throw needsPassword();
        }
        authorization = authorization();
        if (authorization == null) {
          // the device sent no challenge: it has no password now
          identity = null;
          if (signedInAfresh) {
            throw new NodeError(name() + " did not ask for a password when asked, but said it had one.");
          }
          signedInAfresh = true;
          continue;
        }
      } else if (settings.hasPassword() && !noPasswordNoted) {
        noPasswordNoted = true;
        host.log().info(name() + " has no password set; the password of the service is not used.");
      }
      JsonNode answer;
      try {
        KitRequest r = KitRequest.post("/rpc").json(frame);
        if (authorization != null) {
          r = r.secretHeader("Authorization", authorization);
        }
        try (KitAnswer a = http.send(r)) {
          answer = a.json();
        }
      } catch (CallFailed e) {
        if (e.status() == 401) {
          // the device refused before doing anything: safe to sign in afresh and send once more
          if (signedInAfresh) {
            throw wrongPassword();
          }
          signedInAfresh = true;
          digest.forget();
          identity = null;
          continue;
        }
        JsonNode err = errorFrame(e.answer());
        if (err != null) {
          throw rpcError(method, params, err.path("code").asInt(0), err.path("message").asString(""));
        }
        throw failed(e, changes);
      }
      JsonNode err = answer.path("error");
      if (err.isObject()) {
        int code = err.path("code").asInt(0);
        if (code == 401) {
          if (signedInAfresh) {
            throw wrongPassword();
          }
          signedInAfresh = true;
          digest.forget();
          identity = null;
          continue;
        }
        throw rpcError(method, params, code, err.path("message").asString(""));
      }
      JsonNode result = answer.get("result");
      return result == null ? NullNode.getInstance() : result;
    }
  }

  /** The keys of the device's components, such as {@code switch:0}, in the device's order. */
  synchronized List<String> componentKeys() throws NodeError {
    List<String> keys = new ArrayList<>();
    int offset = 0;
    for (int page = 0; page < MAX_PAGES; page++) {
      ObjectNode p = Support.F.objectNode();
      p.put("offset", offset);
      JsonNode r = call("Shelly.GetComponents", p);
      JsonNode list = r.path("components");
      for (JsonNode c : list) {
        keys.add(c.path("key").asString(""));
      }
      offset += list.size();
      if (list.isEmpty() || offset >= r.path("total").asInt(offset)) {
        break;
      }
    }
    return keys;
  }

  // ------------------------------------------------------------------ signing in

  /** The Authorization header for the next call, asking the device for a challenge if needed. */
  private String authorization() throws NodeError {
    if (!digest.hasChallenge()) {
      Digest.Challenge c = probe();
      if (c == null) {
        return null;
      }
      digest.use(c);
      String algorithm = digest.unsupportedAlgorithm();
      if (algorithm != null) {
        digest.forget();
        throw new NodeError(
            name() + " asks for the digest algorithm " + algorithm + "; only SHA-256 is supported.");
      }
    }
    return digest.header("POST", "/rpc");
  }

  /**
   * Asks the device for a sign-in challenge with a read that needs a password: a GET whose 401
   * carries the challenge in its WWW-Authenticate header, which the plugin's HTTP client does not
   * hand on. Returns null when the device answers it without asking for a password.
   */
  private Digest.Challenge probe() throws NodeError {
    HttpResponse<Void> r;
    try {
      HttpRequest req =
          HttpRequest.newBuilder(URI.create(settings.base() + "/rpc/Shelly.GetStatus"))
              .timeout(Duration.ofSeconds(settings.timeoutSeconds()))
              .GET()
              .build();
      r = probeClient().send(req, HttpResponse.BodyHandlers.discarding());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new NodeError("The call to " + name() + " was ended: the node is stopping");
    } catch (IOException e) {
      throw new NodeError(
          "Shelly device " + settings.name() + " could not be reached to sign in: " + Why.of(e), e);
    }
    int status = r.statusCode();
    if (status == 401) {
      String header = r.headers().firstValue("WWW-Authenticate").orElse(null);
      Digest.Challenge c = Digest.fromHeader(header);
      if (c == null) {
        throw new NodeError(
            name() + " asked for a sign-in but not in a way this plugin understands (digest).");
      }
      return c;
    }
    if (status == 429) {
      throw new NodeError(
          name()
              + " is making callers wait (429): it does that after many wrong passwords. Wait a few"
              + " minutes, and check the password.");
    }
    if (status / 100 == 2) {
      return null;
    }
    throw new NodeError(name() + " answered " + status + " when asked to sign in.");
  }

  private synchronized HttpClient probeClient() {
    if (probeClient == null) {
      // built with no plugin class loader on this thread, so the client's selector thread keeps none
      Thread me = Thread.currentThread();
      ClassLoader before = me.getContextClassLoader();
      me.setContextClassLoader(ClassLoader.getPlatformClassLoader());
      try {
        probeClient =
            host.httpClient()
                .followRedirects(HttpClient.Redirect.NEVER)
                .executor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor())
                .build();
      } finally {
        me.setContextClassLoader(before);
      }
    }
    return probeClient;
  }

  // ------------------------------------------------------------------ words

  NodeError needsPassword() {
    return new Misconfigured(
        name()
            + " has a password set, and the Shelly device service has none. Put the device's"
            + " password in the service's Password.");
  }

  NodeError wrongPassword() {
    return new Misconfigured(
        name()
            + " refused the password of the Shelly device service (its user is always admin)."
            + " Check the password; after many wrong tries the device makes callers wait.");
  }

  /** A call that did not get a clear answer, in words. */
  private NodeError failed(CallFailed e, boolean changes) {
    String words = e.getMessage();
    if (e.kind() == CallFailed.Kind.UNREACHABLE) {
      return unreachable(e);
    }
    if (!changes && e.kind() == CallFailed.Kind.NO_ANSWER) {
      return new NodeError(
          "No answer from " + name() + " (" + Why.of(e) + "). The call only reads, so it can be sent again.", e);
    }
    return new NodeError(words, e);
  }

  private NodeError unreachable(CallFailed e) {
    return new NodeError(
        "Shelly device "
            + settings.name()
            + " could not be reached: "
            + Why.of(e)
            + ". Check that it is on and on the network, and the Host and Port of the Shelly device"
            + " service.",
        e);
  }

  /** An error the device answered, in words; a missing component id names the ones it has. */
  private NodeError rpcError(String method, JsonNode params, int code, String message) {
    String component = Methods.component(method);
    if (code == -105 && params != null && params.has("id") && !component.equals("Shelly")) {
      return new NodeError(missingComponent(component, params.get("id"), message));
    }
    if (message.toLowerCase().startsWith("no handler") || code == 404) {
      return new NodeError(
          name()
              + " has no method "
              + method
              + " (it said: "
              + Support.cut(message, 200)
              + "). Shelly.ListMethods, called with Shelly Call, lists the methods it has.");
    }
    return new NodeError(
        name() + " answered error " + code + (message.isEmpty() ? "" : ": " + Support.cut(message, 300)));
  }

  /** Words for an id the device does not have, naming those it has of that kind. */
  private String missingComponent(String component, JsonNode id, String said) {
    String type = component.toLowerCase();
    String what = type + " " + id.asString(id.toString());
    try {
      List<String> keys = componentKeys();
      List<String> same = keys.stream().filter(k -> k.startsWith(type + ":")).toList();
      if (!same.isEmpty()) {
        return name() + " has no " + what + ". It has " + String.join(", ", same) + ".";
      }
      List<String> some = keys.stream().limit(12).toList();
      return name()
          + " has no "
          + what
          + ", and no "
          + type
          + " at all. It has "
          + String.join(", ", some)
          + (keys.size() > some.size() ? " and " + (keys.size() - some.size()) + " more" : "")
          + ".";
    } catch (NodeError e) {
      return name() + " has no " + what + " (it said: " + Support.cut(said, 200) + ").";
    }
  }

  /** The error object of a device's error answer, or null if the text is not one. */
  private static JsonNode errorFrame(String text) {
    if (text == null || text.isBlank()) {
      return null;
    }
    try {
      JsonNode j = JSON.readTree(text);
      JsonNode e = j.path("error");
      if (e.isObject()) {
        return e;
      }
      if (j.has("code") && j.has("message")) {
        return j; // the error object alone, as /rpc/<method> answers
      }
      return null;
    } catch (RuntimeException e) {
      return null;
    }
  }
}
