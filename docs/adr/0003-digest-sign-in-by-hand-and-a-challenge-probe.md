# 0003 Digest sign-in is written in the plugin, and the challenge is fetched with a small read
**Status:** Accepted for now (inferred from the kit's limits — confirm)

**Context:** A device with a password wants SHA-256 digest sign-in (RFC 7616; the user is always `admin`), over HTTP in
the `Authorization` header and over a WebSocket in an `auth` object of each request frame. The JDK's HTTP client does not sign
in with SHA-256 digest by itself. The kit's `KitHttp` does not hand on the headers of a 401, which
hold the nonce for HTTP.

**Decision:** The digest is about 100 lines in the plugin (`Digest`), with no outside library. For HTTP the plugin gets
a nonce with a `GET /rpc/Shelly.GetStatus` that carries no password (a read; the 401's `WWW-Authenticate` is read through
`host.httpClient()`), then signs every call, counting `nc` on the nonce as the device allows (firmware 2.0 and newer;
older firmware ignores the count). A 401 to a signed call means the nonce is stale or the password wrong: one fresh
challenge, one more send (the device did nothing), then "refused the password". Over the WebSocket the 401 error frame
carries the challenge itself. Rejected: an outside digest library (nothing for SHA-256 digest is small enough);
`java.net.Authenticator` (not SHA-256 digest).

**Consequences:** If the kit's failures carry their headers later, the probe goes. The digest is checked in the tests
against a stand-in that verifies it with separate code, and was checked once by hand with `curl --anyauth`; it has not
met a real device.
