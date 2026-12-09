// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.shelly;

/** Help texts the Shelly node types share. */
final class Help {
  private Help() {}

  static final String DEVICE =
      "The Shelly device to talk to. Create a Shelly device service under Services: it holds the"
          + " device's address and its password, if it has one. Gen2 and newer devices only (Plus,"
          + " Pro, Gen3, Gen4); a Gen1 device is refused in words.";

  static final String RESULT_PATH =
      "Where the answer is written in the Modcron message: the device, the component, the method"
          + " and parameters sent, and the device's result. Default payload.shelly.";

  static final String COMPONENT_ID =
      "The id of the component on the device, counting from 0 (switch:0 is id 0). May use"
          + " {{path}}. If the device has no such id, the error names the ids it has.";

  static final String NOT_TRIED =
      " Not yet tried against a real Shelly device: its tests run against a stand-in built from"
          + " Shelly's published documentation.";

  static final String SAFETY =
      " The call is sent once. If the device does not answer in time, or the answer cannot be"
          + " read, the call may or may not have been carried out: the error says so and it is"
          + " never sent again, so check the device before sending it again. When simulated,"
          + " nothing is sent to the device: the result says what would have been sent.";
}
