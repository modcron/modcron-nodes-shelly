// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** What the plugin knows about the names of a Shelly device's methods. */
final class Methods {
  private Methods() {}

  private static final Pattern NAME =
      Pattern.compile("([A-Za-z][A-Za-z0-9_]*)\\.([A-Za-z][A-Za-z0-9_]*)");

  /** True when the text is a method name of the form {@code Component.Method}. */
  static boolean isName(String method) {
    return method != null && NAME.matcher(method).matches();
  }

  /**
   * True for a method that only reads (a name starting {@code Get} or {@code List}, such as
   * {@code Switch.GetStatus}, {@code Shelly.GetDeviceInfo} or {@code Script.List}'s kin). Every
   * other method, and any name this does not recognise, is taken to change something: a
   * simulated run does not send it and a lost answer says it may have been carried out.
   */
  static boolean reads(String method) {
    if (!isName(method)) {
      return false;
    }
    Matcher m = NAME.matcher(method);
    m.matches();
    String name = m.group(2);
    return name.startsWith("Get") || name.equals("List") || name.startsWith("List");
  }

  /** The part before the dot, such as {@code Switch}. */
  static String component(String method) {
    return method.substring(0, method.indexOf('.'));
  }
}
