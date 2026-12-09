// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import com.modcron.node.DraftView;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.Outputs;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import com.modcron.nodes.shelly.ShellyDevice.Settings;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What the nodes that send one method to a device share: reading the service, sending the call
 * once, writing the device's answer into the message, and what a simulated run does (a method
 * that only reads is sent; any other is not, and the result says what would have been sent).
 */
abstract class Controlling<C extends Record> implements ProcessNode<C> {

  /** The method to send, its parameters, and the component it is about (such as {@code switch:0}). */
  record Command(String method, ObjectNode params, String component) {}

  private Rpc rpc;

  /** The service the config names. */
  abstract String device(C config);

  abstract String resultPath(C config);

  /** What to send for this message, from the config. */
  abstract Command command(Message in, NodeHost<C> host) throws NodeError;

  /** Problems with the config that need no message; the shared checks are added by the caller. */
  abstract void check(C config, List<Problem> problems);

  @Override
  public Outputs onMessage(Message in, NodeHost<C> host) throws Exception {
    C c = host.config();
    Command cmd = command(in, host);
    Settings s = ShellyDevice.of(host, device(c));
    ObjectNode out = Support.F.objectNode();
    if (host.simulating() && !Methods.reads(cmd.method())) {
      out.put("simulated", true);
      out.put("device", s.name());
      if (cmd.component() != null) {
        out.put("component", cmd.component());
      }
      out.put("method", cmd.method());
      out.set("params", cmd.params());
      out.put(
          "wouldDo",
          "Would send "
              + cmd.method()
              + " "
              + cmd.params()
              + " to Shelly device "
              + s.name()
              + ". Nothing was sent.");
      return Outputs.to("out", Support.write(in, resultPath(c), out));
    }
    Rpc r = current(host, s);
    JsonNode result = r.call(cmd.method(), cmd.params());
    out.put("device", r.identity().id().isEmpty() ? s.name() : r.identity().id());
    if (cmd.component() != null) {
      out.put("component", cmd.component());
    }
    out.put("method", cmd.method());
    out.set("params", cmd.params());
    out.set("result", result);
    return Outputs.to("out", Support.write(in, resultPath(c), out));
  }

  /** The client for these settings; a password changed on the running service is used at once. */
  private synchronized Rpc current(NodeHost<C> host, Settings s) {
    if (rpc == null || !rpc.settings().equals(s)) {
      if (rpc != null) {
        rpc.close();
      }
      rpc = Rpc.open(host, s, null);
    }
    return rpc;
  }

  @Override
  public synchronized void stop(NodeHost<C> host) {
    if (rpc != null) {
      rpc.close();
      rpc = null;
    }
  }

  @Override
  public List<Problem> validate(C config, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    check(config, problems);
    return problems;
  }
}
