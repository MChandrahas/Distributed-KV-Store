package main

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func scrape(url string) string {
	w := httptest.NewRecorder()
	handler(url).ServeHTTP(w, httptest.NewRequest("GET", "/metrics", nil))
	return w.Body.String()
}

func TestReportsStatus(t *testing.T) {
	store := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		fmt.Fprint(w, `{"leader":true,"leaderId":"kv-0.kv:9090","term":7,"commitIndex":41,"lastLogIndex":42,"writes":4,"writeSeconds":0.5}`)
	}))
	body := scrape(store.URL)
	for _, want := range []string{"kv_up 1", "raft_is_leader 1", "raft_current_term 7", "raft_commit_index 41",
		"raft_last_log_index 42", "kv_write_duration_seconds_count 4", "kv_write_duration_seconds_sum 0.5"} {
		if !strings.Contains(body, want+"\n") {
			t.Errorf("missing %q in:\n%s", want, body)
		}
	}

	// A dead node must not go on being reported as leader.
	store.Close()
	body = scrape(store.URL)
	if !strings.Contains(body, "kv_up 0\n") || strings.Contains(body, "raft_is_leader") {
		t.Errorf("wrong metrics for a dead node:\n%s", body)
	}
}
