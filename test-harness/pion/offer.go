package main

import (
	"fmt"
	"strings"
	"time"

	"github.com/pion/webrtc/v3"
)

// offer is this peer as the OFFERER: it makes the channel and the offer, sends one "ping" and waits for the "pong". The far side is then the DTLS
// client and the controlled ICE agent (RFC 8842 section 5.2, RFC 8445 section 6.1.1), which it is in no other lane.
//
// Exit 0 = connected and the pong came back.
func offer() int {
	cfg := configFromEnv()
	fmt.Printf("[pion] role=offerer session=%s policy=%s local=%s dtls=1.2(v3)\n", cfg.session, cfg.icePolicy, cfg.localIP)
	deadline := time.Now().Add(cfg.timeout)

	pc, err := newPeerConnection(cfg)
	if err != nil {
		fmt.Printf("[pion] FAILED to build peer connection: %v\n", err)
		return 1
	}
	defer func() { _ = pc.Close() }()
	pc.OnConnectionStateChange(func(s webrtc.PeerConnectionState) { fmt.Printf("[pion] connection state: %s\n", s) })

	sigOut, err := openSignaling(cfg.rendezvousHost, cfg.rendezvousPort, cfg.session)
	if err != nil {
		fmt.Printf("[pion] FAILED to open signaling (out): %v\n", err)
		return 1
	}
	defer sigOut.close()
	sigIn, err := openSignaling(cfg.rendezvousHost, cfg.rendezvousPort, cfg.session)
	if err != nil {
		fmt.Printf("[pion] FAILED to open signaling (in): %v\n", err)
		return 1
	}
	defer sigIn.close()

	ponged := make(chan struct{}, 1)
	dc, err := pc.CreateDataChannel("harness", nil)
	if err != nil {
		fmt.Printf("[pion] FAILED CreateDataChannel: %v\n", err)
		return 1
	}
	dc.OnOpen(func() {
		if err := dc.SendText("ping"); err != nil {
			fmt.Printf("[pion] failed to send ping: %v\n", err)
		}
	})
	dc.OnMessage(func(msg webrtc.DataChannelMessage) {
		fmt.Printf("[pion] received: %q\n", string(msg.Data))
		if strings.TrimSpace(string(msg.Data)) == "pong" {
			trySignal(ponged)
		}
	})

	candidates := make(chan string, 32)
	pc.OnICECandidate(func(c *webrtc.ICECandidate) {
		if c != nil {
			candidates <- c.ToJSON().Candidate
		}
	})
	offer, err := pc.CreateOffer(nil)
	if err != nil {
		fmt.Printf("[pion] FAILED CreateOffer: %v\n", err)
		return 1
	}
	if err := pc.SetLocalDescription(offer); err != nil {
		fmt.Printf("[pion] FAILED SetLocalDescription(offer): %v\n", err)
		return 1
	}
	if !sigOut.put("offer", 0, pc.LocalDescription().SDP) {
		fmt.Println("[pion] FAILED to publish offer to rendezvous")
		return 1
	}
	go func() {
		i := 0
		for c := range candidates {
			sigOut.put("cand/offerer", i, c)
			i++
		}
	}()

	go func() {
		for time.Now().Before(deadline) {
			answers := sigIn.poll("answer", 0)
			if len(answers) == 0 {
				time.Sleep(200 * time.Millisecond)
				continue
			}
			if err := pc.SetRemoteDescription(webrtc.SessionDescription{Type: webrtc.SDPTypeAnswer, SDP: answers[0]}); err != nil {
				fmt.Printf("[pion] FAILED SetRemoteDescription(answer): %v\n", err)
				return
			}
			break
		}
		seen := 0
		section := uint16(0)
		for time.Now().Before(deadline) {
			for _, c := range sigIn.poll("cand/answerer", seen) {
				seen++
				if err := pc.AddICECandidate(webrtc.ICECandidateInit{Candidate: c, SDPMLineIndex: &section}); err != nil {
					fmt.Printf("[pion] AddICECandidate(%q) error: %v\n", c, err)
				}
			}
			time.Sleep(200 * time.Millisecond)
		}
	}()

	if !waitEchoed(ponged, deadline) {
		fmt.Printf("[pion] TIMEOUT waiting for the pong (state=%s)\n", pc.ConnectionState())
		return 1
	}
	time.Sleep(2 * time.Second) // our side still reads what was negotiated
	fmt.Println("[pion] exit=0 (offered, established, pong received)")
	return 0
}
