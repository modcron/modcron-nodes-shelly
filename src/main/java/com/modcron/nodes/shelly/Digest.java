// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Digest sign-in to a Shelly device (SHA-256, as Shelly's documentation describes it: RFC 7616
 * with the user always {@code admin}). Holds the device's last challenge and counts requests on
 * its nonce. One instance per connection to a device; not shared between threads without the
 * caller's lock.
 */
final class Digest {
  static final String USER = "admin";
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final Pattern PAIR = Pattern.compile("(\\w+)=(?:\"([^\"]*)\"|([^,\\s]*))");
  private static final JsonMapper JSON = JsonMapper.builder().build();

  /**
   * What the device asked: its realm, a nonce (text, or a number on firmware before 2.0, kept as
   * the device wrote it) and the algorithm it names.
   */
  record Challenge(String realm, JsonNode nonce, String algorithm, boolean stale) {
    String nonceText() {
      return nonce.isString() ? nonce.asString() : nonce.toString();
    }
  }

  private final String password;
  private Challenge challenge;
  private long count;

  Digest(String password) {
    this.password = password;
  }

  /** Reads a {@code WWW-Authenticate} header; null if it is not a digest challenge. */
  static Challenge fromHeader(String header) {
    if (header == null || !header.regionMatches(true, 0, "Digest", 0, 6)) {
      return null;
    }
    Map<String, String> p = new LinkedHashMap<>();
    Matcher m = PAIR.matcher(header.substring(6));
    while (m.find()) {
      p.put(m.group(1).toLowerCase(), m.group(2) != null ? m.group(2) : m.group(3));
    }
    String nonce = p.get("nonce");
    if (nonce == null || p.get("realm") == null) {
      return null;
    }
    return new Challenge(
        p.get("realm"),
        Support.F.stringNode(nonce),
        p.getOrDefault("algorithm", "SHA-256"),
        "true".equalsIgnoreCase(p.get("stale")));
  }

  /**
   * Reads the challenge in a 401 error frame's message (a JSON text with {@code nonce}, {@code
   * realm} and {@code algorithm}); null if it is not one.
   */
  static Challenge fromMessage(String message) {
    if (message == null) {
      return null;
    }
    try {
      JsonNode j = JSON.readTree(message);
      if (!j.isObject() || !j.has("nonce") || !j.has("realm")) {
        return null;
      }
      return new Challenge(
          j.path("realm").asString(""),
          j.get("nonce"),
          j.path("algorithm").asString("SHA-256"),
          j.path("stale").asBoolean(false));
    } catch (RuntimeException e) {
      return null;
    }
  }

  boolean hasChallenge() {
    return challenge != null;
  }

  void use(Challenge c) {
    this.challenge = c;
    this.count = 0;
  }

  void forget() {
    this.challenge = null;
    this.count = 0;
  }

  /** The algorithm the device named, if it is not the one supported (SHA-256); else null. */
  String unsupportedAlgorithm() {
    return challenge != null && !"SHA-256".equalsIgnoreCase(challenge.algorithm())
        ? challenge.algorithm()
        : null;
  }

  /** The {@code Authorization} header for one HTTP request. Counts it on the nonce. */
  String header(String method, String uri) {
    Challenge c = require();
    String nc = nextCount();
    String cnonce = HexFormat.of().formatHex(randomBytes(8));
    String response = response(c, nc, cnonce, method + ":" + uri);
    return "Digest username=\""
        + USER
        + "\", realm=\""
        + c.realm()
        + "\", nonce=\""
        + c.nonceText()
        + "\", uri=\""
        + uri
        + "\", algorithm=SHA-256, qop=auth, nc="
        + nc
        + ", cnonce=\""
        + cnonce
        + "\", response=\""
        + response
        + "\"";
  }

  /** The {@code auth} object for one WebSocket request frame. Counts it on the nonce. */
  ObjectNode frame() {
    Challenge c = require();
    String nc = nextCount();
    long cnonce = 1 + RANDOM.nextInt(Integer.MAX_VALUE - 1);
    String response = response(c, nc, Long.toString(cnonce), "dummy_method:dummy_uri");
    ObjectNode a = Support.F.objectNode();
    a.put("realm", c.realm());
    a.put("username", USER);
    a.set("nonce", c.nonce());
    a.put("cnonce", cnonce);
    a.put("nc", nc);
    a.put("response", response);
    a.put("algorithm", "SHA-256");
    return a;
  }

  private Challenge require() {
    if (challenge == null) {
      throw new IllegalStateException("No challenge from the device yet");
    }
    return challenge;
  }

  private String nextCount() {
    return String.format("%08x", ++count);
  }

  private String response(Challenge c, String nc, String cnonce, String methodAndUri) {
    String ha1 = sha256(USER + ":" + c.realm() + ":" + password);
    String ha2 = sha256(methodAndUri);
    return sha256(ha1 + ":" + c.nonceText() + ":" + nc + ":" + cnonce + ":auth:" + ha2);
  }

  static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is missing from this Java", e);
    }
  }

  private static byte[] randomBytes(int n) {
    byte[] b = new byte[n];
    RANDOM.nextBytes(b);
    return b;
  }
}
