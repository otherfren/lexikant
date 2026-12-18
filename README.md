# lexikant

lexikant serves one Markdown wiki over MCP and REST on one HTTP port, read-only: pages, typed links, ontology findings and BM25 full-text search.

The opt-in [snapshot importer](docs/snapshots.md) supports incremental updates. See the [measurements](docs/scaling-benchmark.md) and [qualification plan](docs/scaling-plan.md) for the 10 GB target.

## Build

Needs JDK 21 or newer and Maven.

```
mvn package
```

The jar is `target/lexikant.jar`.

## Start

```
java -jar target/lexikant.jar <wiki-dir> --ontology FILE [--port N] [--bind ADDR] [--data DIR] [--log DIR] [--key-file FILE] [--lang de|en] [--accept-baseline] [--snapshots [--strict]]
```

| Parameter | Default | Meaning |
|---|---|---|
| `<wiki-dir>` | required | the wiki; it is only read |
| `--ontology FILE` | required | the wiki's schema, format as in [`src/test/resources/ontology.yaml`](src/test/resources/ontology.yaml) |
| `--port N` | `8765` | HTTP port, `0` picks a free one |
| `--bind ADDR` | `127.0.0.1` | listen address |
| `--data DIR` | `<wiki-dir>.lexikant` | graph store and search index |
| `--log DIR` | `<wiki-dir>.lexikant.log` | logs and persistent monitoring state, one directory per wiki |
| `--key-file FILE` | `<wiki-dir>.lexikant.key` | API key, generated with mode `600` if missing |
| `--lang de\|en` | the pages' most frequent `lang` | search language |
| `--snapshots` | off | staged imports, persistent snapshots and incremental updates |
| `--strict` | off | with snapshots, verify source files before listening |
| `--accept-baseline` | off | accept the first successful build as the new ontology reference |

The default mode rebuilds the graph and index on startup and after changes. To try snapshots, choose a **separate data directory outside the wiki**. Keep the original data directory available for rollback.

```sh
java -Xmx4g -jar target/lexikant.jar ./wiki --ontology ./wiki/ontology.yaml --snapshots --data ./wiki.snapshots
```

One synthetic 5 GB development trial imported 1 million pages and 25 million edges in 29 min 33 s with a 4 GiB heap limit on a shared Linux host (i9-14900K, eight available processors, about 25 GiB RAM). This used an intermediate snapshot format. [Measurements and limitations](docs/scaling-benchmark.md#development-results-on-18-december-2026) describe the outstanding 5 GB and 10 GB qualification runs.

On restart a compatible snapshot can serve during reconciliation. Health reports the revision and the last complete verification time. See [snapshot operations](docs/snapshots.md) for recovery, limits and rollback. Run `scripts/qualify-scaling smoke target/scaling-smoke` on Linux after building to exercise import, restart and service checks in a fresh directory. See the [capacity procedure](docs/scaling-benchmark.md#automated-checks) for the full series.

The access log gets one `key=value` line per request: time, IP, `User-Agent`, client name, tool, arguments, result size, duration, status and error. It contains the search queries. Five files of 10 MB rotate, so it stays under 50 MB; follow it with `tail -F <log-dir>/access.0.log`.

Memory: `-Xmx256m` serves a 3.7k-page wiki at about 480 MB RSS, rebuilds included; the default heap takes 0.8 to 1.2 GB.

### Operations and usage

The log directory holds three independent series of five files, about 10 MB per file.
File 0 is current. Startup appends to existing logs. Keep the directory separate from
the disposable index and restrict access because page paths and access queries can be sensitive.

- `application.0.log` mirrors stderr logging with timestamps, startup configuration,
  index builds, ontology checks, file watcher events, errors and shutdown.
- `access.0.log` records each request with its transport and arguments.
- `statistics.0.log` contains JSON Lines for completed local hours, days, weeks
  (Monday start) and months. UTC offsets distinguish repeated hours. The first
  summary appears after a boundary. Offline gaps generate no synthetic rows.

A view is a successful `wiki_get` or REST page request, counted at completion.
Repeated reads count again. Each window tracks distinct paths and the 20 most viewed
pages, requests by transport, tool and route counts, successful searches and empty
results, errors including unauthorized requests, body bytes and mean, peak and p95
latency. P95 uses millisecond buckets up to one second and approximate buckets above.
Statistics omit client identities, keys and search strings.

`statistics.state` checkpoints open windows and pending summaries every minute
and on orderly shutdown. A crash can lose activity since the last successful save.
High-cardinality windows spill sorted page counts to `statistics-*.counts` next to the checkpoint. Preserve those files with the state. If storage fails, `missing_page_counts` reports views omitted from page counts. State files are outside log rotation.

### Ontology diagnostics

`wiki_health` and REST `health` expose the same status. A failed reload keeps
the last valid ontology. Duplicate YAML keys and non-boolean predicate flags
are invalid. `ontology_warning` reports a schema without any enabled flags.
`ontology_warnings` lists unknown fields, contradictory same-type constraints,
lost types, predicates or flags, resolution changes, edge drops (at least 20
and 10%) and findings that increase by at least 10 and double or start from zero.
`ontology_hints` suggests checking symmetry when at least 80% of 20 or more
distinct directed links under a predicate have a reverse link.

The first successful build establishes `ontology-baseline.json`. Clean builds
refresh it automatically. Warnings preserve the reference across rebuilds and
restarts. Review intentional changes before starting once with `--accept-baseline`.
This replaces the reference after a successful index switch. The wiki is never edited.

## REST

Use the same bearer key as MCP. The default base is `http://127.0.0.1:8765/api/v1/`.
See the [OpenAPI specification](docs/openapi.yaml) for parameters and response fields.

```sh
BASE=http://127.0.0.1:8765/api/v1
curl -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d '{"query":"Norm","limit":3}' "$BASE/search"
curl -H "Authorization: Bearer $KEY" --get --data-urlencode 'path=begriffe/norm.md' "$BASE/page"
```

Search uses POST with JSON. Use GET for `page`, `pages`, `links`, `neighbors`,
`resolve`, `props` and `health`. Send the returned `next_cursor` as `cursor`
with the same filters. During the initial build `health` is available and
other queries return 503. Requests with an Origin header are refused.
The request body limit is 1 MiB. Responses are JSON.

In snapshot mode, send `"continuation":"start"` for deep search, links or single-kind health scans. Pass `next_continuation` back as `continuation` with the same filters until it is null. A revision change returns a stale continuation error. Restart the scan from the beginning. Keep `cursor` and `continuation` separate. The same arguments work over MCP.

```sh
curl -H "Authorization: Bearer $KEY" -H 'Content-Type: application/json' \
  -d '{"query":"Norm","limit":10,"continuation":"start"}' "$BASE/search"
curl -H "Authorization: Bearer $KEY" "$BASE/health?kind=orphan&continuation=start"
```

Snapshot resolution returns up to 500 candidates at a time. Follow `next_cursor` by path. The exact binding and type narrowing always consider all candidates.

## Connect with MCP

The endpoint is `http://127.0.0.1:8765/mcp` (streamable HTTP). Every request needs `Authorization: Bearer <key>`, `<key>` being the content of the key file:

```
claude mcp add --transport http lexikant http://127.0.0.1:8765/mcp --header "Authorization: Bearer <key>"
```

Claude Code stores the header in its configuration. To rotate the key: stop lexikant, delete the key file, start, and update the client. A key file with less than 32 characters is replaced by a generated key at start.

## Tools

- `wiki_search`: BM25 search over sections, Lucene query syntax, filters `type`, `folder`, `tags`, `props`, `relation`
- `wiki_get`: one page in full
- `wiki_list`: pages under a folder
- `wiki_links`: one page's typed edges
- `wiki_neighbors`: pages within one or two hops, or the transitive closure of one predicate
- `wiki_resolve`: what a link name binds to, optionally under a `predicate`
- `wiki_props`: front-matter keys and predicates in use, against the ontology
- `wiki_health`: ontology findings and index status; one `kind` pages with `cursor`

The key keeps out whoever reaches the port without it; there is no TLS, so on a non-loopback `--bind` the key and all traffic cross the network unencrypted.

## License

GPL-3.0-or-later, see [COPYING](COPYING).
