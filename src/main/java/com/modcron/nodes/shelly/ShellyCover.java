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

/** Shelly Cover: opens, closes or stops a cover (roller shutter, blind, garage door), or moves it to a position. */
@NodeType(
    id = "shelly-cover",
    name = "Shelly Cover",
    category = "shelly",
    icon = "blinds",
    simulateSafe = true,
    description =
        "Opens, closes or stops a cover (a roller shutter, blind or awning) of a Shelly device, or"
            + " moves it to a position from 0 (closed) to 100 (fully open). Going to a position"
            + " works only on a calibrated cover. The device's answer is written to the result"
            + " path."
            + Help.SAFETY
            + Help.NOT_TRIED)
public class ShellyCover extends Controlling<ShellyCover.Config> {

  static final String OPEN = "open";
  static final String CLOSE = "close";
  static final String STOP = "stop";
  static final String GO_TO = "go to position";

  public record Config(
      @Field(
              label = "Device",
              kind = FieldKind.SERVICE,
              serviceType = "shelly-device",
              required = true,
              help = Help.DEVICE)
          String device,
      @Field(
              label = "Cover id",
              templates = true,
              defaultValue = "\"0\"",
              help = "Which cover of the device. " + Help.COMPONENT_ID)
          String id,
      @Field(
              label = "Operation",
              kind = FieldKind.SELECT,
              required = true,
              options = {OPEN, CLOSE, STOP, GO_TO},
              defaultValue = "\"" + OPEN + "\"",
              help =
                  "open or close: move the cover all the way (or for the seconds below). stop:"
                      + " stop it where it is. go to position: move it to the position below.")
          String operation,
      @Field(
              label = "Position (%)",
              templates = true,
              showWhen = "operation=" + GO_TO,
              help =
                  "Where to move the cover, 0 to 100 percent (100 is fully open). The cover must be"
                      + " calibrated on the device. May use {{path}}.")
          String position,
      @Field(
              label = "Move for (seconds)",
              templates = true,
              showWhen = "operation=" + OPEN + "|" + CLOSE,
              help =
                  "Optional. Move for this many seconds instead of all the way (0.1 or more). Empty:"
                      + " all the way. May use {{path}}.")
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
    String op = Support.blank(c.operation()) ? OPEN : c.operation();
    int id = Support.wholeNumber(c.id(), in, "cover id", 0, 100000);
    ObjectNode p = Support.F.objectNode();
    p.put("id", id);
    String component = "cover:" + id;
    switch (op) {
      case OPEN, CLOSE -> {
        if (!Support.text(c.seconds(), in).isEmpty()) {
          p.put("duration", Support.number(c.seconds(), in, "seconds to move", 0.1, Double.MAX_VALUE));
        }
        return new Command(op.equals(OPEN) ? "Cover.Open" : "Cover.Close", p, component);
      }
      case STOP -> {
        return new Command("Cover.Stop", p, component);
      }
      case GO_TO -> {
        p.put("pos", Support.wholeNumber(c.position(), in, "position", 0, 100));
        return new Command("Cover.GoToPosition", p, component);
      }
      default -> throw new NodeError("Unknown operation '" + op + "'");
    }
  }

  @Override
  void check(Config c, List<Problem> problems) {
    Support.checkTemplate("id", c.id(), problems);
    Support.checkTemplate("position", c.position(), problems);
    Support.checkTemplate("seconds", c.seconds(), problems);
    Support.checkResultPath(c.resultPath(), problems);
    if (GO_TO.equals(c.operation()) && Support.blank(c.position())) {
      problems.add(Problem.error("position", "Give the position to move the cover to, 0 to 100."));
    }
  }
}
