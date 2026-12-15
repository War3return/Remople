// remople-ts: 앱플레이어 PC용 테일스케일 내장 보조 프로그램 (시험판).
//
// 테일스케일 앱을 따로 깔지 않아도, 이 프로그램이 직접 테일스케일 기기로 로그인해서
// 테일넷의 :8790 으로 들어온 연결을 이 PC의 원격 서버(127.0.0.1:8790)로 넘겨준다.
// 관리자 권한·VPN 드라이버 없이 프로그램 안(유저 공간)에서만 동작한다.
//
// 상태는 한 줄짜리 JSON으로 표준 출력에 알린다 (PC 앱이 읽어서 로그인 버튼 등을 보여 줄 수 있게):
//
//	{"state":"NeedsLogin","authURL":"https://login.tailscale.com/a/..."}
//	{"state":"Running","ip":"100.x.y.z","dns":"remople-pc.tailxxxx.ts.net."}
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"path/filepath"
	"strings"
	"time"

	"tailscale.com/tsnet"
)

func main() {
	defaultDir := filepath.Join(os.Getenv("APPDATA"), "Remople", "tailscale")
	host, _ := os.Hostname()
	dir := flag.String("dir", defaultDir, "테일스케일 상태(기기 키) 저장 폴더")
	hostname := flag.String("hostname", "remople-"+strings.ToLower(host), "테일넷에 보일 기기 이름")
	target := flag.String("target", "127.0.0.1:8790", "넘겨줄 이 PC의 원격 서버 주소")
	port := flag.Int("port", 8790, "테일넷에서 받을 포트")
	verbose := flag.Bool("v", false, "테일스케일 내부 기록을 표준 오류로 보이기")
	parent := flag.Int("parent", 0, "이 프로세스(앱플레이어)가 끝나면 같이 끝난다")
	flag.Parse()

	if *parent > 0 {
		// 앱플레이어가 갑자기 꺼져도 이 프로그램이 혼자 남지 않게 한다
		p, err := os.FindProcess(*parent)
		if err != nil {
			os.Exit(0)
		}
		go func() { p.Wait(); os.Exit(0) }()
	}

	if err := os.MkdirAll(*dir, 0o700); err != nil {
		log.Fatal(err)
	}
	s := &tsnet.Server{
		Dir:      *dir,
		Hostname: *hostname,
		// 로그인 URL은 상태 줄로 따로 알리므로 사용자용 기록은 버린다
		UserLogf: func(string, ...any) {},
		Logf:     func(string, ...any) {},
	}
	if *verbose {
		s.Logf = log.Printf
	}
	defer s.Close()
	if err := s.Start(); err != nil {
		log.Fatal(err)
	}

	go reportStatus(s)

	ln, err := s.Listen("tcp", fmt.Sprintf(":%d", *port))
	if err != nil {
		log.Fatal(err)
	}
	for {
		c, err := ln.Accept()
		if err != nil {
			log.Fatal(err)
		}
		go forward(c, *target)
	}
}

// forward 는 테일넷에서 들어온 연결을 이 PC의 원격 서버로 그대로 잇는다.
func forward(in net.Conn, target string) {
	defer in.Close()
	out, err := net.DialTimeout("tcp", target, 5*time.Second)
	if err != nil {
		return
	}
	defer out.Close()
	done := make(chan struct{}, 2)
	go func() { io.Copy(out, in); done <- struct{}{} }()
	go func() { io.Copy(in, out); done <- struct{}{} }()
	<-done
}

type statusLine struct {
	State   string `json:"state"`
	AuthURL string `json:"authURL,omitempty"`
	IP      string `json:"ip,omitempty"`
	DNS     string `json:"dns,omitempty"`
}

// reportStatus 는 상태가 바뀔 때마다 한 줄 JSON을 출력한다.
func reportStatus(s *tsnet.Server) {
	lc, err := s.LocalClient()
	if err != nil {
		log.Fatal(err)
	}
	var last string
	for {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		st, err := lc.StatusWithoutPeers(ctx)
		cancel()
		if err == nil {
			line := statusLine{State: st.BackendState, AuthURL: st.AuthURL}
			if len(st.TailscaleIPs) > 0 {
				line.IP = st.TailscaleIPs[0].String()
			}
			if st.Self != nil {
				line.DNS = st.Self.DNSName
			}
			b, _ := json.Marshal(line)
			if string(b) != last {
				last = string(b)
				fmt.Println(last)
			}
		}
		time.Sleep(2 * time.Second)
	}
}
