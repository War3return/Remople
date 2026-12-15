// Package tsmobile 은 폰 앱 안에 테일스케일을 넣는 라이브러리다 (gomobile bind로 AAR을 만든다).
//
// 폰에 테일스케일 앱을 깔지 않아도, 이 라이브러리가 앱 안에서 테일스케일 기기로 로그인한다.
// VPN 권한 없이 앱 안(유저 공간)에서만 동작하므로 폰의 다른 앱·인터넷에는 영향이 없다.
// 앱은 Forward로 받은 127.0.0.1 포트에 평범한 HTTP/웹소켓으로 붙으면 테일넷의 PC로 이어진다.
package tsmobile

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"strings"
	"sync"
	"time"

	// 안드로이드 앱은 네트워크 인터페이스 목록을 직접 읽을 수 없어서, 그걸 대신 알아내는 기능을 켠다
	_ "tailscale.com/feature/androidbin"
	"tailscale.com/tsnet"
)

var (
	mu   sync.Mutex
	srv  *tsnet.Server
	logs []string
)

func logf(format string, a ...any) {
	mu.Lock()
	defer mu.Unlock()
	logs = append(logs, time.Now().Format("15:04:05 ")+fmt.Sprintf(format, a...))
	if len(logs) > 200 {
		logs = logs[len(logs)-200:]
	}
}

// Start 는 테일스케일을 켠다. dir 은 앱 전용 폴더(기기 키 저장), hostname 은 테일넷에 보일 이름.
// 이미 켜져 있으면 아무것도 하지 않는다. 로그인이 필요하면 StatusJSON 의 authURL 로 알 수 있다.
func Start(dir, hostname string) error {
	mu.Lock()
	if srv != nil {
		mu.Unlock()
		return nil
	}
	s := &tsnet.Server{
		Dir:      dir,
		Hostname: hostname,
		UserLogf: func(string, ...any) {},
		Logf:     logf,
	}
	srv = s
	mu.Unlock()
	if err := s.Start(); err != nil {
		mu.Lock()
		srv = nil
		mu.Unlock()
		return err
	}
	return nil
}

func server() (*tsnet.Server, error) {
	mu.Lock()
	defer mu.Unlock()
	if srv == nil {
		return nil, errors.New("테일스케일이 아직 켜지지 않았습니다")
	}
	return srv, nil
}

type peer struct {
	Name   string `json:"name"`
	DNS    string `json:"dns"`
	IP     string `json:"ip"`
	OS     string `json:"os"`
	Online bool   `json:"online"`
}

type status struct {
	State   string `json:"state"`
	AuthURL string `json:"authURL,omitempty"`
	IP      string `json:"ip,omitempty"`
	Peers   []peer `json:"peers"`
	Error   string `json:"error,omitempty"`
}

// StatusJSON 은 지금 상태를 JSON 문자열로 돌려준다.
// state: NoState / NeedsLogin / Starting / Running ..., peers: 같은 테일넷의 다른 기기들
func StatusJSON() string {
	st := status{Peers: []peer{}}
	s, err := server()
	if err != nil {
		st.State = "Stopped"
		st.Error = err.Error()
		return toJSON(st)
	}
	lc, err := s.LocalClient()
	if err != nil {
		st.State = "Error"
		st.Error = err.Error()
		return toJSON(st)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	ts, err := lc.Status(ctx)
	if err != nil {
		st.State = "Error"
		st.Error = err.Error()
		return toJSON(st)
	}
	st.State = ts.BackendState
	st.AuthURL = ts.AuthURL
	if len(ts.TailscaleIPs) > 0 {
		st.IP = ts.TailscaleIPs[0].String()
	}
	for _, p := range ts.Peer {
		pp := peer{Name: p.HostName, DNS: strings.TrimSuffix(p.DNSName, "."), OS: p.OS, Online: p.Online}
		if len(p.TailscaleIPs) > 0 {
			pp.IP = p.TailscaleIPs[0].String()
		}
		st.Peers = append(st.Peers, pp)
	}
	return toJSON(st)
}

func toJSON(v any) string {
	b, _ := json.Marshal(v)
	return string(b)
}

// Forward 는 127.0.0.1 의 빈 포트를 열고, 그리로 들어온 연결을 테일넷의 target(예: 100.x.y.z:8790)으로 잇는다.
// 돌려준 포트로 http://127.0.0.1:포트/ 에 붙으면 된다.
func Forward(target string) (int, error) {
	s, err := server()
	if err != nil {
		return 0, err
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
				// 앱을 막 켰을 때는 테일넷에 붙는 데 몇 초 걸리므로 그동안 기다린다
				waitRunning(s, 20*time.Second)
				ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
				out, err := s.Dial(ctx, "tcp", target)
				cancel()
				if err != nil {
					logf("forward %s: %v", target, err)
					return
				}
				defer out.Close()
				done := make(chan struct{}, 2)
				go func() { io.Copy(out, c); done <- struct{}{} }()
				go func() { io.Copy(c, out); done <- struct{}{} }()
				<-done
			}()
		}
	}()
	return ln.Addr().(*net.TCPAddr).Port, nil
}

// waitRunning 은 테일넷에 붙을 때까지(최대 d) 기다린다.
func waitRunning(s *tsnet.Server, d time.Duration) {
	lc, err := s.LocalClient()
	if err != nil {
		return
	}
	end := time.Now().Add(d)
	for time.Now().Before(end) {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		st, err := lc.StatusWithoutPeers(ctx)
		cancel()
		if err == nil && st.BackendState == "Running" {
			return
		}
		time.Sleep(300 * time.Millisecond)
	}
}

// Logout 은 이 기기를 테일넷에서 로그아웃한다 (다른 계정으로 다시 로그인할 때).
func Logout() error {
	s, err := server()
	if err != nil {
		return err
	}
	lc, err := s.LocalClient()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	return lc.Logout(ctx)
}

// Logs 는 최근 테일스케일 내부 기록을 돌려준다 (문제 찾기용).
func Logs() string {
	mu.Lock()
	defer mu.Unlock()
	return strings.Join(logs, "\n")
}

// Stop 은 테일스케일을 끈다.
func Stop() {
	mu.Lock()
	s := srv
	srv = nil
	mu.Unlock()
	if s != nil {
		s.Close()
	}
}
