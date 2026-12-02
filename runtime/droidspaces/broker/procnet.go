package main

import (
	"bufio"
	"fmt"
	"io"
	"os"
	"strconv"
	"strings"
)

// lookupClientUID finds the accepted socket in /proc/net/tcp{,6}. Any lookup
// failure denies the request; an absent UID is never treated as root.
func lookupClientUID(clientPort, serverPort int, paths []string) (int, error) {
	if clientPort < 1 || clientPort > 65535 || serverPort < 1 || serverPort > 65535 {
		return -1, fmt.Errorf("invalid socket ports")
	}
	for _, path := range paths {
		f, err := os.Open(path)
		if err != nil {
			continue
		}
		uid, ok := scanProcNet(f, clientPort, serverPort)
		f.Close()
		if ok {
			return uid, nil
		}
	}
	return -1, fmt.Errorf("socket %d -> %d not found in /proc/net", clientPort, serverPort)
}

func scanProcNet(r io.Reader, clientPort, serverPort int) (int, bool) {
	scanner := bufio.NewScanner(r)
	scanner.Buffer(make([]byte, 64*1024), 1<<20)
	first := true
	for scanner.Scan() {
		if first {
			first = false
			continue
		}
		fields := strings.Fields(scanner.Text())
		if len(fields) < 8 {
			continue
		}
		localPort, okLocal := parseProcPort(fields[1])
		remotePort, okRemote := parseProcPort(fields[2])
		if !okLocal || !okRemote || localPort != clientPort || remotePort != serverPort {
			continue
		}
		uid, err := strconv.Atoi(fields[7])
		if err == nil && uid >= 0 {
			return uid, true
		}
	}
	return 0, false
}

func parseProcPort(field string) (int, bool) {
	colon := strings.LastIndexByte(field, ':')
	if colon < 0 || colon == len(field)-1 {
		return 0, false
	}
	port, err := strconv.ParseUint(field[colon+1:], 16, 16)
	if err != nil || port == 0 {
		return 0, false
	}
	return int(port), true
}
