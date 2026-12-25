# Distributed KV Store

A replicated key-value store in Java, built from scratch to learn how systems like etcd keep data safe
when machines fail. Three nodes agree on every write using the [Raft](https://raft.github.io/raft.pdf)
consensus algorithm, so the cluster keeps working, and keeps every confirmed write, when any one node dies.

**Guarantee:** reads and writes are linearizable. Once a write is confirmed, every later read sees it,
whichever node fails. During a network split, the side with the majority keeps working and the other side
refuses requests rather than return stale data (CP in the CAP theorem).

## How it works

```mermaid
graph TD
    Client -->|"1. PUT name=Alice"| Leader

    subgraph "Raft cluster (gRPC)"
        Leader -->|2. append and fsync| L1[(Log)]
        Leader -->|3. replicate| F1[Follower]
        Leader -->|3. replicate| F2[Follower]
        F1 -->|4. append and fsync| L2[(Log)]
        F2 -->|4. append and fsync| L3[(Log)]
    end

    Leader -->|"5. confirmed once 2 of 3 have it on disk"| Client
```

| Part | What it does |
| --- | --- |
| [RaftNode.java](app/src/main/java/com/distributed/kv/RaftNode.java) | Elections, log replication, majority commit, safe reads |
| [WAL.java](app/src/main/java/com/distributed/kv/WAL.java) | Write-ahead log with checksums, plus the term and vote that must survive a restart |
| [BPlusTree.java](app/src/main/java/com/distributed/kv/BPlusTree.java) | The in-memory index the log is applied to |
| [Server.java](app/src/main/java/com/distributed/kv/Server.java) | gRPC API on port 9090, JSON status page on port 8080 |
| [Client.java](app/src/main/java/com/distributed/kv/Client.java) | Command line client that finds the leader by itself |
| [go-kv-exporter](go-kv-exporter/main.go) | Go sidecar that turns the status page into Prometheus metrics |

## Run it

You need Docker, and Java 17 or newer for the client.

```bash
docker compose up -d --build

./gradlew -q runClient --args="9091,9092,9093 PUT name Alice"
./gradlew -q runClient --args="9091,9092,9093 GET name"

curl localhost:8081/status    # Also 8082 and 8083. Shows who leads.
docker compose stop node1     # Any one node can go; reads and writes carry on
```

### On Kubernetes

[k8s/kv-store.yaml](k8s/kv-store.yaml) runs the cluster as a StatefulSet, with the metrics sidecar in each
pod and a volume per node. Build both images and load them into your cluster, for example on MicroK8s:

```bash
docker build -t kv-store:latest .
docker build -t kv-exporter:latest go-kv-exporter
docker save kv-store:latest kv-exporter:latest -o kv-images.tar
microk8s ctr image import kv-images.tar

microk8s kubectl create namespace kv
microk8s kubectl -n kv apply -f k8s/kv-store.yaml
KUBECTL="microk8s kubectl -n kv" k8s/demo.sh
```

[The demo](k8s/demo.sh) kills the leader, then every pod at once, and checks that nothing was lost:

```text
1. kv-1 leads. Write through it.
2. Kill kv-1 and write again straight away.
  took 1553 ms, including the election and starting the client
  before-1798177719 = 1
  during-1798177719 = 2
  kv-0 leads now
3. Kill every pod at once. The data has to come back from disk.
  before-1798177719 = 1
  during-1798177719 = 2
Nothing was lost.
```

Each pod serves metrics on port 9100: `kv_up`, `raft_is_leader`, `raft_current_term`, `raft_commit_index`,
`raft_last_log_index`, and `kv_write_duration_seconds` for write latency.

## What went wrong on the way

**Split brain.** The first replicated version had no elections. Killing the leader made both other nodes
promote themselves. Each accepted different writes and the data diverged for good. Raft elections fixed
that: a node needs votes from a majority, and each node votes once per term.

**Elections were not enough.** The next version elected a leader properly but still lost data, because:

- The leader reported success even if no follower had received the write.
- Votes were only in memory, so a restarted node could vote twice in one term.
- Followers accepted data from a leader that had already been replaced.
- Any node answered reads, so a client could read old data.

A cut-off leader does not know it has been replaced, so two nodes can both believe they lead for a while.
What Raft guarantees is that only one of them can *commit*. That takes a replicated log with indexes and
terms, a majority on disk before confirming, and a check with the majority before each read.

**Dead pods go silent.** On Kubernetes, a killed pod's address does not refuse connections, it just stops
answering, and the replacement gets a new address. The client used to wait ten seconds on the dead one.
Short connection timeouts and a one-second DNS cache fixed it.

## Tests

```bash
./gradlew test
```

- **[LinearizabilityTest](app/src/test/java/com/distributed/kv/LinearizabilityTest.java)** runs six clients
  while nodes crash, links break, and messages are lost, delayed and repeated. Then it checks that all the
  answers fit one valid order of events. This is the idea behind [Jepsen](https://jepsen.io), in one file.
- **[RaftNodeTest](app/src/test/java/com/distributed/kv/RaftNodeTest.java)** covers each safety rule on its
  own, including the case in figure 8 of the Raft paper.
- **[WALTest](app/src/test/java/com/distributed/kv/WALTest.java)** cuts the last log write short at every
  possible byte and checks that recovery works.

To check the tests themselves, nine safety rules were broken one at a time, such as skipping the majority
check or voting twice. The tests caught all nine.

## Performance

Three nodes in Docker on one Windows PC (WSL2), one client sending one request at a time, 100-byte values.
Range over three runs of 2,000 requests each:

| Operation | Mean | 99th percentile |
| --- | --- | --- |
| Write (on disk on at least 2 of 3 nodes) | 4.3 to 5.8 ms | 8.3 to 11.8 ms |
| Read (leadership confirmed with a majority) | 1.1 to 1.9 ms | 2.2 to 3.0 ms |

The B+ tree alone takes about 0.7 µs per insert and 0.9 µs per lookup with a million keys.

Reproduce with `./gradlew -q runClient --args="9091,9092,9093 BENCHMARK 2000"` and `./gradlew -q runTreeBenchmark`.

## Limits

What a production system like etcd has and this does not:

- **Snapshots.** The log is never compacted, so disk use, memory and restart time grow with every write.
- **Changing members.** The node list is fixed when the cluster starts.
- **Batching.** Each write gets its own fsync, which limits throughput.
- **Duplicate detection.** If a connection drops mid-write, the client's retry can apply the same write twice.
- **Pre-vote.** A node that was cut off returns with a higher term and can force one needless election.
- **Security.** No authentication or encryption. Do not expose it to a network you do not trust.

## License

MIT. Use this to learn from my mistakes.
