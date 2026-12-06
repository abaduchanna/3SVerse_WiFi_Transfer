//go:build windows

package main

import (
	"fmt"
	"os/exec"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

var (
	bandMu   sync.Mutex
	bandVal  string
	bandAt   time.Time
	fieldRe  = regexp.MustCompile(`^\s*([^:]+?)\s*:\s*(.*?)\s*$`)
	bandTail = regexp.MustCompile(`(?i)[\s_\-]*(2[\.,]?4\s*g(hz)?|2g|5\s*g(hz)?|5ghz)$`)
)

func netsh(args ...string) string {
	cmd := exec.Command("netsh", args...)
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	out, err := cmd.Output()
	if err != nil {
		return ""
	}
	return string(out)
}

// bandOf maps a netsh "Band" value or a channel number to "2.4 GHz"/"5 GHz"/"6 GHz".
func bandOf(band, channel string) string {
	b := strings.ToLower(band)
	switch {
	case strings.HasPrefix(b, "2"):
		return "2.4 GHz"
	case strings.HasPrefix(b, "5"):
		return "5 GHz"
	case strings.HasPrefix(b, "6"):
		return "6 GHz"
	}
	if ch, err := strconv.Atoi(strings.TrimSpace(channel)); err == nil && ch > 0 {
		if ch <= 14 {
			return "2.4 GHz"
		}
		return "5 GHz"
	}
	return ""
}

// currentWifi returns the connected SSID and its band ("" when on Ethernet).
func currentWifi() (ssid, band string) {
	var bandField, channel string
	connected := false
	for _, line := range strings.Split(netsh("wlan", "show", "interfaces"), "\n") {
		m := fieldRe.FindStringSubmatch(line)
		if m == nil {
			continue
		}
		key := strings.ToLower(m[1])
		switch {
		case key == "state":
			connected = strings.EqualFold(m[2], "connected")
		case key == "ssid":
			ssid = m[2]
		case key == "band":
			bandField = m[2]
		case key == "channel":
			channel = m[2]
		}
	}
	if !connected {
		return "", ""
	}
	return ssid, bandOf(bandField, channel)
}

// wifiBand is cached for 10 s: /hello is polled by the phone.
func wifiBand() string {
	bandMu.Lock()
	defer bandMu.Unlock()
	if time.Since(bandAt) > 10*time.Second {
		_, bandVal = currentWifi()
		bandAt = time.Now()
	}
	return bandVal
}

func ssidBase(s string) string {
	return strings.ToLower(strings.TrimSpace(bandTail.ReplaceAllString(strings.TrimSpace(s), "")))
}

// preferFiveGHz runs once at startup. If the PC sits on 2.4 GHz and the same
// router's 5 GHz network (e.g. "Home" -> "Home_5G") is in range AND already
// saved in Windows, it switches to it - no password, no admin. Same-SSID
// dual-band routers are left to Windows' own band steering.
func preferFiveGHz() {
	ssid, band := currentWifi()
	if band != "2.4 GHz" || ssid == "" {
		return
	}
	saved := map[string]bool{}
	for _, line := range strings.Split(netsh("wlan", "show", "profiles"), "\n") {
		if m := fieldRe.FindStringSubmatch(line); m != nil && strings.Contains(strings.ToLower(m[1]), "profile") {
			saved[m[2]] = true
		}
	}
	base := ssidBase(ssid)
	var cur, curBand, curCh string
	best := ""
	flush := func() {
		if cur != "" && cur != ssid && saved[cur] && ssidBase(cur) == base && bandOf(curBand, curCh) == "5 GHz" {
			best = cur
		}
	}
	for _, line := range strings.Split(netsh("wlan", "show", "networks", "mode=bssid"), "\n") {
		m := fieldRe.FindStringSubmatch(line)
		if m == nil {
			continue
		}
		key := strings.ToLower(m[1])
		switch {
		case strings.HasPrefix(key, "ssid"):
			flush()
			cur, curBand, curCh = m[2], "", ""
		case key == "band":
			curBand = m[2]
			flush()
		case key == "channel":
			curCh = m[2]
			flush()
		}
	}
	flush()
	if best == "" {
		fmt.Println("  WiFi is on 2.4 GHz (slow). For full speed connect this PC and the")
		fmt.Println("  phone to your router's 5 GHz network.")
		return
	}
	fmt.Printf("  WiFi: switching %q (2.4 GHz) -> %q (5 GHz) for full speed...\n", ssid, best)
	netsh("wlan", "connect", "name="+best)
	for i := 0; i < 20; i++ {
		time.Sleep(500 * time.Millisecond)
		if s, b := currentWifi(); s == best && b != "" {
			fmt.Println("  WiFi: now on", b)
			bandMu.Lock()
			bandAt = time.Time{}
			bandMu.Unlock()
			return
		}
	}
	fmt.Println("  WiFi: 5 GHz switch did not complete - staying on the current network.")
}
