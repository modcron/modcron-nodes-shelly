// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.ServiceType;
import com.modcron.node.ServiceView;

/**
 * The service type {@code shelly-device}: one Shelly device on the local network, where it is,
 * the password (if one is set on the device) and how long to wait for it.
 */
@ServiceType(
    id = "shelly-device",
    name = "Shelly device",
    icon = "bulb",
    description =
        "One Shelly device (Gen2 or newer: Plus, Pro, Gen3, Gen4) on your own network, reached"
            + " directly, with no cloud. Holds its address, its password if one is set on the"
            + " device, and how long to wait for it. Gen1 devices are not supported. Not yet tried"
            + " against a real device: the plugin's tests run against a stand-in.")
public record ShellyDevice(
    @Field(
            label = "Host",
            required = true,
            help =
                "The device's IP address or host name on your network, for example 192.168.1.50 or"
                    + " shellyplus1-a8032abe54dc.local. Put no http://, port or path in it.")
        String host,
    @Field(
            label = "Port",
            kind = FieldKind.NUMBER,
            defaultValue = "80",
            help = "The device's web port. Shelly devices use 80.")
        Integer port,
    @Field(
            label = "Password",
            kind = FieldKind.SECRET,
            help =
                "The password set on the device (its user is always admin). Kept in the secrets"
                    + " store; never shown again and never written to a log line, an alarm, an"
                    + " error or a message. Leave empty if the device has no password. Used only"
                    + " when the device asks for one.")
        String password,
    @Field(
            label = "Time limit (seconds)",
            kind = FieldKind.NUMBER,
            defaultValue = "10",
            help =
                "How long to wait for the device to answer one call (1 to 120). A call that"
                    + " changes something and gets no answer in time may or may not have been"
                    + " carried out, and is never sent again.")
        Integer timeoutSeconds) {

  static final int DEFAULT_PORT = 80;
  static final int DEFAULT_TIMEOUT_SECONDS = 10;

  /** What a node needs of the service, with defaults filled in and checked. */
  record Settings(String host, int port, String password, int timeoutSeconds) {
    /** The device's address for the plugin's HTTP client, such as {@code http://192.168.1.50:80}. */
    String base() {
      String h = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
      return "http://" + h + ":" + port;
    }

    /** The device's WebSocket address for notifications. */
    String webSocket() {
      return "ws" + base().substring("http".length()) + "/rpc";
    }

    /** How the device is named in words: its host. */
    String name() {
      return host;
    }

    boolean hasPassword() {
      return password != null && !password.isEmpty();
    }

    @Override
    public String toString() {
      return "Shelly device " + host + ":" + port;
    }
  }

  /** The settings this service describes, with its defaults filled in and checked. */
  Settings settings() throws NodeError {
    String h = host == null ? "" : host.strip();
    if (h.isEmpty()) {
      throw new NodeError("The Shelly device service has no Host.");
    }
    if (h.contains("/") || h.contains("@") || h.contains("?") || h.contains("#") || h.contains(" ")
        || h.toLowerCase().startsWith("http")) {
      throw new NodeError(
          "The Shelly device service's Host is an address or host name only, such as"
              + " 192.168.1.50: no http://, user, path or port.");
    }
    int p = port == null ? DEFAULT_PORT : port;
    if (p < 1 || p > 65535) {
      throw new NodeError("The Shelly device service's Port is 1 to 65535.");
    }
    int t = timeoutSeconds == null ? DEFAULT_TIMEOUT_SECONDS : timeoutSeconds;
    if (t < 1 || t > 120) {
      throw new NodeError("The Shelly device service's Time limit is 1 to 120 seconds.");
    }
    return new Settings(h, p, password == null ? "" : password, t);
  }

  /** The service a node names, with its settings. */
  static Settings of(NodeHost<?> host, String name) throws NodeError {
    if (name == null || name.isBlank()) {
      throw new NodeError("Choose a Shelly device service.");
    }
    ShellyDevice s = host.service(name.strip(), ShellyDevice.class);
    if (s == null) {
      throw new NodeError("The service " + name.strip() + " has no settings.");
    }
    return s.settings();
  }

  /** The settings of the service a config names, for the draft check; null when unusable. */
  static Settings of(ServiceView services, String name) {
    if (name == null || name.isBlank()) {
      return null;
    }
    ShellyDevice s = services.service(name.strip(), ShellyDevice.class);
    if (s == null) {
      return null;
    }
    try {
      return s.settings();
    } catch (NodeError e) {
      return null;
    }
  }
}
