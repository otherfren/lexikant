# Scaling Lexikant to 10 GB of Markdown

**Status** · Implementation and qualification plan, 18 December 2026. Original baseline `bebd7af`. The default server retains full rebuilds. The opt-in [snapshot mode](snapshots.md) implements staged imports, incremental changes, restart recovery and bounded queries. [Development measurements](scaling-benchmark.md) document early results. The production capacity and soak gates remain open.

[Current design](design.md) · [REST contract](openapi.yaml) · [Build and operations](../README.md) · [Java sources](../src/main/java/io/github/otherfren/lexikant/)

## Implementation and evidence

| Phase | Implemented | Local evidence |
|---|---|---|
| 0 – Reference | Deterministic fixtures, fingerprints, per-phase metrics, native memory and GC logs, per-type profiles | Liberty in both languages and the 54-file Chemistry pilot match the reference. Synthetic multilingual tests cover ambiguous aliases. |
| 1 – Full import | Disk inventory, bounded parser workers, streamed graph and search construction, indexed lookups, resumable checkpoints | Both sizes that exhausted the original 1 GiB heap now import. One earlier format completed the synthetic 5 GB fixture. |
| 2 – Recovery | Versioned build pointers, rollback, paired revisions, metadata scan and full digest verification, optional strict startup | Process restarts, invalid manifests, corrupt commits, missing dictionaries, same-time replacements and missing or replaced wiki roots |
| 3 – Changes | Dirty paths, reverse dependencies, edge contributions, incremental counts, staged fallback | Seeded edit sequences and batches of 1,000 and 10,000 files. An alias change with 100,000 sources preserved consistent reads. |
| 4 – Publication | Private Lucene reader, live document count verification, SQL durability barrier, retained commits and dictionary refresh | Twelve process termination points, injected write failure and incremental comparisons with clean imports |
| 5 – Reads | Pooled leases, read deadlines, bounded relation filters, continuation tokens and disk-backed usage counters | Cross-transport continuation, deep result windows, mixed service tests and a 32-client test |

The [qualification runner](scaling-benchmark.md#automated-checks) separates smoke tests, both capacity stages and the 24-hour soak. The current development host falls below the reference RAM specification. The 5 GB results on the current format, 10 GB results, long-run stability and comparison with a real Magonia export remain unverified. Keep the rollout opt-in until those checks are reviewed.

## Decision and scope

Keep Markdown and the supplied ontology authoritative, one read-only wiki per process, with local embedded storage. Start with H2 and Lucene. Make the first import bounded in memory, reopen a consistent published snapshot on restart and make routine updates proportional to changed content and affected links. Keep the existing full builder as a correctness reference on small corpora.

Deliver a measured 5 GB milestone for Magonia, then qualify **10 GB, 2 million pages and 50 million distinct graph edges together**. These limits apply to input Markdown bytes, actual pages and edges after resolution and deduplication. Count raw references and indexed sections separately. Binary attachments, media archives, multiple wiki federation and distributed writes are outside this capacity target.

### Baseline and uncertainty

A local engine-only run on the English Liberty export at wiki_forge revision `acbc837f` used Java 25, a 1 GiB maximum heap, a fresh data directory and two consecutive builds. It excluded HTTP traffic and the watcher.

| Observation | Result |
|---|---:|
| Markdown files and bytes | 4,379 and 28,565,771 |
| Edges and findings | 72,208 and 12 |
| First build and second build | 5.85 s and 4.93 s |
| Peak process RSS through both builds | about 634 MiB |
| H2 file and Lucene directory after two builds | 161 MB and 28 MB |
| Additional live heap in a separate probe, parsed pages or finished graph held individually | about 81 MB or 79 MB |

The heap readings were taken after requesting garbage collection and are approximate. They do not measure simultaneous peak allocations. At Liberty’s mean page size, 5 GB implies about 766,000 pages. Scaling the retained page sample alone gives roughly 14 GB. This motivates streaming. Do not extrapolate RSS, import throughput or storage guarantees from a single small sample. The current development host has about 25 GiB of RAM. Use a separate qualification host for the larger targets.

### Proposed acceptance budgets

Use an 8-core reference machine with 32 GiB RAM, local NVMe storage and JDK 21 or the deployed newer JDK. Record the exact CPU, filesystem, Java flags and dependency versions. Use `-Xmx8g` for the main runs and try `-Xmx4g` separately. Provision 250 GB free for qualification and measure the actual peak before recommending a production volume. GB is decimal, GiB is binary.

| Metric | 5 GB milestone | 10 GB qualification |
|---|---:|---:|
| Fixture pages / distinct edges | 1 million / 25 million | 2 million / 50 million |
| First import, empty data directory to queryable | ≤ 60 min | ≤ 120 min |
| Valid snapshot restart to first successful page and search response, warm filesystem cache | < 10 s | < 10 s |
| Ordinary single-file edit to visibility in both stores, p95 | < 1 s | < 1 s |
| Typical section search, first 10 hits, p95 | < 200 ms | < 200 ms |
| Page lookup and first page of links, p95 | < 100 ms | < 100 ms |
| Peak heap in use / process RSS under load | ≤ 8 GiB / 20 GiB | ≤ 8 GiB / 24 GiB |
| Mixed-generation responses or unexplained differences from reference | 0 | 0 |

An ordinary edit changes one existing page of at most 16 KiB, at most 50 references and no global analyzer settings, with at most 100 dependent pages. Time from completed file replacement, including debounce. Report high-fanout edits, cold-cache starts, background reconciliation and the largest supported page separately. A startup measurement must include the age of the served snapshot and time to verified freshness.

## Original bottlenecks and owners

| Code | Current cost | Intended change |
|---|---|---|
| `Main`, `Engine.open/rebuild/swap` | Always rebuilds, starts watching after first build, can wipe derived stores on open failure | Versioned snapshot selection, recovery and queued changes during import |
| `VaultReader.read`, `PageParser` | Collects paths and parsed pages, retains raw text and rendered sections | Stream discovery into a disk-backed inventory, parse one bounded batch |
| `GraphBuilder.run`, `LinkResolver` | Holds nodes, name maps, links, duplicate groups and findings in heap | Indexed lookups, durable reference occurrences and targeted validation |
| `H2Store.prepare/insert` | Alternate full schemas, corpus-sized JDBC batches and one build transaction | Separate staging directory for imports, bounded writes and small transactions for edits |
| `SearchIndex.prepare` | Lucene CREATE, a document per section and a corpus-derived German dictionary | Persistent writer, per-page updates and versioned analysis inputs |
| `WikiWatcher` | Collapses paths into a boolean and triggers full rebuild after 500 ms of quiet | Bounded dirty-path queue, maximum wait and reconciliation |
| `Tools`, `H2Store` | Serialized reads, broad relation filters and dangling findings materialized in memory | Bounded queries, pooled readers and stable pagination |
| `OntologyMonitor`, `Statistics` | Whole-graph checks and growing per-page counters | Persisted aggregates and bounded telemetry |

## Delivery sequence

### 0. Establish a repeatable reference

[Import benchmark and initial measurements](scaling-benchmark.md)

1. Add an opt-in benchmark runner under `src/test` and a documented launcher under `scripts/`. Keep multi-GB fixtures out of source control and the normal Maven test suite. Refuse to overwrite nonempty input or production data directories.
2. Run `mvn test` and capture the current behavior on both Liberty exports, when available. Run with the wiki’s own ontology. Record known findings rather than assuming a clean baseline. Add a small synthetic Magonia fixture with Greek, Arabic, Hebrew, Japanese, accented Latin, transliterations and aliases shared by different entity types.
3. Generate deterministic corpora from a recorded seed. Vary bytes, pages, sections and links independently. Use distinct content and skewed link distributions. Include 100,000 inbound references to one hub, duplicate titles, broken links, isolated components and deep chains. Report actual resolved counts and reject undersized runs.
4. Instrument discovery, read, YAML, resolution, validation, SQL writes, Lucene analysis, merge, publish and reconciliation separately. Record wall time, bytes, rows, heap after GC, RSS, GC pauses, native memory, I/O, open handles, disk high-water mark, queue depth and oldest unapplied event. Keep results as JSON with revision, seed and machine metadata. Avoid logging page contents.

**Exit** — Repeated runs reproduce sorted node, property, edge and finding records. Store expected API examples and ranked hits for a fixed query set. Measure 30 MB, 100 MB, 250 MB and 1 GB before optimizing. Stop a baseline run at its resource budget and record the failure.

### Workloads to keep distinct

| Wiki | Stress case | Assertion |
|---|---|---|
| Liberty | German compounds, English aliases and dense citations | Compare both exports independently. Retain distinct source locators after deduplication. |
| Chemistry | Case-sensitive formula aliases, short symbols, LaTeX and many links to common substances | Resolve `CO` and `Co` separately. Check search recall independently from link resolution. Track section and posting counts per MB. |
| Magonia | Shared names across languages, competing identifications and high-degree entities | Retain unresolved alternatives. Measure how many unchanged source pages a new alias forces the resolver to revisit. |

For Chemistry, capture bytes, sections, distinct links, alias counts and compressed size by page type from the planned 50-page pilot. Repeat across additional topics before weighting the synthetic mix. Keep a textbook-scale workload separate from a hypothetical bulk substance catalog. A source database used for identifiers does not imply one wiki page per record.

### 1. Bound the full import

Keep the existing serving directory untouched while building a new one. Use one writer per store. Start with two parser workers and a queue limited by both page count and estimated bytes. Tune only after profiling.

| Pass | Work | Memory bound |
|---|---|---|
| Inventory | Walk the wiki with the current ignore rules. Store relative paths and file metadata on disk. Scan this table in deterministic path order. | Directory traversal plus a bounded cursor |
| Parse | Read each stable file, compute a digest, parse once, persist text, metadata, names, ordered sections, raw link occurrences and local findings. | Initially 128 pages or 16 MiB of input per batch, whichever comes first |
| Resolve | Once all names exist, resolve references in ordered chunks. Build canonical edges, contributions, degree counts and global findings. | Indexed joins or bounded lookups, no global Java map |
| Search | Stream stored sections into Lucene after selecting the analyzer and dictionary. Include a document for a page with no sections. | Explicit writer buffer and bounded merge concurrency |
| Verify | Compare actual counts, consistency checks, representative queries and findings. Replay changes received during import before publication. | Streaming checksums and small samples |

Flush and clear JDBC batches every 5,000 rows or 8 MiB of bound values initially. Commit chunks only inside an unpublished staging database. Keep a last-completed pass and path so interruption can restart a pass idempotently. Reconcile source changes before resuming. Cap total in-flight bytes across workers. Process oversized pages alone with a documented upper bound and explicit path-specific failure beyond it. Never silently omit a page.

Persist source text once for exact `wiki_get` responses. Measure the cost of storing rendered section text as well. A later optimization can reconstruct it from immutable stored content using the same parser version. Reading a changed Markdown file directly during a request would violate snapshot consistency.

**Exit** — At 1 GB the new import matches the reference where the original completes. At 5 GB it completes within the heap budget. A forced interruption leaves the serving version intact. Doubling input must not double retained page or graph objects.

### 2. Make snapshots durable and restartable

Use a layout such as `data/builds/<build-id>/{graph.mv.db,index/,manifest.json}` with an atomic `CURRENT` pointer and the existing process lock at the root. A build ID selects the physical directory. A revision identifies an incremental transaction inside it. Keep statistics, logs, API keys and the accepted ontology baseline outside disposable builds.

- Record wiki identity, schema version, parser and analyzer versions, ontology digest, language override, effective language, dictionary digest and build ID. Store the current revision in H2 and matching Lucene commit metadata. Use 64-bit counts for bytes, rows and sequence numbers.
- Verify both stores before publishing. Flush the completed manifest, atomically replace the pointer on the same filesystem and ensure directory durability where supported. Serve requests through a single snapshot handle. Drain readers before reclaiming old files.
- On restart, verify identity, compatibility and the matching Lucene commit before allowing reads. Start watching before reconciliation. Expose `revision`, `published_at`, `reconciling`, `last_verified_at`, pending count and last error through health. A verified snapshot can serve during reconciliation with its freshness visible. Provide a strict mode that waits for the source scan.
- If the wiki identity or configuration is incompatible, keep health available and rebuild before serving that configuration. Retain the last valid ontology on an invalid live edit. Replace automatic wiping on open failure with quarantine and explicit recovery. A broken snapshot must never trigger deletion of the wiki or the last usable build.
- Compare path, size and timestamps for a fast scan. Use content digests to confirm changes and a complete background digest sweep to catch same-size, same-time replacements. Record the last completed sweep. Never infer mass deletion from an incomplete scan or unavailable mount.

**Exit** — Restart without reparsing the corpus on the critical path. Exercise offline edits, missing or corrupt manifests, incompatible versions, a lost index and abrupt termination on either side of pointer replacement. Report time to first read and time to complete verification independently.

### 3. Track the dependencies of each edit

Introduce a `ChangeSet` containing dirty paths and a monotonic sequence. Coalesce editor saves and rename pairs. Start with a 150 ms quiet period and a 500 ms maximum wait for ordinary edits. Queue events during a build, including changes under newly created directories. On overflow, lost watches, restart or a queue over budget, mark the affected subtree for reconciliation. Use a periodic sweep as a backstop. Verify file metadata before and after reading, retry unstable files and defer apparent deletes until rename bursts settle.

Add the following logical records. Reuse existing tables where possible. Measure both path strings and numeric internal IDs, retaining relative path as the public identifier.

| Record | Key or index | Purpose |
|---|---|---|
| File inventory | unique path, digest, last seen scan | Detect changes and committed deletions |
| Name binding | normalized key, kind, page ID, type | Resolve paths with and without extension, title, alias and stem |
| Reference occurrence | source ID and ordinal, reverse index on normalized target spelling | Find dependents even when a link is currently dangling, ambiguous or shadowed |
| Edge contribution | occurrence ID, canonical edge key, original source, section and order | Preserve a relationship while any occurrence still supports it |
| Findings and counts | kind, owner, stable sort key, incoming degree, language and predicate | Update duplicates, orphans, health totals and monitor inputs |
| Revision | build ID, sequence, ontology and analysis digests | Pair graph and search state during recovery |

For each batch, capture old names, types, targets and edge contributions before removing anything. Parse changed pages and install all new bindings together. Then resolve the union of changed sources and sources referring to any old or new binding. Include aliases, stems, normalized titles and both path forms. A type-only change can alter disambiguation. Inspect both old and new endpoints when adjusting degrees.

Preserve these behaviors from `GraphBuilder` and `LinkResolver` in shared code used by both import paths.

- Normalize whitespace and NFC, preserve case and resolve paths first. Follow the configured key order, then use allowed target types for ties. Keep the existing behavior for a single type-invalid match.
- Preserve header versus body, locator significance, direction, symmetric endpoint ordering, self-link exclusion and navigation rules. The canonical edge key includes header and locator. Retain the earliest surviving section according to the original deterministic traversal.
- Recheck duplicate groups on both sides of a rename. Count incoming canonical edges for orphans, both endpoints for symmetric edges, and exclude meta pages. Keep finding multiplicity and API order stable.
- Maintain per-predicate directed pairs and reciprocal counts for `OntologyMonitor`. Publish monitoring changes only after success. Preserve warnings and `--accept-baseline` behavior. Compare incremental counts with a complete audit.

**Worked regression** — A page links to an unknown alias. Adding a matching page resolves the link. A second page with the same alias creates ambiguity unless the predicate narrows it. Rename the first page, change the second page’s type, then remove the alias. At every step compare candidates, edge locators, findings and orphan status with a clean build. Next remove one of two opposite assertions of a symmetric edge and verify that the remaining assertion survives.

**Exit** — An ordinary body edit parses one file and touches only its changed records. A hub rename affecting 100,000 sources leaves reads available. Start with a fallback to a staged build above 10,000 dependent sources or 64 MiB of estimated writes, whichever comes first. Tune thresholds from measured costs. Report fallback reasons.

### 4. Publish small graph and search updates together

Use a single serialized writer and a short publication barrier in `Engine`. A full build remains the fallback for incompatible analysis changes or large edits. Do not copy the full database per edit.

1. For revision R+1, compute the change set outside the publication lock. Stage the SQL delta, counters and new revision in one uncommitted transaction. Verify reader isolation with the deployed H2 version. Keep schema changes out of this transaction.
2. Update Lucene by exact page path, replacing all section documents for a changed page and deleting all documents for a removed page. Retain commit R while committing R+1 with explicit revision metadata. Open and validate a reader for R+1 privately. Disable automatic refresh into the serving reader.
3. Acquire the write barrier after existing requests finish. Commit the SQL transaction with a tested durability policy. Install the prepared reader and matching ontology, publish the revision and release the barrier. Readers must hold the same revision through all SQL and Lucene operations. Measure barrier wait and duration.
4. If the SQL commit fails or its outcome is uncertain, block new reads until the durable H2 revision is checked. On restart select the Lucene commit matching that revision, even if a newer one exists. Reopen the writer from that exact commit before applying more updates. Retain referenced commits across restart. If the pair cannot be established, fall back to a verified build or rebuild with health only.
5. Release obsolete commits after readers finish and recovery metadata is durable. Reconcile files changed since the last durable revision. A full rebuild must replay queued events through a known sequence before switching directories, then hand subsequent events to the new writer.

| Trigger | Initial policy |
|---|---|
| Content or section edit | Replace affected page documents and recompute changed links |
| Alias, path, title, type or deletion | Resolve affected occurrences and refresh indexed fields on changed pages |
| Ontology or parser version change | Stage a full validated build |
| Effective search language changes | Rebuild search with the new analyzer before publishing |
| German dictionary membership changes | Stage a complete search refresh and measure its frequency |
| Overflow or missed events | Reconcile inventory and process the resulting delta |

The German compound dictionary currently derives from word counts with a threshold of three. Maintain counts by page and test crossings in both directions. An unchanged page can tokenize differently after another page changes. For the first release, allow a full staged build when search needs a complete refresh. Record this cost separately. A later optimization can maintain a dependency index for affected compounds or offer a deliberately fixed, versioned dictionary. Preserve current German search semantics by default. Keep the existing English and German analyzer choices for initial qualification. Evaluate multilingual routing and original-script recall separately using Magonia queries.

**Exit** — Inject failures before and after each store commit, reader swap and cleanup. After restart every endpoint sees one complete revision. Confirm no generation drift under concurrent traffic. Compare indexed sections, filters and top results after edits. Lucene deletion and merge history can affect BM25 statistics. Record ranking differences and require review of unexplained changes rather than assuming byte-identical scores.

### 5. Bound read costs and preserve clients

- Give each request a snapshot lease and a pooled H2 read connection. Start with four readers and a separate writer. Bound acquisition time, cancellation and result bytes. Confirm that slow client delivery cannot hold the publication barrier indefinitely.
- Keep existing MCP and REST cursors valid under their documented contracts. `wiki_list` already continues by path. Search currently uses a numeric offset capped at 10,000 and up to 50 hits. Links and health also accept offsets. Add an opt-in opaque continuation for deep scans, bound to revision, normalized filters and stable sort keys. Use Lucene search-after with a unique tie breaker and SQL keyset pagination. Return a clear stale-cursor response after a revision change. Update `Tools`, `RestServlet`, OpenAPI and client examples together.
- Replace `sourcesLinkingTo` materialization for broad relation filters with a measured bounded strategy. Prototype an indexed relation field per source or a segment-local membership filter. If relations enter Lucene, include every affected source in the update transaction. Apply filters before ranking and pagination.
- Push dangling-target grouping, counts and limited examples into indexed SQL. Avoid retrieving every finding in `Tools.health`. Page adjacency reads, keep the current 500-result neighbor cap and add explicit work and time budgets for high-degree nodes. Preserve the existing capped indicator.
- Bound per-page usage state for hour, day, week and month. Move high-cardinality counters to an incremental store if the load test shows heap or checkpoint pressure. Preserve accepted baselines and statistics across derived-index replacement. Include the cost of logging and monitoring in service benchmarks.

**Exit** — Verify results through both transports with concurrent edits, rare and broad searches, common aliases, multi-hop traversal, large finding groups and cursors beyond the old window. Show no skipped or duplicated results within a revision.

## Qualification, rollout and fallback

### Test matrix

| Run | Workload | Evidence to retain |
|---|---|---|
| Every change | Existing Maven suite plus deterministic edit sequences on small fixtures | Reference diffs for sorted records, resolvers, filters, links and findings |
| Nightly | 250 MB and 1 GB, randomized edits and crash injection | Reproduction seed, restart state, peak memory, GC and per-phase throughput |
| Milestone | 5 GB then 10 GB, three clean runs each, warm and cold restart | Per-run measurements, p50/p95/p99, slowest phase and disk peak |
| Soak | 24 hours at target size with edits, merges and repeated restarts | Backlog age, memory trend, open files, temporary files, stale snapshots and retained commits |
| Recovery | Disk full, locked store, read errors, missing root, invalid ontology, corrupted commit, watcher overflow | Last good revision, health diagnostics, recovery time and proof source files stayed unchanged |

For latency tests warm up for five minutes, then run 30 minutes at 20 requests per second with eight clients, equally split between REST and MCP. Use 40% section searches, 20% page reads, 15% links, 10% resolution, 5% neighbors, 5% listings and 5% health or properties. Include one ordinary edit every five seconds. Measure end to end from scheduled request time. Report errors, timeouts and unfinished requests alongside percentiles. Run bulk edits of 1,000 and 10,000 files, popular-target filters and 32-client saturation separately. Measure visibility using a unique text token and a changed relation in the same revision.

Compare the measured peak with free disk before every large build. Budget for source files, active and staging stores, retained rollback data, Lucene merges, H2 temporary files and logs, plus 25% headroom. Check inode and watch limits on the deployment filesystem. Decline a build that cannot fit and keep serving the previous snapshot. Recheck space during writes.

### Release gates

1. **Measurement PR** — Add the benchmark, phase timings and reference fixtures. Establish current failure points without changing serving behavior.
2. **Bounded importer PRs** — Introduce inventory, staged writes, streamed resolution and Lucene construction. Test on scratch copies of Liberty and Magonia. Retain the old importer for small reference runs.
3. **Snapshot PR** — Add durable metadata, startup recovery and change capture. Enable through an opt-in format in a separate data directory. Prove the rollback path before switching traffic.
4. **Incremental PRs** — Deliver dependency tracking, paired publication and monitor parity. Shadow a fixed sequence of edits on isolated copies and compare with clean imports. Enable incremental serving only after crash tests pass.
5. **Query and capacity PRs** — Deliver bounded queries and optional deep pagination. Publish results for the 5 GB gate before running the 10 GB gate. Update the README with measured limits, hardware, migration commands, health fields and remaining exceptions.

Keep the pre-upgrade binary and data directory isolated. For rollback, stop the new writer and restore the old configuration on its own data directory. The old binary rebuilds at startup, so test its capacity first. At sizes the old importer cannot handle, retain a verified compatible staged snapshot and a working bounded full-import mode. For critical deployments keep that fallback serving on a separate port until cutover succeeds. Never downgrade a live store in place.

**Backend decision** — Profile before replacing H2. If the bounded implementation still misses the 5 GB gate, isolate SQL write cost, graph reads, merge time and filesystem overhead. Benchmark an alternative only for a demonstrated bottleneck, using identical fixtures, durability and query contracts. Record the decision, migration cost and rollback procedure before changing the deployment model.
