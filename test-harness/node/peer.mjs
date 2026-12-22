// node-echo is the W7 Phase-2(a) interop **echo-peer** running the pure-TypeScript **werift** WebRTC
// stack: a real, independent JavaScript-engine WebRTC endpoint that establishes a data channel against
// our native Kotlin/Native (or JVM) peer and echoes ping→pong. It is a third-family differential oracle
// alongside Pion (Go) and the browsers — proving our hand-written ICE + DTLS + SCTP + DCEP + SDP stack
// interoperates with yet another independent implementation. This file is a faithful port of
// pion/main.go: same env contract, same rendezvous wire protocol (signaling.mjs), same exit contract.
//
// It runs as the ANSWERER behind a NAT gateway (drop-in for the native answerer `peer_b`): it reads the
// same `WEBRTC_*` env the compose harness sets, gathers host/srflx/relay candidates from the same real
// coturn, and exchanges offer/answer/candidates over the same UDP rendezvous mailbox (see signaling.mjs).
//
// DTLS: werift speaks DTLS **1.2 only** — confirmed in werift-dtls: its record-layer ProtocolVersion is
// `{ major: 254, minor: 253 }` (= 0xFEFD = DTLS 1.2) in packages/dtls/src/context/dtls.ts, and it ships
// only the classic 6-flight 1.2 handshake (client flights 1/3/5, server flights 2/4/6) with no DTLS 1.3
// flights. Our side offers both versions, as an application's does, and the lane fails when the two do not meet at 1.2.
//
// Exit 0 = ICE/DTLS connected AND a "ping" was received and a "pong" echoed back; non-zero = the
// watchdog fired first (never established, or no ping) — mirroring the native peer's exit contract so
// run-interop.sh asserts BOTH sides exit 0.
//
// Semantics mode (WEBRTC_SEMANTICS=1, see docs/DC_SEMANTICS_INTEROP_DESIGN.md): this peer becomes a
// universal REFLECTOR — every channel, every message, echoed back verbatim on the channel it arrived on —
// and exits only on the offerer's explicit DONE handshake instead of a few seconds after the ping echo. It
// stays scenario-agnostic: it never reads a channel label to decide behaviour, so the whole data-channel
// semantics matrix (fragmentation, unordered, partial reliability, multiplexing) is driven and asserted
// entirely by the offerer.
//
// Renegotiation (issue #71): it also RE-ANSWERS. A second offer in the mailbox means the offerer restarted
// ICE (RFC 8445 §9) after the harness moved it onto another carrier, and this peer answers it on the same
// connection. Still no scenario logic: the round is read off the mailbox, not signalled, so a lane that
// never restarts never reaches the code.
//
// Renegotiation, the other direction (issue #87): it also RESTARTS, on the `RESTART` lifecycle word — the
// second word beside DONE — because no stack restarts because somebody ELSE's carrier moved.
//
// werift has NO restart lane in EITHER direction, and both are measurements rather than omissions (see
// test-harness/README.md). It re-answers correctly, and it originates correctly — fresh credentials, fresh
// TURN allocation, unchanged fingerprint — and then, either way, sends ZERO connectivity checks on the new
// generation, so the session does not survive the restart. Both clauses are implemented here anyway, so
// each lane is a one-line addition the day this is fixed upstream.

import { RTCPeerConnection } from "werift";
import { openSignaling } from "./signaling.mjs";

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function main() {
  const cfg = configFromEnv();
  if (env("WEBRTC_ROLE", "answerer").toLowerCase() === "offerer") return runOfferer(cfg);
  console.log(
    `[node] role=answerer session=${cfg.session} policy=${cfg.icePolicy} local=${cfg.localIP} dtls=1.2(werift)`,
  );

  // Overall watchdog: a bound, not a wall-clock budget — establish + reliable echo under a NAT/impaired
  // path is legitimately slower than a clean path (directive #4). In semantics mode it additionally has to
  // cover the offerer's whole phase sequence, which runs after phase 0's ping/pong.
  const deadline = Date.now() + cfg.timeoutMs + (cfg.semantics ? cfg.semanticsTimeoutMs : 0);

  const pc = newPeerConnection(cfg);

  // Observable state, flipped from werift's event callbacks (booleans polled by the watchdog waiters).
  let connected = false;
  let failed = false;
  let echoed = false;
  let done = false;

  // werift uses an Observable-style `.subscribe()` for events (not addEventListener). connectionState
  // values: "new"|"connecting"|"connected"|"disconnected"|"failed"|"closed".
  pc.connectionStateChange.subscribe((s) => {
    console.log(`[node] connection state: ${s}`);
    if (s === "connected") connected = true;
    else if (s === "failed" || s === "closed") failed = true;
  });

  // The universal REFLECTOR (docs/DC_SEMANTICS_INTEROP_DESIGN.md §4): for EVERY channel the offerer opens,
  // echo EVERY message back on that same channel, verbatim — same bytes, same string/binary type. Nothing
  // here is scenario-aware: the label is logged, never branched on. That is what lets one dumb answerer
  // serve the whole semantics matrix while every assertion stays on the offerer side, in our Kotlin.
  //
  // The ONE historical exception is the liveness ritual: "ping" is echoed as "pong". werift's
  // `channel.send(string)` uses the WebRTC string PPID (WEBRTC_STRING) — the native side decodes it with
  // .text() — while a Buffer sends the binary PPID, so echoing `data` unchanged preserves the type.
  pc.onDataChannel.subscribe((dc) => {
    // The negotiated DCEP properties werift parsed out of our DATA_CHANNEL_OPEN — the "was the channel
    // type honored end-to-end" evidence for the semantics channels (s2 unordered, s3 partial-reliable).
    // Printed in the same shape as the Pion and browser reflectors; werift exposes them either directly or
    // under `.parameters`, so read both and render an absent value as "-".
    const p = dc.parameters ?? {};
    const show = (v) => (v === undefined || v === null ? "-" : String(v));
    console.log(
      `[node] dc-negotiated: label=${JSON.stringify(dc.label)} id=${dc.id}` +
        ` ordered=${show(dc.ordered ?? p.ordered)}` +
        ` maxRetransmits=${show(dc.maxRetransmits ?? p.maxRetransmits)}` +
        ` maxPacketLifeTime=${show(dc.maxPacketLifeTime ?? p.maxPacketLifeTime)}`,
    );
    let rx = 0;
    let rxBytes = 0;
    dc.onMessage.subscribe((data) => {
      // werift delivers a string for the string PPID and a Buffer for binary.
      const isString = typeof data === "string";
      const size = isString ? Buffer.byteLength(data, "utf8") : data.length;
      rx += 1;
      rxBytes += size;
      const text = isString ? data : data.toString("utf8");
      // Only a small payload is rendered; a large binary (s1's ~200 KB) is summarized by size.
      const rendered = size <= 64 ? JSON.stringify(text) : `<${size}B binary>`;
      console.log(
        `[node] received on ${JSON.stringify(dc.label)}: size=${size} msg#${rx} rxBytes=${rxBytes}` +
          ` string=${isString} data=${rendered}`,
      );
      if (text.trim() === "ping") {
        try {
          dc.send("pong");
        } catch (e) {
          console.log(`[node] failed to send pong: ${e}`);
          return;
        }
        console.log('[node] echoed: "pong"');
        echoed = true;
        return;
      }
      try {
        dc.send(data);
      } catch (e) {
        console.log(`[node] failed to echo ${size} bytes on ${JSON.stringify(dc.label)}: ${e}`);
        return;
      }
      // The offerer's completion handshake: once DONE has been echoed the run is over and we may tear
      // down. This replaces the old "linger N seconds after the pong" race with an explicit agreement.
      if (text.trim() === DONE_MARKER) {
        console.log("[node] DONE echoed — the offerer signalled the run is complete");
        done = true;
      }
    });
  });

  // Two single-consumer signaling sockets (mirrors the native + Pion peers): sigOut for our PUTs (answer +
  // trickled candidates), sigIn for our polls (offer + the offerer's candidates).
  let sigOut;
  let sigIn;
  try {
    sigOut = await openSignaling(cfg.rendezvousHost, cfg.rendezvousPort, cfg.session);
    sigIn = await openSignaling(cfg.rendezvousHost, cfg.rendezvousPort, cfg.session);
  } catch (e) {
    console.log(`[node] FAILED to open signaling: ${e}`);
    return 1;
  }

  // Trickle our local candidates out as they are gathered. Registered BEFORE setLocalDescription so no
  // candidate is missed. werift's `onIceCandidate` emits the candidate's `.toJSON()` (or undefined at
  // end-of-candidates); its `.candidate` string is produced by candidateToSdp WITHOUT the leading
  // "candidate:" token (that token is only prepended when serialized into an SDP `a=` line). The native
  // parser expects the `candidate:...` grammar (the same grammar Pion emits), so toCandidateLine() adds
  // the prefix when absent.
  // Queued into `outbox` (drained by step 3's single loop) rather than PUT here, so exactly one activity
  // ever writes sigOut — the single-consumer socket discipline signaling.mjs documents.
  const outbox = [];
  let candOutId = 0;
  pc.onIceCandidate.subscribe((candidate) => {
    if (!candidate || !candidate.candidate) return; // end-of-candidates; native uses ICE consent, not this
    outbox.push({ slot: "cand/answerer", id: candOutId++, payload: toCandidateLine(candidate.candidate) });
  });

  // 1. Await the offer (bounded by the watchdog), then set it as the remote description.
  const offer = await awaitOffer(sigIn, deadline);
  if (!offer) {
    console.log("[node] TIMEOUT waiting for offer");
    return 1;
  }
  try {
    await pc.setRemoteDescription({ type: "offer", sdp: offer });
  } catch (e) {
    console.log(`[node] FAILED setRemoteDescription(offer): ${e}`);
    return 1;
  }

  // 2. Answer, set it locally (this starts gathering + trickle), and publish it as stored by
  //    setLocalDescription (trickle: no candidates embedded yet).
  let answerSdp;
  try {
    const answer = await pc.createAnswer();
    await pc.setLocalDescription(answer);
    answerSdp = pc.localDescription.sdp;
  } catch (e) {
    console.log(`[node] FAILED createAnswer/setLocalDescription: ${e}`);
    return 1;
  }
  if (!(await sigOut.put("answer", 0, answerSdp))) {
    console.log("[node] FAILED to publish answer to rendezvous");
    return 1;
  }
  console.log("[node] answer published");

  // 3. Drain the PUT queue → sigOut (its single writer). Trickled candidates ride it, and so does a later
  //    round's answer (step 4) — which is why the queue exists at all: before renegotiation there was only
  //    ever one writer and the answer could be PUT inline. A background loop; runs until the deadline, then
  //    the process exits and tears it down.
  (async () => {
    while (Date.now() < deadline) {
      if (outbox.length > 0) {
        const r = outbox.shift();
        await sigOut.put(r.slot, r.id, r.payload);
      } else {
        await sleep(50);
      }
    }
  })();

  // 4. Poll the offerer's trickled candidates → addIceCandidate, and any LATER round's offer → re-answer
  //    (single consumer of sigIn, which is why the re-answer is handled here rather than from a second loop
  //    that would race this one's socket read). The native side sends bare `candidate:...` strings for a
  //    single m-line, so we supply sdpMLineIndex 0; werift's IceCandidate.fromJSON strips the "candidate:"
  //    prefix and resolves the m-section by that index.
  (async () => {
    let seen = 0;
    let round = FIRST_RESTART_ROUND;
    let peerRound = 0;
    let cued = false;
    // The trickled candidates read since the last remote description was applied. A trickled candidate
    // carries no ufrag (RFC 8838 §3.1), so every peer attributes one to whatever generation its CURRENT
    // remote description names; one read in the window before a renegotiation's description arrives lands
    // in the generation the restart just superseded and is discarded there, leaving the new generation with
    // an empty checklist and nothing in any log to say so. Publishing in order does not fix it — the reader
    // can always split its two polls around the arrival — so these are re-applied on every remote
    // description instead. Duplicate adds are ignored by every stack. See PR #93.
    let sinceDescription = [];
    const reattribute = async (why) => {
      if (!sinceDescription.length) return;
      console.log(`[node] re-applying ${sinceDescription.length} candidate(s) recorded under the previous description to the generation ${why} named`);
      for (const c of sinceDescription) {
        try {
          await pc.addIceCandidate({ candidate: c, sdpMLineIndex: 0 });
        } catch (e) {
          console.log(`[node] re-addIceCandidate(${JSON.stringify(c)}) error: ${e}`);
        }
      }
      sinceDescription = [];
    };
    while (Date.now() < deadline) {
      // The SECOND lifecycle word (issue #87): the offerer asks THIS peer for a fresh ICE generation,
      // because no stack restarts because somebody else's carrier moved. Read off the mailbox this loop is
      // already polling, exactly as DONE is read off the control channel — the reflector acts on a lifecycle
      // word without learning why one was sent, and a lane that never writes the slot never reaches it.
      if (!cued && (await sigIn.poll(PEER_RESTART_SLOT, 0)).length > 0) {
        cued = true;
        await originateRestart(pc, outbox, peerRound);
      }
      // …and the offerer's answer to our restart offer. It is also what makes werift RUN the new
      // generation's connectivity checks: `connect()` is reached from setRemoteDescription for an ANSWER,
      // i.e. only when werift is the offerer — which is precisely why it could not complete the restart in
      // the other direction (see the harness README's carrier-switch section).
      if (cued && peerRound < 1) {
        const answers = await sigIn.poll(PEER_ANSWER_SLOT, peerRound);
        if (answers.length > 0) {
          try {
            await pc.setRemoteDescription({ type: "answer", sdp: answers[0] });
            console.log(`[node] the offerer answered our restart offer (round ${peerRound})`);
            await reattribute("this answer");
            peerRound += 1;
          } catch (e) {
            console.log(`[node] FAILED setRemoteDescription(peer-answer ${peerRound}): ${e}`);
          }
        }
      }
      // A further offer means the offerer restarted ICE (RFC 8445 §9 — its s8 phase): re-answer it on the
      // SAME peer connection. A restart renegotiates ICE and nothing else, so the DTLS association and
      // every open data channel are untouched, and this side has nothing to do beyond answering again
      // (RFC 8842 §5.5). Failing to re-answer would leave the offerer's restart unconverged.
      const offers = await sigIn.poll("offer", round);
      if (offers.length > 0 && (await reanswer(pc, outbox, round, offers[0]))) {
        await reattribute("the offerer's restart offer");
        round++;
      }
      const cands = await sigIn.poll("cand/offerer", seen);
      if (cands.length > 0 && cued && peerRound < 1) {
        console.log(`[node] unattributable candidate(s) (${cands.length}) — read while our restart round is unanswered`);
      }
      for (const c of cands) {
        sinceDescription.push(c);
        try {
          await pc.addIceCandidate({ candidate: c, sdpMLineIndex: 0 });
        } catch (e) {
          console.log(`[node] addIceCandidate(${JSON.stringify(c)}) error: ${e}`);
        }
      }
      seen += cands.length;
      await sleep(200);
    }
  })();

  // 5. Wait for connected + echoed (or a typed failure / watchdog).
  if (!(await waitUntil(() => connected, () => failed, deadline))) {
    console.log(`[node] FAILED to establish before deadline (state=${pc.connectionState})`);
    return 1;
  }
  console.log("[node] CONNECTED");

  if (!(await waitUntil(() => echoed, () => false, deadline))) {
    console.log("[node] TIMEOUT waiting to receive ping / echo pong");
    return 1;
  }

  if (cfg.semantics) {
    // Semantics mode: keep reflecting until the offerer's explicit DONE. Exiting on a timer here would
    // tear the association down mid-sequence — the linger below is exactly what DONE replaces.
    if (!(await waitUntil(() => done, () => false, deadline))) {
      console.log("[node] TIMEOUT waiting for the offerer's DONE handshake");
      return 1;
    }
    // Brief linger so the DONE echo is delivered and the offerer's graceful association SHUTDOWN
    // (RFC 4960 §9.2) is received and answered before this process exits.
    await sleep(3000);
    console.log(`[node] connection state at exit: ${pc.connectionState}`);
    console.log("[node] exit=0 (established + echoed + DONE)");
    return 0;
  }

  // Linger so SCTP reliably delivers the final "pong" (and its SACK) before teardown — the native peer
  // does the same after its send. Bounded and well under the offerer's echo timeout.
  await sleep(3000);
  console.log("[node] exit=0 (established + echoed)");
  return 0;
}

// The offerer's completion word on the control channel (see the Kotlin ControlChannel).
const DONE_MARKER = "DONE";

// The first offer/answer round that can only be an ICE restart. Round 0 negotiates the session; the
// offerer's s8 phase publishes round 1 after the harness moves it onto a second carrier. Both peers key
// their mailbox records by the same round, so the two halves line up without either announcing anything.
const FIRST_RESTART_ROUND = 1;

// The mailbox slots of a PEER-originated round (issue #87), and the report token every answerer family
// prints when it has acted on the restart cue. run-interop.sh greps that token — a peer's own report is the
// only place a third-party stack speaks for itself. Keep in step with the Kotlin `Slot` + PEER_RESTART_REPORT.
const PEER_RESTART_SLOT = "peer-restart";
const PEER_OFFER_SLOT = "peer-offer";
const PEER_ANSWER_SLOT = "peer-answer";
const PEER_RESTART_REPORT = "peer-initiated restart: re-offered round";

// originateRestart restarts ICE (RFC 8445 §9) and queues the resulting offer on the peer-originated slots.
// werift's createOffer({ iceRestart: true }) calls secureManager.restartIce(), which restarts each ICE
// transport — so the offer carries an ufrag AND pwd the far side has never seen, which is what it has to
// detect.
// This peer as the OFFERER: it makes the channel and the offer, sends one "ping" and waits for the "pong". The far side is then the DTLS client and
// the controlled ICE agent (RFC 8842 section 5.2, RFC 8445 section 6.1.1). Exit 0 = the pong came back.
async function runOfferer(cfg) {
  console.log(`[node] role=offerer session=${cfg.session} policy=${cfg.icePolicy} local=${cfg.localIP} dtls=1.2(werift)`);
  const deadline = Date.now() + cfg.timeoutMs;
  const pc = newPeerConnection(cfg);
  pc.connectionStateChange.subscribe((state) => console.log(`[node] connection state: ${state}`));
  const sigOut = await openSignaling(cfg.rendezvousHost, cfg.rendezvousPort, cfg.session);
  const sigIn = await openSignaling(cfg.rendezvousHost, cfg.rendezvousPort, cfg.session);
  let ponged = false;
  const dc = pc.createDataChannel("harness");
  dc.stateChanged.subscribe((state) => {
    if (state === "open") dc.send("ping");
  });
  dc.onMessage.subscribe((data) => {
    console.log(`[node] received: ${data.toString()}`);
    if (data.toString().trim() === "pong") ponged = true;
  });
  // The offer goes before the candidates, and one PUT waits for the one before it.
  const lines = [];
  pc.onIceCandidate.subscribe((c) => {
    const line = c && toCandidateLine(c);
    if (line) lines.push(line);
  });
  await pc.setLocalDescription(await pc.createOffer());
  if (!(await sigOut.put("offer", 0, pc.localDescription.sdp))) {
    console.log("[node] FAILED to publish offer to rendezvous");
    process.exit(1);
  }
  let sent = 0;
  let seen = 0;
  let answered = false;
  while (Date.now() < deadline && !ponged) {
    while (sent < lines.length) await sigOut.put("cand/offerer", sent, lines[sent++]);
    if (!answered) {
      const answers = await sigIn.poll("answer", 0);
      if (answers.length > 0) {
        await pc.setRemoteDescription({ type: "answer", sdp: answers[0] });
        answered = true;
      }
    } else {
      for (const candidate of await sigIn.poll("cand/answerer", seen)) {
        seen++;
        await pc.addIceCandidate({ candidate, sdpMLineIndex: 0, sdpMid: "0" }).catch((e) => console.log(`[node] addIceCandidate: ${e.message}`));
      }
    }
    await sleep(100);
  }
  console.log(ponged ? "[node] exit=0 (offered, established, pong received)" : "[node] TIMEOUT waiting for the pong");
  if (ponged) await sleep(2000); // our side still reads what was negotiated
  process.exit(ponged ? 0 : 1);
}

async function originateRestart(pc, outbox, round) {
  try {
    const offer = await pc.createOffer({ iceRestart: true });
    await pc.setLocalDescription(offer);
    outbox.push({ slot: PEER_OFFER_SLOT, id: round, payload: pc.localDescription.sdp });
  } catch (e) {
    console.log(`[node] FAILED to originate the restart offer (round ${round}): ${e}`);
    return;
  }
  console.log(`[node] ${PEER_RESTART_REPORT} ${round}`);
}

// reanswer applies a later round's offer and queues the answer under the SAME record id, so both peers'
// rounds line up in the mailbox. Deliberately the same three calls as round 0: a restart is a renegotiation
// of the existing session, not a second session. Returns false — leaving the round unconsumed so the next
// poll retries it — if the engine rejected the offer, since a half-applied round is worse than a retried one.
async function reanswer(pc, outbox, round, offer) {
  try {
    await pc.setRemoteDescription({ type: "offer", sdp: offer });
    const answer = await pc.createAnswer();
    await pc.setLocalDescription(answer);
    outbox.push({ slot: "answer", id: round, payload: pc.localDescription.sdp });
  } catch (e) {
    console.log(`[node] FAILED to re-answer round ${round}: ${e}`);
    return false;
  }
  // The line run-interop.sh greps on the restart lanes: this peer's OWN report that it re-answered, which
  // is the half of the proof only the answerer can give. Every reflector family prints the same token.
  console.log(`[node] re-answered round ${round} — the offerer restarted ICE`);
  return true;
}

// awaitOffer polls the `offer` slot until a record appears or the watchdog fires.
async function awaitOffer(sig, deadline) {
  while (Date.now() < deadline) {
    const recs = await sig.poll("offer", 0);
    if (recs.length > 0) return recs[0];
    await sleep(200);
  }
  return "";
}

// waitUntil resolves true when ok() becomes true, false when fail() becomes true or the deadline passes.
// A poll loop (not an event wait) — the state booleans are flipped by werift's callbacks.
async function waitUntil(ok, fail, deadline) {
  while (Date.now() < deadline) {
    if (ok()) return true;
    if (fail()) return false;
    await sleep(50);
  }
  return false;
}

// toCandidateLine brings werift's bare candidate string up to the `candidate:...` grammar the native
// parser (and Pion) use — see the onIceCandidate comment above. A string already carrying the prefix
// (defensive) passes through untouched.
function toCandidateLine(c) {
  return c.startsWith("candidate:") ? c : `candidate:${c}`;
}

// brk brackets a bare IPv6 literal so it's a legal host in a STUN/TURN URI (RFC 7064 → RFC 3986):
// `2001:db8:30::10` must become `[2001:db8:30::10]`, else werift's ICE-server URL parser reads the colons
// as extra port separators and construction fails before ICE even starts. On the v6/dual lanes compose
// passes coturn's bare v6 literal as WEBRTC_STUN/TURN_HOST; a hostname or v4 literal (no colon) passes
// through untouched, so v4 is unaffected.
function brk(host) {
  return host.includes(":") && !host.startsWith("[") ? `[${host}]` : host;
}

// newPeerConnection builds a werift RTCPeerConnection pointed at the harness coturn for STUN + TURN,
// honoring the relay-only policy when requested. werift's RTCIceServer shape is { urls, username?,
// credential? } (urls a single string), and iceTransportPolicy is "all" | "relay".
function newPeerConnection(cfg) {
  const config = {
    iceServers: [
      { urls: `stun:${brk(cfg.stunHost)}:${cfg.stunPort}` },
      {
        urls: `turn:${brk(cfg.turnHost)}:${cfg.turnPort}?transport=udp`,
        username: cfg.turnUser,
        credential: cfg.turnPass,
      },
    ],
  };
  if (cfg.icePolicy === "relay") config.iceTransportPolicy = "relay";
  return new RTCPeerConnection(config);
}

// ── config from WEBRTC_* env (the same vars the native + Pion peers read) ──

function configFromEnv() {
  return {
    session: env("WEBRTC_SESSION", "harness"),
    localIP: env("WEBRTC_LOCAL_IP", ""),
    stunHost: env("WEBRTC_STUN_HOST", "coturn"),
    stunPort: envInt("WEBRTC_STUN_PORT", 3478),
    turnHost: env("WEBRTC_TURN_HOST", "coturn"),
    turnPort: envInt("WEBRTC_TURN_PORT", 3478),
    turnUser: env("WEBRTC_TURN_USER", "webrtc"),
    turnPass: env("WEBRTC_TURN_PASS", "webrtc"),
    rendezvousHost: env("WEBRTC_RENDEZVOUS_HOST", "rendezvous"),
    rendezvousPort: envInt("WEBRTC_RENDEZVOUS_PORT", 9999),
    icePolicy: env("WEBRTC_ICE_POLICY", "all").toLowerCase(),
    timeoutMs: envInt("WEBRTC_TIMEOUT_MS", 45000),
    // Reflect until the offerer's DONE instead of exiting shortly after the ping echo — set by
    // run-interop.sh (WEBRTC_SEMANTICS=1) whenever the offerer runs the data-channel semantics sequence.
    semantics: isTruthy(env("WEBRTC_SEMANTICS", "")),
    semanticsTimeoutMs: envInt("WEBRTC_SEMANTICS_TIMEOUT_MS", 120000),
  };
}

// "1" / "true" (any case) enable a flag; anything else — including absent — leaves it off.
function isTruthy(v) {
  return v === "1" || String(v).toLowerCase() === "true";
}

function env(name, def) {
  const v = process.env[name];
  return v !== undefined && v !== "" ? v : def;
}

function envInt(name, def) {
  const v = process.env[name];
  if (v !== undefined && v !== "") {
    const n = parseInt(v, 10);
    if (!Number.isNaN(n)) return n;
  }
  return def;
}

main()
  .then((code) => process.exit(code))
  .catch((e) => {
    console.log(`[node] FATAL: ${e && e.stack ? e.stack : e}`);
    process.exit(1);
  });
