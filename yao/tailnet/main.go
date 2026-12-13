// yao-tailnet：tsnet 内嵌尾网节点桥。
//
// 协议：stdin/stdout JSON 行。命令 start/status/stop，事件
// starting/needs_login/ready/error/stopped（字段见 Kotlin 侧 TailnetBridge.kt）。
// 节点入网后监听尾网端口，转发到本机 Web 服务端口（127.0.0.1）。
//
// 许可证：本文件为自有代码；依赖 tailscale.com（BSD-3-Clause）。
package main

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"os"
	"sync"
	"time"

	"tailscale.com/tsnet"
)

type command struct {
	Cmd        string `json:"cmd"`
	Hostname   string `json:"hostname"`
	AuthKey    string `json:"authKey"`
	ControlURL string `json:"controlUrl"`
	StateDir   string `json:"stateDir"`
	ListenPort int    `json:"listenPort"`
	ForwardTo  string `json:"forwardTo"`
}

type event struct {
	Event    string   `json:"event"`
	IPs      []string `json:"ips,omitempty"`
	LoginURL string   `json:"loginUrl,omitempty"`
	Message  string   `json:"message,omitempty"`
	Hostname string   `json:"hostname,omitempty"`
}

var (
	mu     sync.Mutex
	server *tsnet.Server
	ln     net.Listener
	enc    = json.NewEncoder(os.Stdout)
	encMu  sync.Mutex
)

func emit(e event) {
	encMu.Lock()
	defer encMu.Unlock()
	_ = enc.Encode(e)
}

func start(cmd command) {
	mu.Lock()
	defer mu.Unlock()
	if server != nil {
		emit(event{Event: "error", Message: "尾网节点已在运行"})
		return
	}
	hostname := cmd.Hostname
	if hostname == "" {
		hostname = "yao-desktop"
	}
	s := &tsnet.Server{
		Hostname:   hostname,
		AuthKey:    cmd.AuthKey,
		ControlURL: cmd.ControlURL,
		Dir:        cmd.StateDir,
		Logf: func(format string, args ...any) {
			fmt.Fprintf(os.Stderr, format+"\n", args...)
		},
	}
	server = s
	emit(event{Event: "starting", Hostname: hostname, Message: "尾网节点启动中…"})

	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
		defer cancel()
		status, err := s.Up(ctx)
		if err != nil {
			emit(event{Event: "error", Message: fmt.Sprintf("尾网节点入网失败: %v", err)})
			return
		}
		ips := []string{}
		for _, ip := range status.TailscaleIPs {
			ips = append(ips, ip.String())
		}
		if cmd.ListenPort > 0 && cmd.ForwardTo != "" {
			l, err := s.Listen("tcp", fmt.Sprintf(":%d", cmd.ListenPort))
			if err != nil {
				emit(event{Event: "error", Message: fmt.Sprintf("尾网监听失败: %v", err)})
				return
			}
			mu.Lock()
			ln = l
			mu.Unlock()
			go acceptLoop(l, cmd.ForwardTo)
		}
		emit(event{
			Event: "ready", IPs: ips, Hostname: hostname,
			Message: "尾网节点已入网",
		})
	}()
}

func acceptLoop(l net.Listener, forwardTo string) {
	for {
		conn, err := l.Accept()
		if err != nil {
			return
		}
		go func(c net.Conn) {
			defer c.Close()
			upstream, err := net.DialTimeout("tcp", forwardTo, 10*time.Second)
			if err != nil {
				return
			}
			defer upstream.Close()
			done := make(chan struct{}, 2)
			go func() { _, _ = io.Copy(upstream, c); done <- struct{}{} }()
			go func() { _, _ = io.Copy(c, upstream); done <- struct{}{} }()
			<-done
		}(conn)
	}
}

func stop() {
	mu.Lock()
	defer mu.Unlock()
	if ln != nil {
		_ = ln.Close()
		ln = nil
	}
	if server != nil {
		_ = server.Close()
		server = nil
	}
	emit(event{Event: "stopped", Message: "尾网节点已停止"})
}

func main() {
	scanner := bufio.NewScanner(os.Stdin)
	scanner.Buffer(make([]byte, 0, 64*1024), 1024*1024)
	for scanner.Scan() {
		var cmd command
		if err := json.Unmarshal(scanner.Bytes(), &cmd); err != nil {
			emit(event{Event: "error", Message: fmt.Sprintf("命令解析失败: %v", err)})
			continue
		}
		switch cmd.Cmd {
		case "start":
			start(cmd)
		case "status":
			mu.Lock()
			running := server != nil
			mu.Unlock()
			if running {
				emit(event{Event: "starting", Message: "尾网节点运行中（等待 ready 事件确认入网）"})
			} else {
				emit(event{Event: "stopped"})
			}
		case "stop":
			stop()
			return
		default:
			emit(event{Event: "error", Message: "未知命令: " + cmd.Cmd})
		}
	}
	stop()
}
