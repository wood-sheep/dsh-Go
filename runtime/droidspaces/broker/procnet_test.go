package main

import (
	"fmt"
	"strings"
	"testing"
)

const procNetHeader = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt uid timeout inode\n"

func procNetRow(localPort, remotePort int, uid string) string {
	return fmt.Sprintf("0: 0100007F:%04X 0100007F:%04X 01 00000000:00000000 00:00000000 00000000 %s 0 12345\n", localPort, remotePort, uid)
}

func TestScanProcNet(t *testing.T) {
	clientPort, serverPort := 50000, defaultListenPort()
	input := procNetHeader +
		procNetRow(1234, 5678, "0") +
		procNetRow(clientPort, serverPort, "10175")
	uid, ok := scanProcNet(strings.NewReader(input), clientPort, serverPort)
	if !ok || uid != 10175 {
		t.Fatalf("scanProcNet() = %d, %v", uid, ok)
	}
	if _, ok := scanProcNet(strings.NewReader(input), clientPort+1, serverPort); ok {
		t.Fatal("matched the wrong socket")
	}
}

func TestScanProcNetRejectsMalformedUID(t *testing.T) {
	input := procNetHeader + procNetRow(50000, defaultListenPort(), "not-a-uid")
	if _, ok := scanProcNet(strings.NewReader(input), 50000, defaultListenPort()); ok {
		t.Fatal("malformed uid was accepted")
	}
}

func TestParseProcPort(t *testing.T) {
	if got, ok := parseProcPort("0100007F:C350"); !ok || got != 50000 {
		t.Fatalf("parseProcPort() = %d, %v", got, ok)
	}
	for _, value := range []string{"", "0100007F", "0100007F:", "0100007F:xyz", "0100007F:0000", "0100007F:10000"} {
		if _, ok := parseProcPort(value); ok {
			t.Fatalf("parseProcPort(%q) unexpectedly succeeded", value)
		}
	}
}

func TestLookupRejectsInvalidPorts(t *testing.T) {
	if _, err := lookupClientUID(0, defaultListenPort(), nil); err == nil {
		t.Fatal("zero client port was accepted")
	}
	if _, err := lookupClientUID(50000, defaultListenPort(), []string{"/definitely/missing"}); err == nil {
		t.Fatal("missing proc data was accepted")
	}
}

func defaultListenPort() int { return 18788 }
