// dsh-droidspacesd is a small, authenticated control channel for the fixed
// Droidspaces CLI. It never invokes a shell and never proxies arbitrary programs.
package main

import (
	"bufio"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

var builtinAllowPackages = []string{
	"io.github.ccch1mneyyy.dsh_app",
	"io.github.ccch1mneyyy.dsh_app.test",
}

const (
	defaultListen     = "127.0.0.1:18788"
	defaultConfigPath = "/data/adb/dsh-droidspaces/config.json"
	droidspacesPath   = "/data/local/Droidspaces/bin/droidspaces"
	maxRequestBytes   = 2 << 20
	maxArgc           = 64
	maxArgBytes       = 8192
	defaultTimeout    = 30 * time.Second
	maxTimeout        = 10 * time.Minute
)

var buildVersion = "dev"

type config struct {
	AllowUIDs     []int    `json:"allow_uids"`
	AllowPackages []string `json:"allow_packages"`
	Token         string   `json:"token"`
}

type request struct {
	Op        string   `json:"op"`
	Argv      []string `json:"argv"`
	Stdin     *string  `json:"stdin"`
	TimeoutMS int64    `json:"timeout_ms"`
	Token     string   `json:"token"`
}

type response struct {
	ExitCode  *int   `json:"exit_code,omitempty"`
	Stdout    string `json:"stdout"`
	Stderr    string `json:"stderr"`
	TimedOut  bool   `json:"timed_out"`
	Truncated bool   `json:"truncated"`
	Error     string `json:"error,omitempty"`
	Version   string `json:"version,omitempty"`
	PID       int    `json:"pid,omitempty"`
	ClientUID int    `json:"client_uid,omitempty"`
}

type server struct {
	cfg          config
	allowed      map[int]struct{}
	packagesPath string
	procNetPaths []string
	auditPath    string
	run          func([]string, *string, time.Duration) response
	auditMu      sync.Mutex
}

func main() {
	configPath := flag.String("config", defaultConfigPath, "path to config.json")
	listen := flag.String("listen", defaultListen, "loopback TCP listen address")
	showVersion := flag.Bool("version", false, "print version and exit")
	flag.Parse()
	if *showVersion {
		fmt.Println(buildVersion)
		return
	}

	log.SetFlags(log.LstdFlags | log.Lmicroseconds)
	cfg, err := loadConfig(*configPath)
	if err != nil {
		log.Fatalf("load config: %v", err)
	}
	srv := newServer(cfg, *configPath)
	ln, err := net.Listen("tcp4", *listen)
	if err != nil {
		log.Fatalf("listen %s: %v", *listen, err)
	}
	log.Printf("dsh-droidspacesd %s listening on %s (pid %d)", buildVersion, ln.Addr(), os.Getpid())

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGTERM, syscall.SIGINT)
	go func() {
		sig := <-sigCh
		log.Printf("signal %v, shutting down", sig)
		ln.Close()
	}()
	if err := srv.serve(ln); err != nil && !errors.Is(err, net.ErrClosed) {
		log.Fatalf("serve: %v", err)
	}
}

func loadConfig(path string) (config, error) {
	var cfg config
	data, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return cfg, nil
	}
	if err != nil {
		return cfg, err
	}
	if err := json.Unmarshal(data, &cfg); err != nil {
		return cfg, err
	}
	for _, uid := range cfg.AllowUIDs {
		if uid < 0 {
			return cfg, fmt.Errorf("invalid uid %d", uid)
		}
	}
	return cfg, nil
}

func newServer(cfg config, configPath string) *server {
	allowed := make(map[int]struct{}, len(cfg.AllowUIDs))
	for _, uid := range cfg.AllowUIDs {
		allowed[uid] = struct{}{}
	}
	return &server{
		cfg:          cfg,
		allowed:      allowed,
		packagesPath: "/data/system/packages.list",
		procNetPaths: []string{"/proc/net/tcp", "/proc/net/tcp6"},
		auditPath:    filepath.Join(filepath.Dir(configPath), "audit.log"),
		run:          runArgv,
	}
}

// authorized accepts a configured UID or a UID that currently belongs to one
// of the configured package names. Package resolution is intentionally done
// per request so reinstalling an app (which changes its UID) keeps working.
func (s *server) authorized(uid int) bool {
	if _, ok := s.allowed[uid]; ok {
		return true
	}
	data, err := os.ReadFile(s.packagesPath)
	if err != nil {
		return false
	}
	names := append(append([]string{}, s.cfg.AllowPackages...), builtinAllowPackages...)
	wanted := make(map[string]struct{}, len(names))
	for _, name := range names {
		if name != "" {
			wanted[name] = struct{}{}
		}
	}
	for _, line := range strings.Split(string(data), "\n") {
		fields := strings.Fields(line)
		if len(fields) < 2 {
			continue
		}
		if _, ok := wanted[fields[0]]; !ok {
			continue
		}
		parsed, err := strconv.Atoi(fields[1])
		if err == nil && parsed == uid {
			return true
		}
	}
	return false
}

func (s *server) serve(ln net.Listener) error {
	for {
		conn, err := ln.Accept()
		if err != nil {
			return err
		}
		go s.handleConnection(conn)
	}
}

func (s *server) handleConnection(conn net.Conn) {
	defer conn.Close()
	remote, okRemote := conn.RemoteAddr().(*net.TCPAddr)
	local, okLocal := conn.LocalAddr().(*net.TCPAddr)
	if !okRemote || !okLocal {
		return
	}
	uid, err := lookupClientUID(remote.Port, local.Port, s.procNetPaths)
	if err != nil {
		s.writeResponse(conn, response{Error: "cannot determine client uid"})
		return
	}

	conn.SetReadDeadline(time.Now().Add(30 * time.Second))
	req, err := readRequest(conn)
	conn.SetReadDeadline(time.Time{})
	if err != nil {
		s.writeResponse(conn, response{Error: "invalid request: " + err.Error(), ClientUID: uid})
		return
	}
	resp := s.handleRequest(req, uid)
	timeout := defaultTimeout
	if req.Op == "exec" {
		timeout = requestTimeout(req.TimeoutMS)
	}
	conn.SetWriteDeadline(time.Now().Add(timeout + 30*time.Second))
	s.writeResponse(conn, resp)
}

func readRequest(r io.Reader) (request, error) {
	var req request
	br := bufio.NewReaderSize(r, 64*1024)
	var line []byte
	for {
		part, err := br.ReadSlice('\n')
		line = append(line, part...)
		if len(line) > maxRequestBytes {
			return req, fmt.Errorf("request exceeds %d bytes", maxRequestBytes)
		}
		if errors.Is(err, bufio.ErrBufferFull) {
			continue
		}
		if err != nil {
			return req, fmt.Errorf("one newline-terminated JSON request required")
		}
		break
	}
	if err := json.Unmarshal(line, &req); err != nil {
		return req, err
	}
	return req, nil
}

func (s *server) handleRequest(req request, uid int) response {
	if !s.authorized(uid) {
		return response{Error: "unauthorized uid " + strconv.Itoa(uid), ClientUID: uid}
	}
	switch req.Op {
	case "status":
		return response{Version: buildVersion, PID: os.Getpid(), ClientUID: uid}
	case "exec":
		resp := s.execute(req, uid)
		s.audit(req, uid, resp)
		return resp
	default:
		return response{Error: "unknown op", ClientUID: uid}
	}
}

func (s *server) execute(req request, uid int) response {
	if s.cfg.Token == "" {
		return response{Error: "exec disabled: broker token is not configured", ClientUID: uid}
	}
	if subtle.ConstantTimeCompare([]byte(req.Token), []byte(s.cfg.Token)) != 1 {
		return response{Error: "unauthorized", ClientUID: uid}
	}
	if err := validateArgv(req.Argv); err != nil {
		return response{Error: err.Error(), ClientUID: uid}
	}
	resp := s.run(req.Argv, req.Stdin, requestTimeout(req.TimeoutMS))
	resp.ClientUID = uid
	return resp
}

func validateArgv(argv []string) error {
	if len(argv) == 0 || len(argv) > maxArgc {
		return fmt.Errorf("argv length must be between 1 and %d", maxArgc)
	}
	if argv[0] != droidspacesPath {
		return fmt.Errorf("argv[0] must be %s", droidspacesPath)
	}
	for _, arg := range argv {
		if len(arg) > maxArgBytes {
			return fmt.Errorf("an argument exceeds %d bytes", maxArgBytes)
		}
		for i := 0; i < len(arg); i++ {
			if arg[i] == 0 {
				return fmt.Errorf("NUL is not allowed in argv")
			}
		}
	}
	return nil
}

func requestTimeout(ms int64) time.Duration {
	if ms <= 0 {
		return defaultTimeout
	}
	if ms >= int64(maxTimeout/time.Millisecond) {
		return maxTimeout
	}
	return time.Duration(ms) * time.Millisecond
}

func (s *server) writeResponse(conn net.Conn, resp response) {
	if err := json.NewEncoder(conn).Encode(resp); err != nil {
		log.Printf("write response: %v", err)
	}
}

type auditEntry struct {
	Time      string   `json:"time"`
	ClientUID int      `json:"client_uid"`
	Argv      []string `json:"argv"`
	ExitCode  *int     `json:"exit_code,omitempty"`
	TimedOut  bool     `json:"timed_out"`
	Truncated bool     `json:"truncated"`
	Error     string   `json:"error,omitempty"`
}

func (s *server) audit(req request, uid int, resp response) {
	entry := auditEntry{
		Time:      time.Now().Format(time.RFC3339),
		ClientUID: uid,
		Argv:      req.Argv,
		ExitCode:  resp.ExitCode,
		TimedOut:  resp.TimedOut,
		Truncated: resp.Truncated,
		Error:     resp.Error,
	}
	line, err := json.Marshal(entry)
	if err != nil {
		return
	}
	s.auditMu.Lock()
	defer s.auditMu.Unlock()
	if err := os.MkdirAll(filepath.Dir(s.auditPath), 0700); err != nil {
		log.Printf("audit: %v", err)
		return
	}
	f, err := os.OpenFile(s.auditPath, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600)
	if err != nil {
		log.Printf("audit: %v", err)
		return
	}
	defer f.Close()
	if _, err := f.Write(append(line, '\n')); err != nil {
		log.Printf("audit: %v", err)
	}
}
