package main

import (
	"bytes"
	"io"
	"os"
	"strings"
	"testing"
	"time"
)

// TestBrokerHelperProcess is invoked only by runArgv tests. The broker itself
// still receives a normal argv and has no shell or test-specific environment.
func TestBrokerHelperProcess(t *testing.T) {
	separator := -1
	for i, arg := range os.Args {
		if arg == "--" {
			separator = i
			break
		}
	}
	if separator < 0 || separator+1 >= len(os.Args) {
		return
	}
	switch os.Args[separator+1] {
	case "stdin-exit":
		data, _ := io.ReadAll(os.Stdin)
		os.Stdout.Write(data)
		os.Exit(7)
	case "sleep":
		time.Sleep(10 * time.Second)
		os.Exit(0)
	case "output":
		os.Stdout.Write(bytes.Repeat([]byte("o"), maxOutputBytes+127))
		os.Stderr.Write(bytes.Repeat([]byte("e"), maxOutputBytes+129))
		os.Exit(0)
	}
}

func helperArgv(mode string) []string {
	return []string{os.Args[0], "-test.run=^TestBrokerHelperProcess$", "--", mode}
}

func TestRunArgvStdinAndExitCode(t *testing.T) {
	stdin := "hello from stdin\n"
	resp := runArgv(helperArgv("stdin-exit"), &stdin, 5*time.Second)
	if resp.Error != "" || resp.ExitCode == nil || *resp.ExitCode != 7 {
		t.Fatalf("unexpected response: %#v", resp)
	}
	if resp.Stdout != stdin || resp.TimedOut || resp.Truncated {
		t.Fatalf("unexpected stdout or flags: %#v", resp)
	}
}

func TestRunArgvTimeoutKillsProcessGroup(t *testing.T) {
	started := time.Now()
	resp := runArgv(helperArgv("sleep"), nil, 50*time.Millisecond)
	if !resp.TimedOut || resp.ExitCode == nil || *resp.ExitCode != 124 || resp.Error == "" {
		t.Fatalf("unexpected timeout response: %#v", resp)
	}
	if elapsed := time.Since(started); elapsed > 3*time.Second {
		t.Fatalf("timed-out child was not killed promptly: %v", elapsed)
	}
}

func TestRunArgvTruncatesEachOutput(t *testing.T) {
	resp := runArgv(helperArgv("output"), nil, 5*time.Second)
	if resp.Error != "" || resp.ExitCode == nil || *resp.ExitCode != 0 || !resp.Truncated {
		t.Fatalf("unexpected output response: %#v", resp)
	}
	if len(resp.Stdout) != maxOutputBytes || len(resp.Stderr) != maxOutputBytes {
		t.Fatalf("output sizes = %d, %d", len(resp.Stdout), len(resp.Stderr))
	}
	if strings.ContainsAny(resp.Stdout, "e") || strings.ContainsAny(resp.Stderr, "o") {
		t.Fatal("stdout and stderr were mixed")
	}
}

func TestRunArgvStartFailureIsNotSuccess(t *testing.T) {
	resp := runArgv([]string{"/definitely/not/a/program"}, nil, time.Second)
	if resp.Error == "" || resp.ExitCode != nil {
		t.Fatalf("start failure looked successful: %#v", resp)
	}
}
