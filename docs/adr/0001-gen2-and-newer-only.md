# 0001 Gen2 and newer devices only; Gen1 is refused in words
**Status:** Accepted for now (v1)

**Context:** Shelly has two incompatible local interfaces. Gen2 and newer (Plus, Pro, Gen3, Gen4) speak JSON-RPC over
HTTP and WebSocket, with components, notifications and SHA-256 digest sign-in. Gen1 has a different HTTP API
(`/relay/0?turn=on`) with its own sign-in and its own way of reporting changes (CoIoT, webhooks).

**Decision:** The plugin speaks the Gen2+ interface only. Every use of a device first asks `/shelly`, which needs no
password and tells the generation; a device that answers as Gen1 is refused in words ("answers as a Gen1 device … Gen1 is
not supported"), by the nodes as an error and by Shelly In as an alarm. Rejected: guessing from errors (a Gen1 device
answers `/rpc` with a 404 that says little); half-supporting Gen1 (two interfaces with different semantics behind one
node, tested against a stand-in only).

**Consequences:** Gen1 owners cannot use these nodes yet. A later version may add Gen1 as separate nodes or a separate
service type, since it shares none of the wire format.
