# Glossary

The words the Shelly plugin uses in its code, help texts, errors and docs. Modcron's own words (node, trigger, flow,
service, alarm, simulated, working memory) mean what the Modcron Node API says they mean. The plugin kit's words (saved
place, outage, no resend once sent, answer cap, try) mean what the
[plugin kit's glossary](https://github.com/modcron/modcron-plugin-kit/blob/main/GLOSSARY.md) says. Shelly's own words
follow [Shelly's documentation](https://shelly-api-docs.shelly.cloud/).

**Call** — One method sent to a device, with its parameters, and the device's answer. A call is sent once. _Avoid_:
request (for the whole), RPC (in texts people read).

**Catch-up** — The device's whole status, sent once as one Modcron message with `catchUp: true` after Shelly In has
reconnected, so a flow sees what changed while the connection was down. Not sent at the first connection. _Avoid_:
resync, initial state.

**Changing call** — A call that may change something on the device: every method whose name does not start with `Get`
or `List`, and any name the plugin does not recognise. Never sent when simulated; never sent again once it may have
reached the device. _Avoid_: write, command (for the category).

**Component** — A part of a device with its own status and methods: a switch, a cover, a light, an input, and the
device's own `sys`, `wifi` and `cloud`. Named by its **key**, such as `switch:0`. _Avoid_: channel, output (for the
Shelly's switch).

**Component id** — The number after the colon in a component's key, counting from 0 (`switch:0` has id 0). A call for
an id the device does not have is refused in words naming the ids it has. _Avoid_: index, channel number.

**Device** — One Shelly device, held by a Shelly device service (`shelly-device`): its address, password and time limit.
Nodes name the service. _Avoid_: Shelly (alone, for the thing), unit, gadget.

**Event** — Something that happened on a device that is not a status, such as a button push (`single_push`). Arrives as
a `NotifyEvent`; Shelly In makes one Modcron message of each. _Avoid_: trigger (for the event itself).

**Generation** — Which family a Shelly device is. Gen2 and newer (Plus, Pro, Gen3, Gen4) speak the JSON-RPC interface
this plugin uses; Gen1 does not, and is refused in words (`/shelly` tells the generation). _Avoid_: version, series.

**Method** — The name of something a device can do, written `Component.Method`, such as `Switch.Set` or
`Shelly.GetStatus`. A **reading call** is one whose name starts `Get` or `List`: it is sent even when simulated, and a
lost answer to it can be sent again. _Avoid_: command, endpoint, function.

**Notification** — What a device tells over its WebSocket without being asked: a `NotifyStatus` (a component's status
changed) or a `NotifyEvent`. _Avoid_: push, webhook (a webhook is the device calling a URL; this plugin does not use
them).

**Password** — The one password set on a device (its user is always `admin`). Used for the device's digest sign-in
(SHA-256), only when the device asks. Held in the service as a secret; never in an error, log line, alarm or message.
_Avoid_: key, token.

**Silence limit** — How long Shelly In waits for a word from the device before it asks a small question, and then again
before it takes the connection to be dead and makes it again.

**Status** — What a component is now (a switch's `output`, a light's `brightness`). A `NotifyStatus` carries only what
changed. _Avoid_: state.

**Time limit** — How long a call waits for the device to answer, set on the service (default 10 s).
