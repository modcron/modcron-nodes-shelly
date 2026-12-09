// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/** Small helpers the Shelly nodes share. */
final class Support {
  private Support() {}

  static final JsonNodeFactory F = JsonNodeFactory.instance;

  /** Where the result goes when no result path is set. */
  static final String RESULT_PATH = "payload.shelly";

  static boolean blank(String s) {
    return s == null || s.isBlank();
  }

  /** Renders {{path}} in a field and trims it; null and blank give "". */
  static String text(String template, Message in) throws NodeError {
    if (blank(template)) {
      return "";
    }
    try {
      return Path.render(template, in).strip();
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad path in a field: " + e.getMessage(), e);
    }
  }

  /** A whole number from a field, such as a component id; {@code what} names it in the error. */
  static int wholeNumber(String template, Message in, String what, int least, int most)
      throws NodeError {
    String t = text(template, in);
    if (t.isEmpty()) {
      throw new NodeError("There is no " + what + (blank(template) ? "" : " (" + template.strip() + " is empty)"));
    }
    long n;
    try {
      n = Long.parseLong(t);
    } catch (NumberFormatException e) {
      throw new NodeError("The " + what + " must be a whole number, not '" + cut(t, 40) + "'");
    }
    if (n < least || n > most) {
      throw new NodeError("The " + what + " must be " + least + " to " + most + ", not " + n);
    }
    return (int) n;
  }

  /** A number (decimals allowed) from a field; {@code what} names it in the error. */
  static double number(String template, Message in, String what, double least, double most)
      throws NodeError {
    String t = text(template, in);
    if (t.isEmpty()) {
      throw new NodeError("There is no " + what + (blank(template) ? "" : " (" + template.strip() + " is empty)"));
    }
    double n;
    try {
      n = Double.parseDouble(t);
    } catch (NumberFormatException e) {
      throw new NodeError("The " + what + " must be a number, not '" + cut(t, 40) + "'");
    }
    if (Double.isNaN(n) || Double.isInfinite(n) || n < least || n > most) {
      throw new NodeError("The " + what + " must be " + trim(least) + " to " + trim(most) + ", not " + t);
    }
    return n;
  }

  /** A whole-valued double without ".0". */
  static String trim(double d) {
    return d == Math.rint(d) && Math.abs(d) < 1e15 ? String.valueOf((long) d) : String.valueOf(d);
  }

  /** Writes a result at the result path ({@code payload.shelly} when none is set). */
  static Message write(Message in, String resultPath, JsonNode result) throws NodeError {
    try {
      return Path.parse(blank(resultPath) ? RESULT_PATH : resultPath.strip()).write(in, result);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Cannot write the result: " + e.getMessage(), e);
    }
  }

  /** Checks a result path field: a valid path under payload. */
  static void checkResultPath(String resultPath, List<Problem> problems) {
    if (blank(resultPath)) {
      return;
    }
    if (!Path.isValid(resultPath.strip())) {
      problems.add(Problem.error("resultPath", "Not a valid path."));
    } else if (!Path.parse(resultPath.strip()).root().equals("payload")) {
      problems.add(Problem.error("resultPath", "The result can only be written under payload."));
    }
  }

  /** Checks the {{path}}s in a field. */
  static void checkTemplate(String field, String value, List<Problem> problems) {
    if (blank(value)) {
      return;
    }
    try {
      for (String p : Path.templatePaths(value)) {
        if (!Path.isValid(p)) {
          problems.add(Problem.error(field, "Not a valid path: {{" + p + "}}"));
        }
      }
    } catch (IllegalArgumentException e) {
      problems.add(Problem.error(field, e.getMessage()));
    }
  }

  /** True when a field's text holds a template, so it can only be checked per message. */
  static boolean templated(String value) {
    return value != null && value.contains("{{");
  }

  /** A text cut to at most {@code chars} characters, for quoting a value in an error. */
  static String cut(String text, int chars) {
    if (text.length() <= chars) {
      return text;
    }
    int end = chars;
    if (Character.isHighSurrogate(text.charAt(end - 1))) {
      end--;
    }
    return text.substring(0, end) + "…";
  }
}
