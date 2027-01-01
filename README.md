# webrtc

[![Maven Central](https://img.shields.io/maven-central/v/com.ditchoom/webrtc?label=Maven%20Central)](https://central.sonatype.com/artifact/com.ditchoom/webrtc)
[![License](https://img.shields.io/badge/license-Apache%202.0-blue)](./LICENSE.md)

**WebRTC data channels for Kotlin Multiplatform — zero-copy, sans-io, and deterministic under test.**

`com.ditchoom:webrtc` is a WebRTC stack written in common Kotlin on top of the DitchOoM
[`buffer`](https://github.com/DitchOoM/buffer) and [`socket`](https://github.com/DitchOoM/socket)
libraries. ICE, DTLS, SCTP and the JSEP/SDP machinery are **ours**, in `commonMain` — this is not a
wrapper around libwebrtc, and there is no native blob to ship. The one exception is the browser, where
raw UDP does not exist and the implementation delegates to the platform's own `RTCPeerConnection`.

It establishes and carries data channels against Chrome, Firefox, WebKit, [Pion](https://github.com/pion/webrtc)
and [werift](https://github.com/shinyoshiaki/werift-webrtc) over real NAT kernels in CI, on IPv4, IPv6
and dual-stack.

```kotlin
dependencies {
    implementation("com.ditchoom:webrtc:0.20.0")
}
```

Media (RTP/SRTP) is not implemented. This is the data-channel half of WebRTC — the part that carries
bytes, and the part with no codec or hardware dependencies.

## Quickstart

A `WebRtc` makes the connections and owns what they share: one for a process, a page or a server. Everything lives in the scope it is given,
and ends in order with it.

```kotlin
val webRtc =
    when (val support = webRtc(scope) { iceServers = listOf(IceServer("stun:stun.example.org")) }) {
        is WebRtcSupport.Available -> support.webRtc
        is WebRtcSupport.Unavailable -> return null.also { println("no WebRTC here: ${support.why}") }
    }
```

A connection is described by one side, answered by the other, and both descriptions cross **your** signalling:

```kotlin
val pc = webRtc.peerConnection().getOrElse { return }
val chat = pc.createDataChannel("chat").getOrElse { return }

scope.launch { for (candidate in pc.localIceCandidates) signaling.send(candidate) }
signaling.sendMade(pc.setLocalDescription())

scope.launch {
    signaling.receiveEach { signal ->
        when (signal) {
            is Signal.Describe -> unlessOver { pc.setRemoteDescription(signal.description) }
            is Signal.Trickle -> unlessOver { pc.addIceCandidate(signal.candidate) }
            is Signal.Unreadable -> println("not used: ${signal.why}")
        }
    }
}

chat.send("hello").getOrElse { } // waits until the peer is there
```

The other side, with the same two loops:

```kotlin
val pc = webRtc.peerConnection().getOrElse { return Outcome.failed(it) }
pc.setRemoteDescription(offer.description).getOrElse { return Outcome.failed(it) }
signaling.sendMade(pc.setLocalDescription()).getOrElse { return Outcome.failed(it) }
return Outcome.ok(pc)
```

**Signalling is yours.** A `Description` is an SDP text and its type (`typeName`, and `Description.of(type, sdp)` back, which answers
`UnusableDescription` for a type that names none). An `IceTrickle` is a candidate with its section and its ICE generation; `toInit()` and
`IceCandidateInit(…).toTrickle()` are the four fields a browser's `JSON.stringify(event.candidate)` has, and `toTrickle()` answers
`UnusableCandidate` for a line that names no section. `sendMade` of the samples sends the description that a call made, or hands back why there is none. How they reach the peer is up to you: WebRTC standardizes no protocol for it.

**Keep it open** as long as the connection lives. Candidates come one by one (trickle ICE), and each one goes to the peer as soon as it is there. When a
phone changes its network, the same exchange happens again and the channels go on. All of that on the calling side:

```kotlin
val pc = webRtc.peerConnection().getOrElse { return Outcome.failed(it) }

// Each address of this side goes as soon as it is known, and the peer tries it while the next one is still looked for.
scope.launch { for (candidate in pc.localIceCandidates) signaling.send(candidate) }

// The first offer, and another one whenever the way has to be found anew: after restartIce(), which IceRestartPolicy calls for you.
scope.launch {
    pc.negotiationNeeded.collect { need ->
        if (need is NegotiationNeed.Needed) unlessOver { signaling.sendMade(pc.setLocalDescription()) }
    }
}
```

When either side hangs up, offers and candidates may still be under way. These calls then answer `Ended`, whose `end` says how the connection is
over. `unlessOver` takes that for what it is, in
[the samples](webrtc-samples/src/commonMain/kotlin/com/ditchoom/webrtc/samples/Signaling.kt).

The side that answers sends a new answer for each offer, as the
[echo server](webrtc-samples/src/commonMain/kotlin/com/ditchoom/webrtc/samples/EchoServer.kt) does.

Where the signalling carries one request and one response, and candidates cannot follow, wait for them:

```kotlin
when (val offer = pc.setLocalDescriptionWithCandidates().getOrElse { return }) {
    is GatheredDescription.Complete -> pc.setRemoteDescription(post(offer.description)).getOrElse { }
    // a server was slow; it may still do
    is GatheredDescription.Partial -> pc.setRemoteDescription(post(offer.description)).getOrElse { }
}
```

### Sending and receiving

```kotlin
chat.send("hello").getOrElse { return } // a text, a String in a browser
chat.send(picture).getOrElse { return } // bytes, an ArrayBuffer in a browser; the memory stays yours

val end =
    chat.receiveEach { message ->
        when (message) {
            is ReceivedMessage.Text -> show(message.text)
            is ReceivedMessage.Binary -> store(message.bytes) // lent until the block ends; copy() keeps it
        }
    }
when (end) {
    is ChannelEnd.Closed -> show("closed by ${end.by}") // and everything the peer had sent before has arrived
    is ChannelEnd.ConnectionEnded -> show("connection closed by ${end.by}")
    is ChannelEnd.Failed -> show("lost: ${end.why}")
    is ChannelEnd.Refused -> show("never opened: ${end.why}")
}

for (channel in pc.incomingDataChannels) show("the peer opened ${channel.config.label}")
```

`send` returns when the message is taken, and waits while too much is on its way, so a plain loop goes at the peer's pace. If it answers a failure (`MessageNotSent`: the
channel is over, the message is too large, the path is lost), or the coroutine is cancelled, the message was not sent. `bufferedAmount` says how much has not left yet.

`close()` on a channel is the end of what you send, and `awaitClosed()` tells when the peer has all of it: `ChannelEnd.Closed` by `Side.Here`.
On the other side `Closed` means that everything *sent* has arrived. Whether it was everything you meant to send is up to your protocol; the
[file sample](webrtc-samples/src/commonMain/kotlin/com/ditchoom/webrtc/samples/SendFile.kt) sends the length first. `receiveOne { }` reads a single message.

Channels are ordered and reliable unless you say otherwise:

```kotlin
val positions =
    pc.createDataChannel("positions") {
        delivery = DeliveryOrder.Unordered
        reliability = Reliability.MaxRetransmits(0)
    }
```

### When something goes wrong

Nothing is thrown for what can go wrong in the world. Each call answers an `Outcome` whose failure is one sealed `WebRtcFailure`, and the
failures a call can have are the ones it names (`NotApplied`, `RemoteNotApplied`, `MessageNotSent`, …), so a `when` over them needs no `else`.
Every failure has its `kind`: what to do about it. A coroutine that is cancelled is never a failure.

```kotlin
pc.awaitConnected().fold(
    { },
    { over ->
        when (val end = over.end) {
            is ConnectionEnd.Failed -> show("no way to the peer: ${end.why}") // and its kind says whose matter it is
            is ConnectionEnd.Closed -> Unit
        }
    },
)
```

A connection whose peer stops answering, or whose socket the system has closed, is `Lost`, not over: its channels stay, and an ICE restart
brings them back on another path. After `lostPathPatience` (two minutes) it is `Failed`, everything it held is given back, and `receiveEach` ends
with `ChannelEnd.Failed`. So a server needs no code for clients that disappear.

```kotlin
pc.connectionState.collect { state ->
    when (state) {
        is PeerConnectionState.NotAnswering -> show("no answer for ${state.since.elapsedNow()}") // it often comes back by itself
        is PeerConnectionState.Lost -> pc.restartIce() // it may come back; negotiationNeeded asks for the offer
        is PeerConnectionState.Failed -> show("over: ${state.why}")
        else -> Unit
    }
}
```

A change of the network calls `restartIce()` for you (`IceRestartPolicy.Automatic`, the default) and does not wait for the loss: `negotiationNeeded` says so, and
all an application has to do is to make the offer and send it, as for the first one. One that does not look, or has no way to its peer any more, keeps the
connection it has for as long as that works. Set `ownStack { iceRestart = IceRestartPolicy.Manual }` to be asked for nothing.

The two minutes are for a phone in a lift or a tunnel: after a minute without any network its signalling has to be reached again as well before a restart
can bring the connection back. Waiting costs a phone one connection; a server that waits as long holds those of all the clients that are gone, and may set
less. Nobody has to wait that long to tell the user: `NotAnswering` comes 4 to 6 seconds after the last message where messages are under way, and after 11 at
most where nobody sends anything.

On Android an application that is not in the foreground has no network to speak of: a few seconds after the screen went off or another application came
to the front, the system refuses its datagrams, and the connection is `Lost` half a minute later. With a foreground service nothing changed in our
measurements: two phones with Android 16 and 17, 90 seconds with the screen off, also in forced deep Doze, and no pause of more than 0.7 seconds (they
were on USB, which may keep a phone more awake than its battery does).

What happens without being an error (a STUN server that did not answer, a candidate that could not be used) is in `pc.diagnostics`.

### Settings

What is set at the top works everywhere. `ownStack { }` is for the platforms where this library is the stack; a browser decides those things
itself.

```kotlin
webRtc(scope) {
    iceServers =
        listOf(
            IceServer("stun:stun.example.org"),
            IceServer("turn:turn.example.org", IceServerCredentials.LongTerm("user", "secret")),
        )
    lostPathPatience = 30.seconds // a server whose clients come and go; two minutes unless you say so
    ownStack {
        hostNames = HostNames.Published // names in place of this host's addresses, as a browser tells them
        gracefulShutdownTimeout = 1.seconds
        sctp { pathMtu = PathMtuPolicy.Discover() }
        iceRestart = IceRestartPolicy.OnLostPath // when a path is lost, and not already when the network changes
    }
}
```

**Which ports.** `ownStack { sockets = WebRtcSockets.OwnIn(50_000, 50_999) }` keeps the connections' sockets in that range, for a firewall that lets only
those through. A connection takes one for each address of the host. When none is free, `diagnostics` says `NetworkRefusal.NoPortFree`. A server has it
easier with [one port for all](#http3-and-webrtc-on-port-443).

**What the peer learns of this host.** A connection tells the peer this host's addresses as they are, those of its local network too, and
whoever carries your signalling can read them. With `HostNames.Published` it tells random names (`<uuid>.local`) instead, which only hosts on the
same network can look up, by multicast. In a browser the browser decides, and it usually tells names. That goes for a network that comes later as
well: by default its addresses, and the public one a `stun:` server sees there, are told in the restart that follows, also for mobile beside Wi-Fi.
`iceRestart = IceRestartPolicy.OnLostPath` tells them only when the path is lost, and `candidates = CandidateOffer.RelayedOnly` tells none.

**VPNs, and which networks to use.** While a VPN is up, no address beside it gets a socket or is told to the peer or a server. A call that was on Wi-Fi
when the VPN came up is not interrupted: it goes on there until a restart has found a way through the VPN, and then moves into it. If there is none it stays.
`ownStack { aroundVpn = AroundVpn.Allowed }` lets a connection go around it. `ownStack { networks = AllowedNetworks.allBut(InterfaceKind.Cellular) }` keeps a connection off mobile data. `diagnostics` names each address that is
left out, as `NetworkRefusal.BesideVpn` or `NetworkRefusal.NetworkNotAllowed`. A JVM on a desktop or a server cannot tell a VPN from another network, and
uses only the address the system sends from; one that has several addresses to offer takes `AroundVpn.Allowed`.

Looking a name up needs a `WifiManager.MulticastLock` on Android and the multicast networking entitlement on iOS, tvOS and watchOS. With the
default you can do without: a browser's name is then not found, `diagnostics` says so, and the browser comes to the addresses it was told. With
`Published` both hosts need it, and two peers on one network may not find each other without it; the connection then fails with
`PeerConnectionFailureReason.HostAddressesWithheld`.

These blocks are compiled, and the programs they come from run, on every build: [`webrtc-samples`](webrtc-samples/src/commonMain/kotlin/com/ditchoom/webrtc/samples).
There is also a server for many clients, a file transfer with progress, and the W3C's perfect negotiation.

### Android: build with R8

The first connection of a process loads most of the code it needs. With R8 (`isMinifyEnabled = true`) it took a quarter to a third less time on the
phones we measured. The library needs no keep rules of yours.

### A server with many clients

One `WebRtc` for the process shares its settings and one limit between all connections: together they start one connectivity
check every 5 ms at most (RFC 8445 section 14.2), which is 200 a second. Connections beyond that are not refused, they find their path later. They take turns,
and each has its share. A server that has to take more new clients a second than that uses several `WebRtc` instances, each with a limit of its own. Connections that are up do not count.

### HTTP/3 and WebRTC on port 443

A server can have all of its connections on one UDP port, and share that port with QUIC. A firewall has to let through one port, and a client's
router keeps one mapping for both. The application opens the port and says who gets which datagrams (RFC 9443); `WebRtcClaim` takes those of STUN and DTLS.
This is a whole server: a client posts its offer to `/offer` over HTTP/3, gets the answer, and opens its data channels to the same port. `echo` is what
it does with a channel.

```kotlin
suspend fun serveOnePort(
    at: BindTo, // BindTo.anyAddress(Port(443))
    tls: QuicTlsConfig,
    onServing: (Port) -> Unit = {},
): Outcome<Unit, Failure> =
    connectionScope {
        val udp = bindUdp(at).orReturn { return@connectionScope Outcome.failed(it) }
        coroutineScope {
            // Clients that begin at the same time arrive in one burst, and what is more than waits here is lost: 64 by default. 1024 take 4 MB for each protocol.
            val room = (ShareLimits.Default.withInboxSlots(1024) as ShareLimits.Made.Ok).limits
            val port = udp.share(this, room) { claim(QuicClaim) to claim(WebRtcClaim) }
            val shared = port.orReturn { return@coroutineScope Outcome.failed(it) }
            val (quic, rtc) = shared.handles
            val webRtc =
                when (val support = webRtc(this) { ownStack { sockets = WebRtcSockets.On(rtc) } }) {
                    is WebRtcSupport.Available -> support.webRtc
                    is WebRtcSupport.Unavailable -> error("no WebRTC here: ${support.why}")
                }
            val served =
                bindQuic(Quiche, quic, Alpn(Http3Alpn), tls).fold(
                    { listener ->
                        onServing(listener.port)
                        listener.serve { serveHttp3(onRequest = { route(webRtc, this@coroutineScope) }) }
                        Outcome.ok(Unit)
                    },
                    { Outcome.failed(it) },
                )
            coroutineContext.cancelChildren() // the port's reader and the connections
            served
        }
    }

private suspend fun Http3ServerExchange.route(
    webRtc: WebRtc,
    connections: CoroutineScope,
): Responded {
    if (request.head.target.text != "/offer") return respond(ResponseHead(Status.NotFound, HttpVersion.Http3, Fields.Empty))
    val sdp =
        request.body
            .retainAll(64.KiB)
            .getOrElse { return respond(ResponseHead(Status(400), HttpVersion.Http3, Fields.Empty)) }
            .use { it.contiguous() }
            .use { offer -> offer.readText(offer.remaining()) }
    val pc = webRtc.peerConnection().getOrElse { return respond(ResponseHead(Status(503), HttpVersion.Http3, Fields.Empty)) }
    val answer =
        answerTo(pc, Description.Offer(sdp)) ?: run {
            pc.close()
            return respond(ResponseHead(Status(400), HttpVersion.Http3, Fields.Empty)) // a client may send anything
        }
    connections.launch { serve(pc) }
    val body = BufferFactory.Default.allocate(answer.length.bytes)
    try {
        body.writeText(answer)
        body.resetForRead()
        return respond(ResponseHead(Status.Ok, HttpVersion.Http3, Fields.Empty), body)
    } finally {
        body.freeIfNeeded()
    }
}

private suspend fun serve(pc: PeerConnection) =
    try {
        coroutineScope { for (channel in pc.incomingDataChannels) launch { echo(channel) } }
    } finally {
        pc.close()
    }

/** The answer with all its candidates, at once: this side has its one port and asks nobody. It is null when the offer is of no use. */
private suspend fun answerTo(
    pc: PeerConnection,
    offer: Description.Offer,
): String? {
    pc.setRemoteDescription(offer).getOrElse { return null }
    return pc
        .setLocalDescriptionWithCandidates()
        .getOrElse { return null }
        .description.sdp
}
```

It needs `com.ditchoom:http3` and `com.ditchoom:quic-quiche` beside this library, and on a JVM quiche's native library (`quic-quiche-natives-all`, or the one for your server).

- **Which client it is** a datagram's STUN user name says, and after that the address the client has shown to be at. A client whose address changes
  is followed once it has proven itself from the new one, which it does every few seconds. What strangers send is dropped, and nothing is kept of it.
- **The port answers plain STUN questions**, so a client can name the server itself in its `iceServers`: `IceServer("stun:example.org:443")`. An answer is at
  most 12 bytes longer than its question over IPv4 and 24 over IPv6, so nobody gains by asking in another's name.
- **One `WebRtc` for a port**, so the limit of 200 checks a second above is that of the port. More than 65,536 connections at a time do not fit on one.
- **Clients keep the default**, `WebRtcSockets.Own`, unless they too want both protocols on one port. Then one connection at a time to the same server: DTLS says
  whose it is only by its address, so two connections between the same two ports take each other's datagrams, and each stands still for seconds to minutes.
- **A server whose public address is that of a router in front of it** (as with most clouds) still needs a `stun:` server in its own `iceServers` to learn
  it. Bound to every address, it tells clients the addresses its interfaces have.

## Not here

What you may know from another WebRTC stack and will not find in this one:

| | |
|---|---|
| Audio and video (RTP, SRTP, tracks, transceivers) | Data channels only. A media section in a peer's offer is not answered with media. |
| Statistics (`getStats`) | None. `connectionState` has the selected pair, `bufferedAmount` what has not left, `diagnostics` what was noticed. |
| A range for the local ports | The system chooses a port for each connection, or all are on one of yours: [HTTP/3 and WebRTC on port 443](#http3-and-webrtc-on-port-443). |
| ICE-lite | Full ICE only, also for a server on a port of its own. A peer that is lite is not tested. |
| `setConfiguration` | Servers are given per connection: `webRtc.peerConnection(iceServers)`. A running one keeps its own. |
| `turns:`, TURN over TCP, ICE over TCP | UDP only. Such a server is reported in `diagnostics` and left out. |
| Your own certificate, or one that survives a restart | Made anew for each connection. |
| Which candidate types or interfaces to use | All, or `CandidateOffer.RelayedOnly`. |
| What the peer has acknowledged | `send` tells what was taken, `bufferedAmount` what has left. |
| Message priorities | `priority` is told to the peer, and nothing is scheduled by it. |

## Platform support

| Platform | Status |
|---|---|
| JVM, Android | **Full** — real UDP, pure-Kotlin DTLS |
| Linux (x64, arm64) | **Full** |
| macOS, iOS (x64, arm64, simulator) | **Full** |
| Browser (js, wasmJs) | **Full**, by delegating to the platform `RTCPeerConnection` |
| Node (js, wasmJs) | **Not yet.** `webRtc()` returns `Unavailable` with the reason: no blocking key agreement (js), no UDP sockets (wasmJs) |
| tvOS (arm64, x64, simulator) | **Full**, since `socket-udp` 4.1.6 published its UDP actual for these targets |
| watchOS (simulator only) | **Full on the simulator**, same as tvOS. There is no watchOS *device* target in the matrix — `watchosArm64` (32-bit `arm64_32`) is omitted because `buffer-crypto` publishes no klib for it, so a real watch app cannot link this library yet |
| Windows | Via the JVM. There is no Kotlin/Native Windows target |

DTLS 1.2 and 1.3 are pure Kotlin in `commonMain` on every non-browser target, so there is no platform
where the handshake depends on a native library being present.

## What it does

- **ICE** (RFC 8445) with trickle (RFC 8838), host / server-reflexive / TURN-relay candidates, consent
  freshness (RFC 7675), and **ICE restart** — including the part most stacks skip: the session *survives*
  it. DTLS and SCTP are not renegotiated (RFC 8842 §5.5), open channels keep their stream ids, and data
  keeps riding the old pair until the new one nominates.
- **mDNS candidate privacy** (RFC 8828), both directions: a peer's `<uuid>.local` names are looked up by default, and with `HostNames.Published`
  your addresses are told as such names (see Settings). The session then asks for its own names once and reports
  `SessionDiagnostic.HostNameDoubtful` when they look useless.
- **STUN/TURN from `IceServer` URLs** — `stun:` and `turn:` are parsed, resolved and gathered on per
  address family. What we cannot honour is refused *by reason* rather than
  dropped: `turns:` and `?transport=tcp` (no TCP TURN client), a `turn:` server with no credential, a
  name that does not resolve. Each arrives in `diagnostics` as a typed `IceGatheringNotice`, so an absent candidate is
  never indistinguishable from a server that failed to answer.
- **DTLS 1.2 / 1.3** with the RFC 8122 fingerprint check binding the signaling channel to the data path.
- **SCTP** (RFC 8831) + **DCEP** (RFC 8832): ordered/unordered, reliable/partially-reliable, fragmentation
  and reassembly, per-channel and graceful shutdown.
- **Path-MTU discovery** (RFC 8899, opt-in via `PathMtuPolicy.Discover`) and **RFC 9653 zero checksum**
  (opt-in via `ZeroChecksumPolicy`, and only ever granted when the transport underneath detects errors
  itself — over DTLS, it does). A path change resets congestion, RTT and the error budget together
  (RFC 8261 §6.1) rather than carrying a dead link's measurements onto a live one.
- **A network monitor** — `systemNetworkMonitor()` is push-based where the OS offers a signal
  (`ConnectivityManager`, `AF_NETLINK`, `NWPathMonitor`, the JDK-21 routing socket) and polls where it
  does not. By default (`IceRestartPolicy.Automatic`) every connection asks for an ICE restart when it changes
  the network. A restart is a renegotiation, so your signaling channel carries it.

Deliberately **not** implemented: SCTP multihoming — which is **forbidden on this wire**, not merely
skipped (RFC 8831 §5 and RFC 8261 §6.1 permit exactly one address per association, so implementing it
would be a conformance bug rather than a feature); RFC 8260 interleaving; RFC 6525's four non-originated
reconfiguration request types (decoded and explicitly refused); and establishing a *new* DTLS association
on renegotiation (a re-answer implying the opposite role is refused with a typed reason).

HEARTBEAT is **originated, scoped by purpose**: RFC 8899 path-MTU probing sends one padded to a candidate
size and reads the HEARTBEAT-ACK as confirmation. It is never used for liveness — ICE consent freshness
(RFC 7675) owns that, and no timer here asks whether the peer is alive.

## Why an own stack

| | Wrapping libwebrtc | This |
|---|---|---|
| Copies | Every frame crosses a JNI/ObjC boundary as a `ByteArray`/`NSData` | `ReadBuffer`/`WriteBuffer` end to end |
| Determinism | None — libwebrtc owns its threads, timers and RNG | Every core is caller-clocked; the whole stack runs under `runTest` virtual time |
| Reproducing a bug | Black box | A field capture becomes a committed fixture that replays in milliseconds, forever |
| Platforms | Android/iOS | The full KMP matrix, JVM and Linux servers included |

Every protocol state machine is a pure `handle(event, now): List<Output>` plus a
`nextDeadline(now): Instant?` — no dispatcher, no `Clock.System`, no `Random.Default`, no I/O inside a
core. Drivers own I/O; cores own truth. The practical consequence is that a full ICE + DTLS + SCTP
establishment completes at zero wall-clock on every target, and a 90-second field saga replays in
milliseconds.

## Testing your own code against it

`com.ditchoom:webrtc-testsuite` publishes the harness this project tests itself with: an in-memory
virtual network with NAT profiles, a TURN server, and an impairment pipe — all under `runTest` virtual
time, on every platform, with no Docker and no OS sockets.

```kotlin
dependencies {
    testImplementation("com.ditchoom:webrtc-testsuite:0.20.0")
}
```

```kotlin
withWebRtcHarness(scope = backgroundScope) {
    natType(NatType.Symmetric) // both peers behind a symmetric NAT (RFC 4787)
    relayOnly() // through the TURN server
    impaired(loss = 0.05)
    assertEquals("ping", roundTrip("ping"))
    assertNoBufferLeaks() // every buffer the scenario allocated came back
}
```

`assertNoBufferLeaks()` closes the scenario, joins everything it launched, and fails unless every chunk
is back in the pool — the invariant this library holds itself to (directive #6), now assertable over your
own code. `bufferCensus()` returns the numbers instead of asserting on them.

## Building

```bash
./gradlew build        # all modules, all host-available targets
./gradlew allTests     # tests across every module + platform
```

Requires **JDK 21** (via toolchain). Apple targets build on macOS only.

## Modules

`webrtc` is the only artifact most consumers need; it brings the rest transitively. What a module marks `Internal…Api` is for the other
modules, takes an opt-in, and changes without notice.

| Module | What |
|---|---|
| `webrtc` | `WebRtc`, `PeerConnection`, `DataChannel` — the consumer API |
| `webrtc-ice` | For an application: `IceServer`, the network monitor, the reasons a path was not found. Inside: ICE (RFC 8445, 8838) and the UDP sockets |
| `webrtc-sctp` | For an application: how a data channel delivers. Inside: SCTP (RFC 8831) and DCEP (RFC 8832) |
| `webrtc-dtls` | For an application: why a handshake failed. Inside: DTLS 1.2/1.3 |
| `webrtc-sdp` | For an application: why a description was refused. Inside: SDP and the offer/answer machine |
| `webrtc-stun` | For an application: `TransportAddress`. Inside: STUN and TURN (RFC 8489, 8656) |
| `webrtc-testsuite` | The published harness above |

## Documentation

Every published artifact ships a Dokka javadoc jar, and the KDoc is where the detail lives — most types
here document the decision behind them, not just the signature. Alongside it:
[CHANGELOG](./CHANGELOG.md) ·
[Design principles](./DESIGN_PRINCIPLES.md) ·
[Testing strategy](./TESTING.md)

## License

Apache 2.0 — see [`LICENSE.md`](./LICENSE.md).
