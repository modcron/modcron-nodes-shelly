// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import com.modcron.testing.NodeHarness;
import java.util.HashMap;
import java.util.Map;

/** Test helpers: a harness for a Shelly node with the service "dev" pointing at a stand-in device. */
final class Dev {
  private Dev() {}

  static ShellyDevice service(StandInShelly s, String password, int seconds) {
    return new ShellyDevice(s.host(), s.port(), password, seconds);
  }

  static NodeHarness.Builder node(Class<?> type, StandInShelly s, String password, Map<String, ?> config) {
    Map<String, Object> c = new HashMap<>(config);
    c.putIfAbsent("device", "dev");
    return NodeHarness.of(type).config(c).service("dev", service(s, password, 3));
  }

  static NodeHarness.Builder node(Class<?> type, StandInShelly s, Map<String, ?> config) {
    return node(type, s, null, config);
  }
}
