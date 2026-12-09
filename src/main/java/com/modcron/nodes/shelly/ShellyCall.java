// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Shelly Call: any method of a Shelly device with JSON parameters, for everything the other Shelly nodes do not do. */
@NodeType(
    id = "shelly-call",
    name = "Shelly Call",
    category = "shelly",
    icon = "api",
    simulateSafe = true,
    description =
        "Calls any method of a Shelly device, such as Shelly.GetStatus, Switch.GetStatus,"
            + " Sys.SetConfig or Script.Start, with JSON parameters, and writes the device's"
            + " result to the result path. For everything the Shelly Switch, Cover and Light nodes"
            + " do not do. Methods that only read (a name starting Get or List) are sent even when"
            + " simulated; every other method is taken to change something, and a simulated run"
            + " only says what it would send. A reply over 1 MiB is refused in words."
            + Help.SAFETY
            + Help.NOT_TRIED)
public class ShellyCall extends Controlling<ShellyCall.Config> {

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
              label = "Method",
              required = true,
              templates = true,
              defaultValue = "\"Shelly.GetStatus\"",
              help =
                  "The method to call, such as Shelly.GetStatus or Switch.GetStatus (Component."
                      + "Method; Shelly's documentation lists them, and Shelly.ListMethods asks"
                      + " the device). May use {{path}}.")
          String method,
      @Field(
              label = "Parameters",
              kind = FieldKind.MULTILINE,
              templates = true,
              help =
                  "Optional. The method's parameters as a JSON object, such as {\"id\": 0}. May"
                      + " use {{path}}, which puts the value in as text: for a number or a whole"
                      + " object use 'Parameters from' instead.")
          String params,
      @Field(
              label = "Parameters from",
              kind = FieldKind.PATH,
              help =
                  "Optional. A path in the Modcron message whose value (a JSON object) is the"
                      + " parameters, such as payload.params. When it is set it is used instead of"
                      + " Parameters.")
          String paramsFrom,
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
    String method = Support.text(c.method(), in);
    if (method.isEmpty()) {
      throw new NodeError("There is no method to call (" + c.method() + " is empty)");
    }
    if (!Methods.isName(method)) {
      throw new NodeError(
          "'"
              + Support.cut(method, 60)
              + "' is not a method name: a Shelly method is written Component.Method, such as"
              + " Switch.GetStatus");
    }
    ObjectNode params = Support.F.objectNode();
    if (!Support.blank(c.paramsFrom())) {
      JsonNode v;
      try {
        v = Path.parse(c.paramsFrom().strip()).read(in);
      } catch (IllegalArgumentException e) {
        throw new NodeError("Bad path in Parameters from: " + e.getMessage(), e);
      }
      if (v == null || v.isNull() || v.isMissingNode()) {
        throw new NodeError("There are no parameters at " + c.paramsFrom().strip() + " in the message");
      }
      if (!v.isObject()) {
        throw new NodeError("The value at " + c.paramsFrom().strip() + " must be a JSON object");
      }
      params = (ObjectNode) v.deepCopy();
    } else {
      String text = Support.text(c.params(), in);
      if (!text.isEmpty()) {
        JsonNode v;
        try {
          v = JSON.readTree(text);
        } catch (RuntimeException e) {
          throw new NodeError(
              "The parameters are not a JSON object once filled in: "
                  + Support.cut(String.valueOf(e.getMessage()).lines().findFirst().orElse(""), 160));
        }
        if (!v.isObject()) {
          throw new NodeError("The parameters must be a JSON object, such as {\"id\": 0}");
        }
        params = (ObjectNode) v;
      }
    }
    String component = null;
    if (params.has("id") && params.get("id").isIntegralNumber() && !Methods.component(method).equals("Shelly")) {
      component = Methods.component(method).toLowerCase() + ":" + params.get("id").asInt();
    }
    return new Command(method, params, component);
  }

  @Override
  void check(Config c, List<Problem> problems) {
    Support.checkTemplate("method", c.method(), problems);
    Support.checkTemplate("params", c.params(), problems);
    Support.checkResultPath(c.resultPath(), problems);
    if (!Support.blank(c.paramsFrom()) && !Path.isValid(c.paramsFrom().strip())) {
      problems.add(Problem.error("paramsFrom", "Not a valid path."));
    }
    String m = c.method();
    if (Support.blank(m)) {
      problems.add(Problem.error("method", "Give the method to call, such as Shelly.GetStatus."));
    } else if (!Support.templated(m) && !Methods.isName(m.strip())) {
      problems.add(
          Problem.error(
              "method",
              "A Shelly method is written Component.Method, such as Switch.GetStatus."));
    }
    String p = c.params();
    if (!Support.blank(p) && !Support.templated(p)) {
      try {
        if (!JSON.readTree(p).isObject()) {
          problems.add(Problem.error("params", "The parameters must be a JSON object."));
        }
      } catch (RuntimeException e) {
        problems.add(Problem.error("params", "The parameters are not valid JSON."));
      }
    }
  }
}
