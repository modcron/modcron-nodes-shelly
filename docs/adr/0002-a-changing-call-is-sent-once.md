# 0002 A call that changes something is sent once
**Status:** Accepted

**Context:** A Shelly device has no idempotency key. A `Switch.Toggle` whose answer is lost may have flipped the relay
or not; sending it again may flip it back. Opening a cover or starting a timer have the same problem.

**Decision:** Calls are `POST /rpc` through the kit's `KitHttp`, which never sends a POST again once it may have
reached the device. A lost, unreadable or oversized answer to a changing call says it may or may not have been carried
out and to check the device before sending it again. The one repeat is after a 401: the device says it did nothing, so
the call is signed in afresh and sent once more. A method whose name starts `Get` or `List` only reads: its lost answer
says it can be sent again (the node does not do it for the flow). Rejected: retrying `Switch.Set` because setting a
state is "idempotent" (not for `toggle_after`, and a flow may have changed the state in between); a retry setting of
the service (the flow decides, from the error output).

**Consequences:** A flaky network gives errors rather than surprises. A flow that must make sure reads the status
afterwards.
