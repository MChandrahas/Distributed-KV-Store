// Sidecar that turns the KV store's JSON status page into Prometheus metrics.
package main

import (
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"os"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promhttp"
)

type status struct {
	Leader       bool    `json:"leader"`
	Term         float64 `json:"term"`
	CommitIndex  float64 `json:"commitIndex"`
	LastLogIndex float64 `json:"lastLogIndex"`
	Writes       float64 `json:"writes"`
	WriteSeconds float64 `json:"writeSeconds"`
}

var (
	up          = desc("kv_up", "1 if the KV store answered, 0 otherwise")
	isLeader    = desc("raft_is_leader", "1 if this node believes it is the leader")
	currentTerm = desc("raft_current_term", "Current Raft term; each election raises it")
	commitIndex = desc("raft_commit_index", "Last log entry known to be on a majority of nodes")
	lastIndex   = desc("raft_last_log_index", "Last log entry on this node's disk")
	// Average write latency: rate(sum) / rate(count)
	writeLatency = desc("kv_write_duration_seconds", "Time to replicate and commit writes this node led")
)

func desc(name, help string) *prometheus.Desc {
	return prometheus.NewDesc(name, help, nil, nil)
}

// exporter asks the store on every scrape, so it never reports old values for a dead node.
type exporter struct {
	url    string
	client *http.Client
}

func (e exporter) Describe(ch chan<- *prometheus.Desc) {
	for _, d := range []*prometheus.Desc{up, isLeader, currentTerm, commitIndex, lastIndex, writeLatency} {
		ch <- d
	}
}

func (e exporter) Collect(ch chan<- prometheus.Metric) {
	gauge := func(d *prometheus.Desc, v float64) {
		ch <- prometheus.MustNewConstMetric(d, prometheus.GaugeValue, v)
	}
	s, err := e.fetch()
	if err != nil {
		log.Println("KV store did not answer:", err)
		gauge(up, 0)
		return
	}
	leader := 0.0
	if s.Leader {
		leader = 1
	}
	gauge(up, 1)
	gauge(isLeader, leader)
	gauge(currentTerm, s.Term)
	gauge(commitIndex, s.CommitIndex)
	gauge(lastIndex, s.LastLogIndex)
	ch <- prometheus.MustNewConstSummary(writeLatency, uint64(s.Writes), s.WriteSeconds, nil)
}

func (e exporter) fetch() (s status, err error) {
	resp, err := e.client.Get(e.url)
	if err != nil {
		return s, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return s, fmt.Errorf("status page returned %s", resp.Status)
	}
	return s, json.NewDecoder(resp.Body).Decode(&s)
}

func handler(url string) http.Handler {
	registry := prometheus.NewRegistry()
	registry.MustRegister(exporter{url, &http.Client{Timeout: 2 * time.Second}})
	return promhttp.HandlerFor(registry, promhttp.HandlerOpts{})
}

func main() {
	url := os.Getenv("TARGET_URL")
	if url == "" {
		url = "http://localhost:8080/status"
	}
	http.Handle("/metrics", handler(url))
	log.Println("Exporting", url, "on :9100/metrics")
	log.Fatal(http.ListenAndServe(":9100", nil))
}
