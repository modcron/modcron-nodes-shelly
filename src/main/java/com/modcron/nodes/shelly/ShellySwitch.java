// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Problem;
import java.util.List;
import tools.jackson.databind.node.ObjectNode;

/** Shelly Switch: turns a switch (relay) of a Shelly device on or off, or toggles it. */
@NodeType(
    id = "shelly-switch",
    name = "Shelly Switch",
    category = "shelly",
    icon = "toggle-right",
    simulateSafe = true,
    description =
        "Turns a switch (a relay output) of a Shelly device on, off, or toggles it, or turns it on"
            + " (or off) for a number of seconds, after which the device itself flips it back"
            + " (Switch.Set with toggle_after). The device's answer, with whether the switch was on"
            + " before, is written to the result path."
            + Help.SAFETY
            + Help.NOT_TRIED)
public class ShellySwitch extends Controlling<ShellySwitch.Config> {

  static final String ON = "on";
  static final String OFF = "off";
  static final String TOGGLE = "toggle";
  static final String ON_FOR = "on for seconds";
  static final String OFF_FOR = "off for seconds";

  public record Config(
      @Field(
              label = "Device",
              kind = FieldKind.SERVICE,
              serviceType = "shelly-device",
              required = true,
              help = Help.DEVICE)
          String device,
      @Field(
              label = "Switch id",
              templates = true,
              defaultValue = "\"0\"",
              help = "Which switch of the device. " + Help.COMPONENT_ID)
          String id,
      @Field(
              label = "Operation",
              kind = FieldKind.SELECT,
              required = true,
              options = {ON, OFF, TOGGLE, ON_FOR, OFF_FOR},
              defaultValue = "\"" + ON + "\"",
              help =
                  "on or off: set the switch. toggle: flip it. on for seconds: turn it on and let"
                      + " the device turn it off after the seconds below. off for seconds: the"
                      + " reverse.")
          String operation,
      @Field(
              label = "Seconds",
              templates = true,
              showWhen = "operation=" + ON_FOR + "|" + OFF_FOR,
              help =
                  "How long until the device flips the switch back, in seconds (more than 0,"
                      + " decimals allowed). The device keeps the time, so it holds even if Modcron"
                      + " is stopped meanwhile. May use {{path}}.")
          String seconds,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"" + Support.RESULT_PATH + "\"",
              help = Help.RESULT_PATH)
          String resultPath) {}

  @Override
  String device(Config c) {
    return c.device();
  }

  @Override
  String resultPath(Config c) {
    return c.resultPath();
  }

  @Override
  Command command(Message in, NodeHost<Config> host) throws NodeError {
    Config c = host.config();
    String op = Support.blank(c.operation()) ? ON : c.operation();
    int id = Support.wholeNumber(c.id(), in, "switch id", 0, 100000);
    ObjectNode p = Support.F.objectNode();
    p.put("id", id);
    String component = "switch:" + id;
    switch (op) {
      case ON -> p.put("on", true);
      case OFF -> p.put("on", false);
      case TOGGLE -> {
        return new Command("Switch.Toggle", p, component);
      }
      case ON_FOR, OFF_FOR -> {
        p.put("on", op.equals(ON_FOR));
        p.put("toggle_after", Support.number(c.seconds(), in, "seconds", 0.001, Double.MAX_VALUE));
      }
      default -> throw new NodeError("Unknown operation '" + op + "'");
    }
    return new Command("Switch.Set", p, component);
  }

  @Override
  void check(Config c, List<Problem> problems) {
    Support.checkTemplate("id", c.id(), problems);
    Support.checkTemplate("seconds", c.seconds(), problems);
    Support.checkResultPath(c.resultPath(), problems);
    String op = c.operation();
    if ((ON_FOR.equals(op) || OFF_FOR.equals(op)) && Support.blank(c.seconds())) {
      problems.add(Problem.error("seconds", "Give the seconds until the switch is flipped back."));
    }
    if (!Support.blank(c.seconds()) && !Support.templated(c.seconds())) {
      try {
        if (Double.parseDouble(c.seconds().strip()) <= 0) {
          problems.add(Problem.error("seconds", "Seconds must be more than 0."));
        }
      } catch (NumberFormatException e) {
        problems.add(Problem.error("seconds", "Seconds must be a number."));
      }
    }
  }
}
