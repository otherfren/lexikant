# Import benchmark

Run from the repository root with JDK 21+, Maven, Bash and Python 3.9+ for the optional generator. Use scratch space outside the source wiki. Each command requires a new destination with an existing parent directory. The launcher packages the project and starts a fresh JVM with a private copy of the build. Input must contain its own ontology.yaml.

```sh
mkdir -p target/measurements
scripts/scaling-fixture target/measurements/wiki --seed 42 --pages 6000 --bytes 30000000 --links 25 --sections 4
scripts/benchmark target/measurements/wiki target/measurements/run1
HEAP=1g scripts/benchmark target/measurements/wiki target/measurements/run2
```

To measure an existing export, omit the generator and pass the export directory as the first argument to scripts/benchmark. The output contains report.json and a disposable data directory. Keep reports private if page paths are sensitive. A failed run exits nonzero. After memory exhaustion the report is best effort. Check the last completed phase and the exception in the process log.

The generator uses a fixed random seed, multilingual labels, ambiguous aliases, two duplicate titles, broken links, a chain, a popular target and an isolated pair. It records minimum counts in .lexikant-fixture.json. Each page has the requested number of sections. The isolated pair has one outgoing link per page, with extra links on early pages to compensate where possible. Check actual resolved edges in the report. Use --language de to exercise German analysis. The repetitive vocabulary is synthetic and unsuitable for predicting real compression or dictionary growth.

The runner exercises the existing full builder and stores directly, without HTTP, the watcher or monitoring. Import time includes opening stores through publication. It excludes fixture generation, search probes, checksums and shutdown. Memory and GC figures cover the wider process including verification. Store sizes are measured after close. Compare nodesSha256 (including properties, text and sections), edgesSha256, findingsSha256 and rankedHits between runs. Each digest covers sorted SHA-256 hashes of individual JSON records, preserving duplicates. Body references exclude front matter.

## Initial measurements on 18 December 2026

Working tree based on 1954ba5, wiki_forge acbc837f, JDK 25.0.5.1, 1 GiB heap, Linux ext4, Intel Core i9-14900K, eight available processors. These are exploratory runs on a shared development host. Each successful Liberty repeat reproduced all three digests and the ordered search hits.

| Input | Pages | Distinct edges | Findings | Import time |
|---|---:|---:|---:|---:|
| Liberty English | 4,379 | 72,208 | 12 | 6.22 s, 7.36 s |
| Liberty German | 4,379 | 72,208 | 3 | 12.65 s, 14.89 s |
| Synthetic 30 MB | 6,000 | 150,000 | 124 | 5.65 s |
| Synthetic 100 MB | 20,000 | 500,000 | 404 | 20.45 s |
| Synthetic 250 MB | 50,000 | — | — | Heap exhausted during reading |
| Synthetic 1 GB | 200,000 | — | — | Heap exhausted during reading |

Synthetic runs used the example settings with 5,000 bytes per page. Page counts for failed runs describe generated input. The English export had eight duplicate names, three orphans and one target type violation. The German export had two duplicate names and one orphan. Its compound dictionary contained 44,917 words.

At 100 MB, H2 preparation took 11.48 s and Lucene preparation 4.76 s. Both larger runs exhausted heap before graph construction. The snapshot runner below breaks down resolution and validation and samples storage. Later runs include the additional timing and memory files described below. Deployment qualification remains open.

## Snapshot measurements

Use a HotSpot JVM for the instrumented runner. The launcher enables native memory tracking and records a shutdown summary in `native.log` and GC events in `gc.log`. The report includes heap usage after a GC request and worker totals for stable reads, YAML parsing, page inserts, other SQL writes, Lucene document additions and segment merges. These timers overlap and include waits. Use `phaseMs` for elapsed time.

Pass `snapshots` as the third argument. This mode exercises the actual snapshot engine and reopens its data in the same JVM. The restart timer includes a listing, page lookup and search. It excludes process startup, HTTP listener setup and background verification. The JSON report includes phase times, actual Markdown bytes, body and header references together, section count, storage size, sampled heap and file handles, and Linux process I/O and peak RSS where available. Sampling once per second can miss short peaks. `COMPARE=true` also builds an in-memory reference and checks every node, property, section, edge and finding. Reserve that option for small wikis.

```sh
HEAP=1g scripts/benchmark target/measurements/wiki target/measurements/snapshot snapshots
COMPARE=true HEAP=2g scripts/benchmark ../wiki_forge/liberty-wiki-en_2026_12_16 target/measurements/liberty snapshots
scripts/crash-test target/measurements/interruptions
```

The crash probe starts disposable JVMs in a new directory and halts them during import, before and after the pointer switch, before and after the Lucene commit, after SQL commit and after the reader swap. The parent checks the recovered revision, the H2 page and the search result before reconciling. Pass-boundary tests also verify reuse of the interrupted build ID.

## Mixed service traffic

The service runner creates a new scratch wiki, adds one probe page and listens on a dynamically assigned loopback port with a generated in-memory key. It uses real MCP and REST clients, access logs, statistics and the file watcher. Never point it at production data. The runner requires an unused output path.

```sh
WARMUP=15 SECONDS_TO_RUN=120 scripts/service-benchmark target/measurements/traffic
HEAP=8g scripts/service-benchmark target/measurements/milestone --pages 1000000 --bytes 5000000000
HEAP=8g SECONDS_TO_RUN=86400 RESTART_EVERY=3600 scripts/service-benchmark target/measurements/soak --pages 2000000 --bytes 10000000000
```

Defaults are 300 seconds warmup, 1,800 measured seconds, `RATE=20` requests per second and `CLIENTS=8`. Set `CLIENTS=32` and vary the rate separately for saturation. `RESTART_EVERY` closes and reopens the engine, watcher, clients and server between intervals. Recovery time is reported separately. Each edit atomically replaces a unique token and changes a link. The probe checks the page, its edge and Lucene under a single engine read lease. The visibility timer starts at replacement and samples every 10 ms. Request latency starts at the scheduled send time, including client backlog. The runner exits nonzero for failed requests, rejected work or missed visibility checks. Inspect `service.json` for counts and per-transport percentiles. During warmup and traffic, `resources.jsonl` records a sample every 30 seconds and at the end of each cycle. Track the revision, verification time, pending work, heap, mapped buffers, derived bytes, retained builds, Lucene commit files and JVM temporary directory entries. Open file counts and RSS depend on OS support. Store samples can be incomplete when files disappear during merges.

## Development results on 18 December 2026

These runs used the shared machine above with about 25 GiB RAM, H2 2.5.252 and Lucene 10.6.1. Some workloads ran concurrently. Each row represents one trial during development on a working tree based on `1954ba5`. The binaries changed between trials. Reopen measures a warm engine restart in the same JVM. Peak RSS covers the process, including verification. The store column measures closed stores.

| Synthetic input | Pages | Distinct edges | Heap limit | Import | Reopen | Peak RSS | Store |
|---|---:|---:|---:|---:|---:|---:|---:|
| 250 MB | 50,000 | 1,250,000 | 1 GiB | 56.72 s | 121 ms | 1,064 MiB | 0.85 GB |
| 1 GB | 200,000 | 5,000,000 | 1 GiB | 223.80 s | 167 ms | 1,359 MiB | 3.01 GB |
| 5 GB | 1,000,000 | 25,000,000 | 4 GiB | 1,773.33 s | 633 ms | 2,180 MiB | 14.54 GB |

The 1 GB run contained 5,004,000 raw references and 800,000 sections. Resolving links took 88.1 s, reading, parsing and storing took 51.3 s, and Lucene indexing took 60.2 s. The peak samples showed 655 MiB of heap in use and 3.16 GB of derived files. YAML work totaled 4.04 s across 200,000 pages. One segment merge took 3.89 s. The 250 MB and 1 GB trials used format 8.

Separate JVMs then reopened the 1 GB store. With warm files, the first successful page and search calls completed 4.206 s after JVM startup, with a snapshot age of 32.5 s. Full verification completed after 10.782 s. After requesting file-specific cache eviction, the corresponding timings were 3.854 s and 15.196 s, with a snapshot age of 44.5 s. These two observations are single trials and exclude HTTP.

The 5 GB trial used an intermediate build (format 4) with seed 42. The generator requested four million sections and emitted 25,020,000 references. The engine reported 25 million distinct edges and 20,004 findings. This earlier runner only timed the import as a whole. Later changes include H2 durability settings, parallel parsing, disk-backed German analysis and additional persistent counters and file metadata (format 8). Repeat the 5 GB trial on the reference host with the current binary before qualification. No Magonia export was available.

On the Liberty exports, the final comparison used a 2 GiB heap. English took 8.72 s to import and 28 ms to reopen. German took 23.21 s and 53 ms. Both matched all 4,379 pages and 72,208 edges per export, including the original 12 English and three German findings. All three record digests and the ordered hits on the fixed query set agreed with the baseline for each language.

The recovery probe passed 12 abrupt JVM terminations with snapshot format 8, including both sides of cleanup and the SQL commit. Earlier probes exposed lost checkpoints under aggressive H2 retention settings. The implementation retains the default retention period and synchronizes completed checkpoints. Process termination does not simulate power loss.

A short service run used 30 MB plus the probe page, eight clients, 15 seconds of warmup and 120 seconds at 20 requests per second. All 2,400 requests completed without errors or rejections. For 24 edits, visibility in both stores took 211 ms at p50, 307 ms at p95 and 447 ms at p99. Search, page and links p95 times were 9, 7 and 8 ms over REST and 12, 13 and 12 ms over MCP. A separate 200-page test reopened the service twice in 43 and 52 ms. These short tests do not establish latency under the capacity workload.

A separate 30-second test used 32 clients at 100 requests per second on the 30 MB fixture with five seconds of warmup. All 3,000 requests completed without errors or rejections. Six edits reached both stores within 324 ms. Search p95 was 12 ms over REST and 17 ms over MCP. This is a single load point. The saturation threshold is unknown.

### Chemistry pilot

A scratch copy of the English export contained 54 Markdown files, 63,934 bytes, 414 references, 314 resolved edges, 142 sections and zero findings. The reference and snapshot builds agreed on all records and the fixed ranking probes. The separate search probes found two hits for H2O and at least ten each for pH and buffer. The pilot contained no CO or Co hits. The case-sensitive resolution check uses a separate fixture with both aliases.

With `COMPARE=true`, `byType` records the following counts. Gzip compresses each Markdown file independently. Each posting is one field, term and live Lucene document combination, including indexed metadata. Edges are attributed to the stored source. Postings per decimal MB describe this small sample only.

| Type | Pages | Bytes | Gzip | Aliases | Edges | Sections | Postings | Postings/MB |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| concept | 21 | 19,036 | 10,655 | 37 | 99 | 42 | 2,188 | 114,940 |
| equipment | 4 | 7,695 | 3,506 | 8 | 30 | 24 | 1,159 | 150,617 |
| law | 6 | 6,063 | 3,447 | 11 | 26 | 13 | 730 | 120,402 |
| meta | 1 | 410 | 280 | 1 | 2 | 2 | 65 | 158,537 |
| model | 1 | 1,060 | 615 | 1 | 6 | 2 | 123 | 116,038 |
| procedure | 2 | 5,513 | 2,388 | 4 | 22 | 16 | 864 | 156,720 |
| quantity | 13 | 11,762 | 6,765 | 21 | 57 | 27 | 1,382 | 117,497 |
| reaction | 1 | 958 | 550 | 2 | 5 | 2 | 119 | 124,217 |
| reaction_class | 1 | 966 | 530 | 2 | 6 | 2 | 110 | 113,872 |
| substance | 1 | 2,273 | 989 | 2 | 7 | 6 | 300 | 131,984 |
| topic | 1 | 5,985 | 2,250 | 2 | 52 | 2 | 296 | 49,457 |
| work | 2 | 2,213 | 1,108 | 2 | 2 | 4 | 241 | 108,902 |

## Capacity procedure

Use a separate qualification host as specified in the [plan](scaling-plan.md). Generate deterministic input once per size. Run three clean imports in distinct output directories per size. Preserve the seed, revision, full JSON reports, machine and filesystem details, dependency versions and Java flags. Record cold and warm process restarts separately. The following example runs the 5 GB import series.

```sh
scripts/scaling-fixture target/measurements/5gb --bytes 5000000000 --pages 1000000
for i in 1 2 3
do
  HEAP=8g scripts/benchmark target/measurements/5gb "target/measurements/5gb-run-$i" snapshots || exit 1
done
```

After reviewing the 5 GB gate, repeat with 10,000,000,000 bytes and 2,000,000 pages. Leave the default 25 links per page. Confirm both the generated minimum and actual resolved counts. Include a separate 4 GiB run and the mixed service benchmark. The synthetic wiki has repetitive text and a very popular target. Use actual domain exports to measure natural language, alias and compression effects. Import success on this fixture alone cannot qualify hardware or a deployment.

## Automated checks

Run on Linux with Python 3.9+, HotSpot, Maven and the local NVMe reference volume. The smoke stage uses 1,000 pages. For qualification reserve a new destination for each stage, on the same host and with unchanged sources. The runner records a SHA-256 digest of the implementation, tests, scripts and build file. It stops on failed checks and leaves each step's log and JSON in the destination. It never cleans old results. Review storage, inodes, watch limits and available space between stages. The 250 GB free-space check applies to each full stage.

```sh
scripts/qualify-scaling smoke target/measurements/smoke
scripts/fanout-benchmark target/measurements/fanout
scripts/qualify-scaling 5gb /mnt/nvme/lexikant-5
# Publish and review the 5 GB results before continuing.
scripts/qualify-scaling 10gb /mnt/nvme/lexikant-10 --previous /mnt/nvme/lexikant-5/summary.json
scripts/qualify-scaling soak /mnt/nvme/lexikant-soak --previous /mnt/nvme/lexikant-10/summary.json
```

The two capacity stages run three independent imports with an 8 GiB heap and one with 4 GiB. Separate JVMs probe page retrieval and search, then verify freshness. The warm measurement starts at JVM startup. The second probe requests file-specific cache eviction with POSIX_FADV_DONTNEED. This hint gives no guarantee of a cold cache. For a strict cold run use a freshly booted reference host and retain its measurements separately.

Both stages run the specified 30-minute mixed workload, then a 32-client test at 100 requests per second by default. Change the latter with `--saturation-rate`. The soak stage runs for 24 hours of measured traffic with hourly service restarts. Inspect `summary.json` and per-run reports. The automatic checks cover counts, wall times, RSS, errors, expected samples, latency and restart counts. Also review machine configuration, peak usage between samples, ranking changes, consistency and resource trends before release. Missing real exports require separate validation.

The fanout test runs on a separate fixture with 100,000 sources referring to one alias. It times a relation search, changes 1,000 and 10,000 files, then changes the alias while a concurrent reader compares the page, edge and search result within each revision. On the development host the filter took 391 ms, the batches took 511 ms and 4,185 ms, and the staged replacement took 17,686 ms. All 749 observed reads of the prior revision were consistent. The replacement waited 8 µs to acquire the publication lock and held it for 8,075 µs. This workload used minimal pages and one link per source.
