# Operating incremental snapshots

This is an opt-in storage format. Markdown and the configured ontology remain authoritative. Keep the existing binary, data directory and monitoring state available for rollback. Use a separate port, data directory and log directory for a parallel trial.

```sh
mvn verify
java -Xmx4g -jar target/lexikant.jar ./wiki --ontology ./wiki/ontology.yaml \
  --snapshots --data ./wiki.snapshots --log ./wiki.trial.log --port 8766
```

Choose local storage outside the wiki. Leave space for the active build, an unpublished build, a rollback build, temporary files, Lucene merges and logs. A replacement checks free space against the active store plus 25 percent and checks a minimum reserve during import. This estimate cannot predict growth or filesystem overhead. Check inode and watcher limits separately. Keep the API key and monitoring directory outside disposable data. Stop one writer before reusing its directories.

## Startup and freshness

The first import exposes health while other endpoints report that the index is building. On restart a compatible published revision can answer immediately. The watcher starts before reconciliation. Add `--strict` to finish verification before opening the HTTP listener. A failed strict startup exits with an error. On the first reconciliation of a reopened build the engine checks modification times and sizes, applies detected edits, then verifies every file by digest. A fast pass can publish an intermediate consistent revision. Wait for `last_verified_at` before assuming all offline edits are visible.

| Health status field | Meaning |
|---|---|
| `revision` | Physical build UUID and transaction sequence |
| `published_at` | Time recorded for the published revision |
| `reconciling` | A source check is underway |
| `last_verified_at` | Last successful complete scan in this process, initially null |
| `pending_count` | Queued paths and active batch size. A queued full sweep counts as one item. |
| `oldest_pending_at` | First queued event waiting for the writer |
| `event_sequence`, `verified_sequence` | Queued batch sequence and last full-scan boundary in this process |
| `publication_wait_us`, `publication_held_us` | Time waiting for and holding the most recent publication lock, in microseconds |
| `fallback_count`, `last_fallback_ms`, `last_fallback_reason` | Number of incremental updates requiring a replacement in this process, duration and cause of the last attempt |
| `error`, `watch_error`, `ontology_error` | Last update, watcher and ontology problems |

A quiet interval of 150 ms coalesces saves, with a 500 ms maximum wait. Overflow, lost watches and directory changes request reconciliation. Periodic digest sweeps also detect replacements preserving size and modification time. A disappeared or replaced root blocks live updates. At restart, an empty directory with a different filesystem identity at the same path cannot supersede a known build. The ten-minute verification schedule runs independently of the watcher, including after watch registration fails. Investigate mount errors before restarting. Fix invalid ontology edits in the source file. The last accepted ontology stays in use during a failed live reload.

Ordinary changes replace the altered page documents and re-resolve affected sources. Above 10,000 dependent sources or an estimated 64 MiB of delta writes the engine stages a replacement. Changes to the ontology, effective language or German dictionary membership can also require a replacement. Files over 8 MiB fail with a path-specific diagnostic. No pages are silently omitted for size.

After a failed change the next batch triggers a digest sweep, including paths omitted from the latest notification. The last good revision remains readable while an invalid source file is repaired, provided both stores still agree.

## Query limits

Use smaller pages or narrower filters if a read exceeds its budget. Snapshot name resolution returns up to 500 matches per page and supports a cursor. Neighbor traversal has a 500-result cap and a 100,000-edge work budget. Check `capped` before treating a traversal as complete. Four pooled SQL readers allow two seconds for acquisition. SQL queries, relation scans and Lucene collection share a cooperative 15-second deadline. A single blocking I/O operation can exceed it. The reader limits accumulated string reads to 33,554,432 UTF-16 code units. The service limits a serialized tool result to 64 MiB. Allow additional memory for JSON encoding and transport framing.

## Publication and recovery

- `CURRENT` selects a directory beneath `builds/`. The graph stores the expected document count, including empty-page placeholders. Publication and restart check that count against live Lucene documents. A replacement writes its manifest before atomically changing this pointer. A separate `PREVIOUS` pointer can recover a compatible prior build. The engine can retire an older rollback directory after a successful switch.
- `STAGING` identifies an interrupted import. A compatible checkpoint verifies its input before resuming the ordered parse, resolution or validation pass. Dictionary construction and search indexing restart together. Incompatible or damaged checkpoints can leave unreferenced directories for inspection.
- For an incremental update H2 selects the authoritative Lucene revision. If a crash leaves a newer Lucene commit, the engine reopens the matching commit before applying more changes. A failure with an uncertain SQL outcome stops serving reads until recovery. Restart with the same configuration to recover the durable pair.
- A damaged or incompatible snapshot cannot serve. If no compatible rollback build is available the server stages a new import. Do not mix files from different builds. Preserve failed builds when diagnosing disk or integrity problems.

For rollback stop the trial and start the previous binary with its original configuration and original data directory. Its startup requires enough memory for a full import. For wikis beyond that capacity, keep a known working snapshot binary and its matching directory on a separate port. A fresh empty directory with the snapshot binary forces a bounded full reimport. Never open a snapshot directory with an older binary.

## Validation

Compare graph and search results on scratch copies before switching traffic. [Benchmark instructions](scaling-benchmark.md) include reference comparison, abrupt process termination and mixed REST/MCP traffic. The [scaling plan](scaling-plan.md) defines the remaining capacity and soak gates. Local development measurements alone do not establish production capacity.
