package main

import (
	"fmt"
	"net/http"
	"sync/atomic"
)

// Answers given to the broker, in the text format Prometheus reads
type counters struct {
	verify, acl struct{ granted, denied, failed atomic.Int64 }
}

func (c *counters) serve(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "text/plain; version=0.0.4")
	fmt.Fprintln(w, "# TYPE gov_mqtt_auth_total counter")
	line := func(check, result string, n int64) {
		fmt.Fprintf(w, "gov_mqtt_auth_total{check=%q,result=%q} %d\n", check, result, n)
	}
	line("verify", "granted", c.verify.granted.Load())
	line("verify", "denied", c.verify.denied.Load())
	line("verify", "error", c.verify.failed.Load())
	line("acl", "granted", c.acl.granted.Load())
	line("acl", "denied", c.acl.denied.Load())
}
