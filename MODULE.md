# Module webrtc

WebRTC data channels for Kotlin Multiplatform — zero-copy, sans-io, and deterministic under test.

`com.ditchoom:webrtc` implements ICE, DTLS, SCTP, DCEP and JSEP/SDP in common Kotlin over the DitchOoM
`buffer` and `socket` libraries. It is not a libwebrtc wrapper: the protocol cores are ours, sans-io and
caller-clocked, so a full establishment replays under virtual time on every platform. Browsers are the
one exception: there a connection is the platform's own `RTCPeerConnection`.

Start at `webRtc()`, which answers a `WebRtc` or why this platform has none. It makes `PeerConnection`s, and those make `DataChannel`s, whose
messages are `Text` or `Binary` as in a browser. Every call that can fail answers an `Outcome` with a `WebRtcFailure`. The programs in `webrtc-samples` show each of
them in use.

**Not here:** audio and video, statistics, a range for local ports, ICE-lite, `setConfiguration`, TURN and ICE over TCP or TLS, certificates of
your own. The `README.md` says what there is in their place.

The project's `README.md` has a quickstart; `ARCHITECTURE.md` explains how the pieces fit and why.
