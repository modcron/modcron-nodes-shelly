// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A stand-in Shelly Gen2 device for the tests, written from Shelly's published documentation
 * (shelly-api-docs.shelly.cloud): {@code GET /shelly}, JSON-RPC over {@code POST /rpc} and over a
 * WebSocket at {@code /rpc}, notifications, and SHA-256 digest sign-in over both (HTTP digest with
 * the real method and URI; in a WebSocket frame an {@code auth} object with the dummy method and
 * URI). It checks the digest itself with code of its own, so a mistake in the plugin's digest is
 * not hidden by sharing it.
 *
 * <p>It can also misbehave as a remote device: answer nothing, drop the connection after reading a
 * request, or drop its WebSockets.
 */
final class StandInShelly implements AutoCloseable {

  /** The most a frame from the node under test may carry: no test sends more. */
  private static final long MOST_FRAME_BYTES = 1L << 20;
  static final JsonNodeFactory F = JsonNodeFactory.instance;
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

  /** What a call to {@code POST /rpc} does. */
  enum Mode {
    NORMAL,
    /** Reads the request, then never answers. */
    SILENT,
    /** Reads the request, then drops the connection. */
    DROP,
    /** Answers with a page, not JSON (a proxy's page, a web server at the wrong address). */
    NOT_JSON
  }

  /** One request the device was asked to carry out: its method and parameters, over HTTP or WebSocket. */
  record Asked(String via, String method, JsonNode params) {}

  final String id = "shellyplus2pm-aabbccddeeff";
  private final ServerSocket server;
  private final AtomicInteger wsOpened = new AtomicInteger();
  private final List<Asked> asked = new CopyOnWriteArrayList<>();
  private final List<Ws> sockets = new CopyOnWriteArrayList<>();
  private final List<Socket> raw = new CopyOnWriteArrayList<>();
  private final Map<String, String> nonces = new HashMap<>(); // nonce -> last nc
  private final Map<Integer, Boolean> switches = new LinkedHashMap<>();
  private final List<String> components = new ArrayList<>();

  volatile String password; // null: no sign-in
  volatile boolean gen1;
  volatile boolean notAShelly;
  volatile Mode mode = Mode.NORMAL;
  /** Whether an error is answered with a 200 and an error frame (as POST /rpc does) or HTTP 400. */
  volatile boolean errorsAsHttp400;
  volatile boolean wsAnswersNothing;
  volatile int pageSize = 2;
  volatile int wrongSignIns;
  volatile int httpCalls;
  /** The nonce handed out. */
  private final AtomicInteger nonceSeq = new AtomicInteger();

  StandInShelly() throws IOException {
    server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    switches.put(0, false);
    switches.put(1, true);
    components.addAll(List.of("input:0", "input:1", "switch:0", "switch:1", "cover:0", "light:0", "sys", "wifi"));
    Thread.ofVirtual().name("stand-in-shelly").start(this::accept);
  }

  int port() {
    return server.getLocalPort();
  }

  String host() {
    return "127.0.0.1";
  }

  List<Asked> asked() {
    return List.copyOf(asked);
  }

  List<Asked> asked(String method) {
    return asked.stream().filter(a -> a.method().equals(method)).toList();
  }

  int webSocketsOpened() {
    return wsOpened.get();
  }

  int webSocketsOpen() {
    return (int) sockets.stream().filter(w -> !w.closed).count();
  }

  boolean switchOn(int id) {
    return switches.get(id);
  }

  /** Changes a switch without telling the WebSockets, as when none is connected. */
  void switchOnQuietly(int id, boolean on) {
    switches.put(id, on);
  }

  /** The device's whole status, as Shelly.GetStatus answers. */
  ObjectNode status() {
    ObjectNode s = F.objectNode();
    for (var e : switches.entrySet()) {
      s.set("switch:" + e.getKey(), F.objectNode().put("id", e.getKey()).put("output", e.getValue()));
    }
    s.set("wifi", F.objectNode().put("status", "got ip").put("rssi", -50));
    s.set("sys", F.objectNode().put("uptime", 1234));
    return s;
  }

  // ------------------------------------------------------------------ pushing

  /** Sends a NotifyStatus for one component to every subscribed WebSocket. */
  void notifyStatus(String component, ObjectNode change) {
    ObjectNode params = F.objectNode().put("ts", 1631186545.04);
    params.set(component, change);
    pushToSubscribed("NotifyStatus", params);
  }

  void notifyEvent(String component, String event) {
    ObjectNode params = F.objectNode().put("ts", 1631266595.44);
    ArrayNode events = params.putArray("events");
    events.add(F.objectNode().put("component", component).put("id", 0).put("event", event).put("ts", 1631266595.44));
    pushToSubscribed("NotifyEvent", params);
  }

  /** Sets a switch as the button on the device would, and tells the WebSockets. */
  void pressButton(int id, boolean on) {
    switches.put(id, on);
    notifyStatus("switch:" + id, F.objectNode().put("id", id).put("output", on).put("source", "button"));
  }

  private void pushToSubscribed(String method, ObjectNode params) {
    ObjectNode f = F.objectNode().put("src", id).put("dst", "modcron").put("method", method);
    f.set("params", params);
    for (Ws w : sockets) {
      if (w.subscribed && !w.closed) {
        w.send(f.toString());
      }
    }
  }

  /** Drops every WebSocket without a close frame, as a lost network would. */
  void dropWebSockets() {
    for (Ws w : sockets) {
      w.kill();
    }
  }

  @Override
  public void close() {
    try {
      server.close();
    } catch (IOException ignored) {
    }
    for (Ws w : sockets) {
      w.kill();
    }
    for (Socket s : raw) {
      try {
        s.close();
      } catch (IOException ignored) {
      }
    }
  }

  // ------------------------------------------------------------------ the server

  private void accept() {
    while (!server.isClosed()) {
      try {
        Socket s = server.accept();
        raw.add(s);
        Thread.ofVirtual().start(() -> serve(s));
      } catch (IOException e) {
        return;
      }
    }
  }

  private record Req(String method, String target, String path, Map<String, String> headers, byte[] body) {}

  private void serve(Socket s) {
    try {
      InputStream in = s.getInputStream();
      OutputStream out = s.getOutputStream();
      Req r = read(in);
      if (r == null) {
        s.close();
        return;
      }
      if (r.headers().getOrDefault("upgrade", "").equalsIgnoreCase("websocket")) {
        webSocket(s, in, out, r);
        return;
      }
      http(s, out, r);
    } catch (IOException e) {
      try {
        s.close();
      } catch (IOException ignored) {
      }
    }
  }

  private static Req read(InputStream in) throws IOException {
    ByteArrayOutputStream head = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) >= 0) {
      head.write(b);
      byte[] h = head.toByteArray();
      int n = h.length;
      if (n >= 4 && h[n - 4] == '\r' && h[n - 3] == '\n' && h[n - 2] == '\r' && h[n - 1] == '\n') {
        break;
      }
    }
    if (b < 0) {
      return null;
    }
    String[] lines = head.toString(StandardCharsets.ISO_8859_1).split("\r\n");
    String[] rl = lines[0].split(" ");
    Map<String, String> h = new HashMap<>();
    for (int i = 1; i < lines.length; i++) {
      int c = lines[i].indexOf(':');
      if (c > 0) {
        h.put(lines[i].substring(0, c).trim().toLowerCase(), lines[i].substring(c + 1).trim());
      }
    }
    int len = Integer.parseInt(h.getOrDefault("content-length", "0"));
    byte[] body = in.readNBytes(len);
    String target = rl[1];
    int q = target.indexOf('?');
    return new Req(rl[0], target, q < 0 ? target : target.substring(0, q), h, body);
  }

  // ------------------------------------------------------------------ HTTP

  private void http(Socket s, OutputStream out, Req r) throws IOException {
    httpCalls++;
    if (notAShelly) {
      reply(out, 404, "text/html", "<html>nothing here</html>", Map.of());
      s.close();
      return;
    }
    if (r.path().equals("/shelly")) {
      ObjectNode j = F.objectNode();
      if (gen1) {
        j.put("type", "SHSW-1").put("mac", "AABBCCDDEEFF").put("auth", false).put("fw", "20230913-114008/v1.14.0");
      } else {
        j.put("name", (String) null).put("id", id).put("mac", "AABBCCDDEEFF").put("model", "SNSW-102P16EU").put("gen", 2);
        j.put("ver", "1.4.4").put("app", "Plus2PM").put("auth_en", password != null);
        if (password != null) {
          j.put("auth_domain", id);
        } else {
          j.putNull("auth_domain");
        }
      }
      reply(out, 200, "application/json", j.toString(), Map.of());
      s.close();
      return;
    }
    boolean frame = r.method().equals("POST") && r.path().equals("/rpc");
    boolean probe = r.method().equals("GET") && r.path().startsWith("/rpc/");
    if (!frame && !probe) {
      reply(out, 404, "text/plain", "no such resource", Map.of());
      s.close();
      return;
    }
    if (password != null) {
      if (!digestOk(r)) {
        wrongSignIns++;
        reply(out, 401, "application/json", "", Map.of("WWW-Authenticate", challengeHeader()));
        s.close();
        return;
      }
    }
    if (probe) {
      reply(out, 200, "application/json", "{}", Map.of());
      s.close();
      return;
    }
    JsonNode req;
    try {
      req = JSON.readTree(r.body());
    } catch (RuntimeException e) {
      reply(out, 400, "text/plain", "bad json", Map.of());
      s.close();
      return;
    }
    String method = req.path("method").asString("");
    asked.add(new Asked("http", method, req.get("params")));
    switch (mode) {
      case SILENT -> {
        // never answers; the connection is left open
        return;
      }
      case DROP -> {
        s.close();
        return;
      }
      case NOT_JSON -> {
        reply(out, 200, "text/html", "<html>a proxy says hello</html>", Map.of());
        s.close();
        return;
      }
      default -> {}
    }
    ObjectNode answer = F.objectNode();
    answer.set("id", req.get("id"));
    answer.put("src", id);
    answer.put("dst", req.path("src").asString("modcron"));
    Object res = handle(method, req.get("params"));
    int status = 200;
    if (res instanceof JsonNode n) {
      answer.set("result", n);
    } else if (res instanceof Err e) {
      answer.set("error", F.objectNode().put("code", e.code).put("message", e.message));
      if (errorsAsHttp400) {
        reply(out, 400, "application/json", F.objectNode().put("code", e.code).put("message", e.message).toString(), Map.of());
        s.close();
        return;
      }
    }
    reply(out, status, "application/json", answer.toString(), Map.of());
    s.close();
  }

  private static void reply(OutputStream out, int status, String type, String body, Map<String, String> extra)
      throws IOException {
    byte[] b = body.getBytes(StandardCharsets.UTF_8);
    StringBuilder sb = new StringBuilder("HTTP/1.1 " + status + " " + (status == 200 ? "OK" : status == 401 ? "Unauthorized" : "Error") + "\r\n");
    sb.append("Server: ShellyHTTP/1.0.0\r\nContent-Type: ").append(type).append("\r\nContent-Length: ").append(b.length).append("\r\nConnection: close\r\n");
    extra.forEach((k, v) -> sb.append(k).append(": ").append(v).append("\r\n"));
    sb.append("\r\n");
    out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    out.write(b);
    out.flush();
  }

  // ------------------------------------------------------------------ digest

  private synchronized String freshNonce() {
    byte[] raw = new byte[12];
    int n = nonceSeq.incrementAndGet();
    raw[11] = (byte) n;
    raw[10] = (byte) (n >> 8);
    String nonce = Base64.getEncoder().encodeToString(raw);
    nonces.put(nonce, "00000000");
    return nonce;
  }

  private String challengeHeader() {
    return "Digest qop=\"auth\", realm=\"" + id + "\", nonce=\"" + freshNonce() + "\", algorithm=SHA-256";
  }

  static String sha256(String s) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private static final Pattern PAIR = Pattern.compile("(\\w+)=(?:\"([^\"]*)\"|([^,\\s]*))");

  /** Checks an HTTP Authorization header as RFC 7616 says, with the real method and URI. */
  private synchronized boolean digestOk(Req r) {
    String h = r.headers().get("authorization");
    if (h == null || !h.startsWith("Digest ")) {
      return false;
    }
    Map<String, String> p = new HashMap<>();
    Matcher m = PAIR.matcher(h.substring(7));
    while (m.find()) {
      p.put(m.group(1), m.group(2) != null ? m.group(2) : m.group(3));
    }
    return checkResponse(p.get("username"), p.get("realm"), p.get("nonce"), p.get("nc"), p.get("cnonce"),
        r.method() + ":" + p.get("uri"), p.get("response"), r.target().equals(p.get("uri")));
  }

  private boolean checkResponse(String user, String realm, String nonce, String nc, String cnonce, String methodUri,
      String response, boolean uriMatches) {
    if (!"admin".equals(user) || !id.equals(realm) || nonce == null || !nonces.containsKey(nonce) || nc == null
        || cnonce == null || response == null || !uriMatches) {
      return false;
    }
    if (nc.compareTo(nonces.get(nonce)) <= 0) {
      return false; // replay: the count must grow
    }
    String ha1 = sha256("admin:" + id + ":" + password);
    String ha2 = sha256(methodUri);
    String expected = sha256(ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":auth:" + ha2);
    if (!expected.equals(response)) {
      return false;
    }
    nonces.put(nonce, nc);
    return true;
  }

  /** Checks the auth object of a WebSocket frame (dummy method and URI). */
  private synchronized boolean frameAuthOk(JsonNode a) {
    if (!a.isObject()) {
      return false;
    }
    JsonNode c = a.path("cnonce");
    return checkResponse(a.path("username").asString(null), a.path("realm").asString(null),
        a.path("nonce").asString(null), a.path("nc").asString(null), c.isMissingNode() ? null : c.asString(),
        "dummy_method:dummy_uri", a.path("response").asString(null), true)
        && "SHA-256".equals(a.path("algorithm").asString(""));
  }

  // ------------------------------------------------------------------ methods

  private record Err(int code, String message) {}

  private Object handle(String method, JsonNode params) {
    JsonNode p = params == null ? F.objectNode() : params;
    switch (method) {
      case "Shelly.GetDeviceInfo":
        return F.objectNode().put("id", id).put("gen", 2).put("auth_en", password != null);
      case "Shelly.GetStatus":
        return status();
      case "Shelly.GetComponents": {
        int offset = p.path("offset").asInt(0);
        ObjectNode r = F.objectNode();
        ArrayNode list = r.putArray("components");
        for (int i = offset; i < Math.min(components.size(), offset + pageSize); i++) {
          list.add(F.objectNode().put("key", components.get(i)));
        }
        r.put("offset", offset).put("total", components.size());
        return r;
      }
      case "Switch.Set": {
        int sid = p.path("id").asInt(-1);
        if (!switches.containsKey(sid)) {
          return new Err(-105, "Bad id=" + sid);
        }
        boolean was = switches.get(sid);
        switches.put(sid, p.path("on").asBoolean());
        return F.objectNode().put("was_on", was);
      }
      case "Switch.Toggle": {
        int sid = p.path("id").asInt(-1);
        if (!switches.containsKey(sid)) {
          return new Err(-105, "Bad id=" + sid);
        }
        boolean was = switches.get(sid);
        switches.put(sid, !was);
        return F.objectNode().put("was_on", was);
      }
      case "Switch.GetStatus": {
        int sid = p.path("id").asInt(-1);
        if (!switches.containsKey(sid)) {
          return new Err(-105, "Bad id=" + sid);
        }
        return F.objectNode().put("id", sid).put("output", switches.get(sid));
      }
      case "Cover.Open", "Cover.Close", "Cover.Stop", "Cover.GoToPosition": {
        if (p.path("id").asInt(-1) != 0) {
          return new Err(-105, "Bad id=" + p.path("id").asInt(-1));
        }
        return F.nullNode();
      }
      case "Light.Set", "Light.Toggle": {
        if (p.path("id").asInt(-1) != 0) {
          return new Err(-105, "Bad id=" + p.path("id").asInt(-1));
        }
        return F.objectNode().put("was_on", false);
      }
      case "Big.GetStuff", "Big.MakeStuff": {
        int n = p.path("bytes").asInt(1000);
        return F.objectNode().put("text", "x".repeat(n));
      }
      default:
        return new Err(404, "No handler for " + method);
    }
  }

  // ------------------------------------------------------------------ WebSocket

  private final class Ws {
    final Socket socket;
    final OutputStream out;
    volatile boolean closed;
    volatile boolean subscribed;

    Ws(Socket socket, OutputStream out) {
      this.socket = socket;
      this.out = out;
    }

    synchronized void send(String text) {
      byte[] b = text.getBytes(StandardCharsets.UTF_8);
      try {
        out.write(0x81);
        if (b.length < 126) {
          out.write(b.length);
        } else if (b.length < 65536) {
          out.write(126);
          out.write(b.length >> 8);
          out.write(b.length);
        } else {
          out.write(127);
          for (int i = 7; i >= 0; i--) {
            out.write((int) ((long) b.length >> (8 * i)));
          }
        }
        out.write(b);
        out.flush();
      } catch (IOException e) {
        closed = true;
      }
    }

    void kill() {
      closed = true;
      try {
        socket.close();
      } catch (IOException ignored) {
      }
    }
  }

  private void webSocket(Socket s, InputStream in, OutputStream out, Req r) throws IOException {
    String key = r.headers().get("sec-websocket-key");
    String accept = Base64.getEncoder().encodeToString(sha1(key + GUID));
    out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
        + accept + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
    out.flush();
    Ws w = new Ws(s, out);
    sockets.add(w);
    wsOpened.incrementAndGet();
    try {
      while (!w.closed) {
        int b0 = in.read();
        if (b0 < 0) {
          break;
        }
        int b1 = in.read();
        if (b1 < 0) {
          break;
        }
        int opcode = b0 & 0x0f;
        long len = b1 & 0x7f;
        if (len == 126) {
          int hi = in.read();
          int lo = in.read();
          if (hi < 0 || lo < 0) {
            break;
          }
          len = (hi << 8) | lo;
        } else if (len == 127) {
          len = 0;
          for (int i = 0; i < 8 && len >= 0; i++) {
            int next = in.read();
            len = next < 0 ? -1 : (len << 8) | next;
          }
        }
        if (len < 0 || len > MOST_FRAME_BYTES) {
          break; // the stream ended inside the header, or a length no test sends
        }
        byte[] mask = (b1 & 0x80) != 0 ? in.readNBytes(4) : new byte[4];
        byte[] data = in.readNBytes((int) len);
        for (int i = 0; i < data.length; i++) {
          data[i] ^= mask[i % 4];
        }
        if (opcode == 8) {
          w.send(""); // not a proper close frame, but the connection ends right after
          break;
        } else if (opcode == 9) {
          // a pong: the client's library answers pings itself; nothing to do
          continue;
        } else if (opcode == 1) {
          frame(w, new String(data, StandardCharsets.UTF_8));
        }
      }
    } catch (IOException ignored) {
    } finally {
      w.closed = true;
      try {
        s.close();
      } catch (IOException ignored) {
      }
    }
  }

  private void frame(Ws w, String text) {
    JsonNode req = JSON.readTree(text);
    String method = req.path("method").asString("");
    if (wsAnswersNothing) {
      return;
    }
    ObjectNode answer = F.objectNode();
    answer.set("id", req.get("id"));
    answer.put("src", id);
    answer.put("dst", req.path("src").asString("modcron"));
    boolean exempt = method.equals("Shelly.GetDeviceInfo");
    if (password != null && !exempt && !frameAuthOk(req.path("auth"))) {
      wrongSignIns++;
      String message = F.objectNode().put("auth_type", "digest").put("nonce", freshNonce()).put("realm", id)
          .put("algorithm", "SHA-256").toString();
      answer.set("error", F.objectNode().put("code", 401).put("message", message));
      w.send(answer.toString());
      return;
    }
    asked.add(new Asked("ws", method, req.get("params")));
    Object res = handle(method, req.get("params"));
    if (res instanceof JsonNode n) {
      answer.set("result", n);
    } else if (res instanceof Err e) {
      answer.set("error", F.objectNode().put("code", e.code).put("message", e.message));
    }
    if (!exempt) {
      w.subscribed = true; // the first request frame with a source subscribes to notifications
    }
    w.send(answer.toString());
  }

  private static byte[] sha1(String s) {
    try {
      return MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.ISO_8859_1));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  Set<String> componentKeys() {
    return new TreeSet<>(components);
  }
}
