package main

import (
	"bytes"
	"errors"
	"fmt"
	"os/exec"
	"strings"
	"syscall"
	"time"
)

const maxOutputBytes = 1 << 20

type cappedWriter struct {
	buf       bytes.Buffer
	seen      int64
	truncated bool
}

func (w *cappedWriter) Write(p []byte) (int, error) {
	w.seen += int64(len(p))
	if len(p) == 0 {
		return 0, nil
	}
	remaining := maxOutputBytes - w.buf.Len()
	if remaining <= 0 {
		w.truncated = true
		return len(p), nil
	}
	if len(p) > remaining {
		w.buf.Write(p[:remaining])
		w.truncated = true
		return len(p), nil
	}
	w.buf.Write(p)
	return len(p), nil
}

// runArgv executes one argv directly. In particular, no /bin/sh, shell -c,
// string concatenation, caller environment, or caller working directory exists
// anywhere on this path.
func runArgv(argv []string, stdin *string, timeout time.Duration) response {
	cmd := exec.Command(argv[0], argv[1:]...)
	cmd.Dir = "/"
	cmd.Env = []string{
		"HOME=/root",
		"LANG=C.UTF-8",
		"PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/system/bin:/system/xbin",
		"ANDROID_ROOT=/system",
		"ANDROID_DATA=/data",
	}
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	if stdin != nil {
		cmd.Stdin = strings.NewReader(*stdin)
	}
	stdout := &cappedWriter{}
	stderr := &cappedWriter{}
	cmd.Stdout = stdout
	cmd.Stderr = stderr
	if err := cmd.Start(); err != nil {
		return response{Error: "exec start failed: " + err.Error()}
	}

	done := make(chan error, 1)
	go func() { done <- cmd.Wait() }()
	timer := time.NewTimer(timeout)
	defer timer.Stop()
	var waitErr error
	timedOut := false
	select {
	case waitErr = <-done:
	case <-timer.C:
		timedOut = true
		// Setpgid makes the child the leader of a new process group. Kill the
		// whole group, then always reap the direct child before responding.
		if err := syscall.Kill(-cmd.Process.Pid, syscall.SIGKILL); err != nil && !errors.Is(err, syscall.ESRCH) {
			return response{Error: "timeout kill failed: " + err.Error(), TimedOut: true}
		}
		waitErr = <-done
	}

	code, codeErr := exitCode(waitErr)
	if codeErr != nil {
		return response{
			ExitCode:  &code,
			Stdout:    stdout.buf.String(),
			Stderr:    stderr.buf.String(),
			TimedOut:  timedOut,
			Truncated: stdout.truncated || stderr.truncated,
			Error:     "exec wait failed: " + codeErr.Error(),
		}
	}
	if timedOut {
		code = 124
	}
	resp := response{
		ExitCode:  &code,
		Stdout:    stdout.buf.String(),
		Stderr:    stderr.buf.String(),
		TimedOut:  timedOut,
		Truncated: stdout.truncated || stderr.truncated,
	}
	if timedOut {
		resp.Error = fmt.Sprintf("command timed out after %s", timeout)
	}
	return resp
}

func exitCode(err error) (int, error) {
	if err == nil {
		return 0, nil
	}
	var exitErr *exec.ExitError
	if !errors.As(err, &exitErr) {
		return 0, err
	}
	if status, ok := exitErr.Sys().(syscall.WaitStatus); ok && status.Signaled() {
		return 128 + int(status.Signal()), nil
	}
	return exitErr.ExitCode(), nil
}
