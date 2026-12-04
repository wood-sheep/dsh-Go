package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func validArgv() []string {
	return []string{droidspacesPath, "--name=dsh-test", "--json", "show"}
}

func TestValidateArgv(t *testing.T) {
	tests := []struct {
		name string
		argv []string
		want bool
	}{
		{name: "nil", argv: nil, want: false},
		{name: "empty", argv: []string{}, want: false},
		{name: "wrong executable", argv: []string{"/bin/sh", "-c", "id"}, want: false},
		{name: "too many", argv: make([]string, maxArgc+1), want: false},
		{name: "too long", argv: []string{droidspacesPath, strings.Repeat("x", maxArgBytes+1)}, want: false},
		{name: "nul", argv: []string{droidspacesPath, "bad\x00arg"}, want: false},
		{name: "valid", argv: validArgv(), want: true},
		{name: "shell bytes are opaque", argv: []string{droidspacesPath, "run", "printf", ";$(id)`id`"}, want: true},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			if got := validateArgv(test.argv) == nil; got != test.want {
				t.Fatalf("validateArgv() valid = %v, want %v", got, test.want)
			}
		})
	}
}

func TestRequestJSON(t *testing.T) {
	req, err := readRequest(strings.NewReader("{\"op\":\"exec\",\"argv\":[\"/data/local/Droidspaces/bin/droidspaces\",\"show\"],\"stdin\":\"abc\"}\n"))
	if err != nil {
		t.Fatal(err)
	}
	if req.Op != "exec" || len(req.Argv) != 2 || req.Stdin == nil || *req.Stdin != "abc" {
		t.Fatalf("unexpected request: %#v", req)
	}
	for _, input := range []string{
		`{"op":"status"}`,
		`not-json` + "\n",
		`{"op":"exec","argv":[1]}` + "\n",
	} {
		if _, err := readRequest(strings.NewReader(input)); err == nil {
			t.Fatalf("readRequest(%q) unexpectedly succeeded", input)
		}
	}
}

func TestStatusAndAuthorization(t *testing.T) {
	srv := newServer(config{AllowUIDs: []int{10175}, Token: "secret"}, filepath.Join(t.TempDir(), "config.json"))
	resp := srv.handleRequest(request{Op: "status"}, 10175)
	if resp.Error != "" || resp.ClientUID != 10175 || resp.PID != os.Getpid() || resp.Version == "" {
		t.Fatalf("unexpected status: %#v", resp)
	}
	encoded, err := json.Marshal(resp)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(encoded), "secret") || strings.Contains(string(encoded), "token") {
		t.Fatalf("status leaked token: %s", encoded)
	}
	if resp := srv.handleRequest(request{Op: "status"}, 2000); resp.Error == "" {
		t.Fatal("unlisted uid was accepted")
	}
}

func TestPackageAuthorizationFollowsReinstall(t *testing.T) {
	packages := filepath.Join(t.TempDir(), "packages.list")
	if err := os.WriteFile(packages, []byte("io.github.ccch1mneyyy.dsh_app.test 10296 0 /data/user/0/io.github.ccch1mneyyy.dsh_app.test\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	srv := newServer(config{AllowPackages: []string{"io.github.ccch1mneyyy.dsh_app.test"}, Token: "secret"}, filepath.Join(t.TempDir(), "config.json"))
	srv.packagesPath = packages
	if resp := srv.handleRequest(request{Op: "status"}, 10296); resp.Error != "" {
		t.Fatalf("package uid was rejected: %#v", resp)
	}
	if resp := srv.handleRequest(request{Op: "status"}, 2000); resp.Error == "" {
		t.Fatal("unrelated uid was accepted")
	}
	// Reinstalling the app changes its UID; the package name stays the same.
	if err := os.WriteFile(packages, []byte("io.github.ccch1mneyyy.dsh_app.test 10297 0 /data/user/0/io.github.ccch1mneyyy.dsh_app.test\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if resp := srv.handleRequest(request{Op: "status"}, 10297); resp.Error != "" {
		t.Fatalf("new package uid was rejected: %#v", resp)
	}
	if resp := srv.handleRequest(request{Op: "status"}, 10296); resp.Error == "" {
		t.Fatal("old package uid was still accepted")
	}
}

func TestExecRequiresToken(t *testing.T) {
	newTestServer := func(token string) (*server, *bool) {
		srv := newServer(config{AllowUIDs: []int{10175}, Token: token}, filepath.Join(t.TempDir(), "config.json"))
		called := false
		srv.run = func(argv []string, stdin *string, timeout time.Duration) response {
			called = true
			code := 0
			return response{ExitCode: &code}
		}
		return srv, &called
	}
	for _, test := range []struct {
		name         string
		brokerToken  string
		requestToken string
	}{
		{name: "missing", brokerToken: "secret"},
		{name: "wrong", brokerToken: "secret", requestToken: "wrong"},
		{name: "disabled", brokerToken: "", requestToken: ""},
	} {
		t.Run(test.name, func(t *testing.T) {
			srv, called := newTestServer(test.brokerToken)
			resp := srv.handleRequest(request{Op: "exec", Argv: validArgv(), Token: test.requestToken}, 10175)
			if resp.Error == "" || *called {
				t.Fatalf("exec was not rejected: resp=%#v called=%v", resp, *called)
			}
		})
	}

	srv, called := newTestServer("secret")
	resp := srv.handleRequest(request{Op: "exec", Argv: validArgv(), Token: "secret"}, 10175)
	if resp.Error != "" || !*called || resp.ExitCode == nil || *resp.ExitCode != 0 {
		t.Fatalf("valid exec failed: %#v", resp)
	}
}

func TestAuditOmitsTokenAndStdin(t *testing.T) {
	srv := newServer(config{AllowUIDs: []int{10175}, Token: "token-secret"}, filepath.Join(t.TempDir(), "config.json"))
	srv.run = func(argv []string, stdin *string, timeout time.Duration) response {
		code := 0
		return response{ExitCode: &code}
	}
	stdin := "stdin-secret"
	resp := srv.handleRequest(request{Op: "exec", Argv: validArgv(), Stdin: &stdin, Token: "token-secret"}, 10175)
	if resp.Error != "" {
		t.Fatal(resp.Error)
	}
	data, err := os.ReadFile(srv.auditPath)
	if err != nil {
		t.Fatal(err)
	}
	text := string(data)
	if strings.Contains(text, "token-secret") || strings.Contains(text, "stdin-secret") {
		t.Fatalf("audit contains a secret: %s", text)
	}
	if !strings.Contains(text, droidspacesPath) {
		t.Fatalf("audit does not contain argv: %s", text)
	}
}

func TestRequestTimeout(t *testing.T) {
	if got := requestTimeout(0); got != defaultTimeout {
		t.Fatalf("default timeout = %v", got)
	}
	if got := requestTimeout(50); got != 50*time.Millisecond {
		t.Fatalf("timeout = %v", got)
	}
	if got := requestTimeout(1 << 62); got != maxTimeout {
		t.Fatalf("overflow timeout = %v", got)
	}
	if got := requestTimeout(int64(maxTimeout/time.Millisecond) + 1); got != maxTimeout {
		t.Fatalf("capped timeout = %v", got)
	}
}
