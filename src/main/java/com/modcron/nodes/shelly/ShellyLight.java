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

/** Shelly Light: turns a dimmable light of a Shelly device on or off and sets its brightness. */
@NodeType(
    id = "shelly-light",
    name = "Shelly Light",
    category = "shelly",
    icon = "bulb",
    simulateSafe = true,
    description =
        "Turns a light (a dimmer or LED output) of a Shelly device on or off, toggles it, or sets"
            + " its brightness from 0 to 100 percent, optionally fading over some seconds. The"
            + " device's answer is written to the result path."
            + Help.SAFETY
            + Help.NOT_TRIED)
public class ShellyLight extends Controlling<ShellyLight.Config> {

  static final String ON = "on";
  static final String OFF = "off";
  static final String TOGGLE = "toggle";
  static final String BRIGHTNESS = "set brightness";

  public record Config(
      @Field(
              label = "Device",
              kind = FieldKind.SERVICE,
              serviceType = "shelly-device",
              required = true,
              help = Help.DEVICE)
          String device,
      @Field(
              label = "Light id",
              templates = true,
              defaultValue = "\"0\"",
              help = "Which light of the device. " + Help.COMPONENT_ID)
          String id,
      @Field(
              label = "Operation",
              kind = FieldKind.SELECT,
              required = true,
              options = {ON, OFF, TOGGLE, BRIGHTNESS},
              defaultValue = "\"" + ON + "\"",
              help =
                  "on or off: set the light (on can set the brightness too). toggle: flip it. set"
                      + " brightness: change the brightness and leave the light as it is.")
          String operation,
      @Field(
              label = "Brightness (%)",
              templates = true,
              showWhen = "operation=" + ON + "|" + BRIGHTNESS,
              help =
                  "0 to 100 percent. Required for set brightness; for on, optional (empty: the"
                      + " device's last brightness). May use {{path}}.")
          String brightness,
      @Field(
              label = "Fade (seconds)",
              templates = true,
              showWhen = "operation=" + ON + "|" + OFF + "|" + BRIGHTNESS,
              help =
                  "Optional. Take this many seconds to get there instead of changing at once. May"
                      + " use {{path}}.")
          String fadeSeconds,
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
    int id = Support.wholeNumber(c.id(), in, "light id", 0, 100000);
    ObjectNode p = Support.F.objectNode();
    p.put("id", id);
    String component = "light:" + id;
    if (op.equals(TOGGLE)) {
      return new Command("Light.Toggle", p, component);
    }
    switch (op) {
      case ON -> p.put("on", true);
      case OFF -> p.put("on", false);
      case BRIGHTNESS -> {
        if (Support.text(c.brightness(), in).isEmpty()) {
          throw new NodeError("There is no brightness (" + c.brightness() + " is empty)");
        }
      }
      default -> throw new NodeError("Unknown operation '" + op + "'");
    }
    if (!op.equals(OFF) && !Support.text(c.brightness(), in).isEmpty()) {
      p.put("brightness", Support.wholeNumber(c.brightness(), in, "brightness", 0, 100));
    }
    if (!Support.text(c.fadeSeconds(), in).isEmpty()) {
      p.put("transition_duration", Support.number(c.fadeSeconds(), in, "fade seconds", 0, Double.MAX_VALUE));
    }
    return new Command("Light.Set", p, component);
  }

  @Override
  void check(Config c, List<Problem> problems) {
    Support.checkTemplate("id", c.id(), problems);
    Support.checkTemplate("brightness", c.brightness(), problems);
    Support.checkTemplate("fadeSeconds", c.fadeSeconds(), problems);
    Support.checkResultPath(c.resultPath(), problems);
    if (BRIGHTNESS.equals(c.operation()) && Support.blank(c.brightness())) {
      problems.add(Problem.error("brightness", "Give the brightness to set, 0 to 100."));
    }
  }
}
