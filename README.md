# Modcron Shelly nodes

Nodes for [Modcron](https://github.com/modcron) that talk to **Shelly devices on your own network, with no cloud**:
they read what a device tells (a switch turned on, a button pushed, a power reading) and tell it what to do (switch,
cover, light, anything else it can do).

**Beta: not yet tried against a real Shelly device.** Its tests run against a stand-in device written from
[Shelly's published documentation](https://shelly-api-docs.shelly.cloud/). Try it on a device you can afford to
switch, and tell us what a real one does differently.

## Which devices

**Gen2 and newer only**: Shelly Plus, Pro, Gen3 and Gen4 devices, which speak Shelly's JSON-RPC interface. **Gen1
devices (Shelly 1, 1PM, 2.5, Dimmer, …) are not supported yet.** A device is asked what generation it is (`/shelly`);
a Gen1 device is refused in words, by the nodes as an error and by Shelly In as an alarm.

The device must be reachable from the Modcron server on its web port (80). The plugin uses plain HTTP and WebSocket on
your network; it uses no Shelly cloud, no MQTT and no webhooks, and nothing on the device needs configuring for it,
except a password if you want one.

## The nodes

| Node | What it does |
|---|---|
| **Shelly In** (trigger) | Starts a flow for each thing the device tells over its WebSocket: a component's status changed, or an event happened. |
| **Shelly Switch** | Turns a switch on or off, toggles it, or turns it on (or off) for some seconds: the device flips it back itself (`Switch.Set` with `toggle_after`). |
| **Shelly Cover** | Opens, closes or stops a cover, or moves it to a position (0 to 100). |
| **Shelly Light** | Turns a light on or off, toggles it, sets its brightness, optionally fading. |
| **Shelly Call** | Calls any method of the device with JSON parameters: `Shelly.GetStatus`, `Sys.SetConfig`, `Script.Start`, anything Shelly's documentation lists. |

All of them use one **Shelly device** service: the device's address (host and port), its password if it has one, and the
time limit for a call. Create one service per device.

### Shelly In

Each Modcron message has:

```json
{
  "device": "shellyplus2pm-aabbccddeeff",
  "kind": "status",
  "component": "switch:0",
  "change": { "id": 0, "output": true, "source": "button" },
  "timestamp": "2026-12-09T08:15:02.113Z",
  "deviceTimestamp": 1631186545.04,
  "catchUp": false
}
```

* `kind` is `status` (the device's `NotifyStatus`, with only what changed in `change`) or `event` (its `NotifyEvent`;
  then `event` names it, such as `single_push`, and `change` is the event).
* `timestamp` is when Modcron received it; `deviceTimestamp` is the device's own, if it sent one.
* **Components** narrows it: `switch:0`, or a type alone (`switch`) for every one of that type. Empty is everything the
  device tells, which includes Wi-Fi, cloud and system changes.
* **If the connection drops**, the node raises an alarm in words ("Not connected to the Shelly device since …"),
  tries again after 1 s, 2 s, 4 s … up to 60 s, and when it is back sends **one Modcron message with the device's whole
  status and `catchUp: true`** (`component` is null; `change` holds every component, narrowed by Components), so a flow
  does not miss what changed meanwhile. No catch-up is sent at the first connection.
* A device that is wrongly set up (Gen1, a password missing or wrong) is tried again only every 5 minutes, so the device
  is not locked out by a loop of wrong passwords.
* A connection with no word from the device for the **silence limit** (60 s) gets a small question; if that too is
  unanswered, the connection is made again.
* If the nodes after it are full, notifications are dropped, counted, and said in the alarm; the node keeps listening.

### The nodes that send

Each writes `{ device, component, method, params, result }` to the result path (default `payload.shelly`).
`result` is what the device answered (for `Switch.Set`, `{"was_on": false}`).

* **A call is sent once.** If the device does not answer in time, or its answer cannot be read, **a call that changes
  something may or may not have been carried out**: the error says so, and the call is never sent again. Check the
  device before sending it again (a Shelly has no way to tell a repeat). Only a 401 (the device says it did nothing) is
  followed by one more send, signed in afresh.
* **Simulate:** a method that only reads (a name starting `Get` or `List`, such as `Shelly.GetStatus`,
  `Switch.GetStatus`, `Shelly.GetDeviceInfo`) is sent. Every other method is not: the result says what would have been
  sent (`simulated: true`, `wouldDo`).
* **Wrong ids in words:** a component id the device does not have is said with the ones it has ("has no switch 5. It
  has switch:0, switch:1."), as is a method it does not have, a wrong or missing password, a device that cannot be
  reached, and a Gen1 device.
* **Sizes:** a reply over 1 MiB is refused in words (and, for a changing call, said to have possibly been carried
  out). The limit test runs Shelly In with a burst of 1,000 notifications and a reply at the limit at once on a 128 MB
  heap.
* Ids, seconds, positions and the method can use `{{path}}` from the Modcron message.

## Password

If the device has a password (set in its web page or with `Shelly.SetAuth`), put it in the service's **Password**: it
is kept as a secret. The plugin signs in with Shelly's SHA-256 digest (the user is always `admin`), only when the device
asks; a device without a password ignores the service's. A wrong password is refused in words and never shown. After many
wrong tries a device makes callers wait (it answers 429).

## Install

Install the plugin from the Modcron catalogue (Plugins), or put the jar in the server's plugins folder. Needs a Modcron
server with Node API 0.7 or newer.

## Build

Java 26 and Maven: `mvn verify`. It compiles against the Modcron [Node API](https://github.com/modcron/modcron-node-api)
and shades in the [plugin kit](https://github.com/modcron/modcron-plugin-kit), relocated under
`com.modcron.nodes.shelly.kit`. Its tests run on Modcron's engine and test harness (`modcron-node-testing`), which are
not public yet, so the tests cannot be run from outside yet.

The words used are in [GLOSSARY.md](GLOSSARY.md); the decisions behind surprising rules are in [docs/adr](docs/adr).

## Licence

Apache License 2.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE). Copyright 2026 Luumo Factory Limited. Contains no
third-party code; Shelly's documentation was read, not copied.
