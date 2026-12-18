# lexikant design

Status: agreed and built 2026-12-12; describes the code as it is.

## Goal

One fat jar, started once per wiki. It reads a wiki directory (Obsidian-style
Markdown, typed links, per-wiki ontology), keeps a property graph in H2 and a
BM25 index in Lucene, serves both read-only over MCP and REST (HTTP), and rebuilds when
files change. The wiki directory is the source of truth and is never written.

```
java -jar lexikant.jar <wiki-dir> --ontology FILE [--port N] [--bind ADDR] [--data DIR] [--log DIR] [--key-file FILE] [--lang de|en] [--snapshots [--strict]]
```

## Decisions

| Topic | Decision |
|---|---|
| Data model | Property graph: page = node, label = `type`, typed link = edge, `source` edges carry a locator. RDF only as a possible later export. |
| Stack | Java, Maven, fat jar (shade). |
| Graph store | H2, embedded, file-based. |
| Search | Lucene directly (BM25 is its default similarity). H2 full-text is not used. |
| MCP | Official Java SDK, fixed tools, read-only, no free-form query tool. |
| Transport | HTTP, one process and port per wiki. Stateless servlet transport of the SDK in embedded Jetty. Binds `127.0.0.1` by default. Every request needs the API key, see [API key](#api-key). No TLS: a non-loopback bind warns at start-up that the key and all traffic go unencrypted. Requests with an `Origin` header are refused; on loopback the `Host` must be a loopback name (DNS rebinding). Requests are capped at 1 MiB. |
| Ontology | A schema file named explicitly with `--ontology`, mandatory; no lookup in the wiki, so it is never ambiguous which one applies. Missing or unparsable: refuse to start. Format: moltrepublic issue #21. Watched while running (its directory, for its name, since editors replace by rename): a valid change is reloaded and rebuilt; an invalid or deleted file keeps the previous ontology and shows as `status.ontology_error` until a valid one is loaded. Predicates declared but none with a flag (`same_type`, `symmetric`, `transitive`, `navigation`, `locator`, `text`): loaded, logged as a warning and shown as `status.ontology_warning`. |
| Deviations | Imported and reported through `wiki_health`, never a failed import. |
| Language | One language per instance, from the pages' `lang`, `--lang` overrides. Titles and aliases are additionally indexed with the other language's analyzer. |
| API key | Sibling of the wiki: `<wiki-dir>.lexikant.key`, `--key-file` overrides. See [API key](#api-key). |
| Access log | Sibling of the wiki: `<wiki-dir>.lexikant.log/`, `--log` overrides. See [Access log](#access-log). |
| Data directory | Sibling of the wiki: `<wiki-dir>.lexikant/`, `--data` overrides. Not writable: refuse to start, naming `--data`. Corrupt legacy graph files are quarantined. Snapshot builds are isolated. A lock file keeps a second instance out. |
| Updates | The file watcher coalesces changes. The default mode rebuilds and snapshot mode updates affected pages. Readers see the old state until the swap. A directory the watcher cannot watch (permission, inotify limit) or a vanished wiki shows in `wiki_health` as `status.watch_error`. |
| Tool names | Mirror moltrepublic's read tools. |

Versions found on Maven Central on 2026-12-12: MCP SDK 2.2.1, H2 2.5.252,
Lucene 10.6.1, SnakeYAML 2.7, JUnit 6.1.3. Local: JDK 25, Maven 3.9.9. Jetty
12.1.16 (ee11 servlet, the API the SDK's servlet transports are compiled against).

## Input, as measured on the sample wiki

3674 pages, 14 types, 22940 `##` sections, 1.18 M words, about 64k links
(20477 typed in body, 7777 in front matter, 36532 plain). All pages `lang: de`
with English aliases. Deviations present: one undeclared type, undeclared
predicate and keys, 2 duplicate file stems, 1 duplicate title, YAML block
lists in 68 front matter lines.

## Import

1. Read the ontology file.
2. Parse every `.md` outside hidden directories: front matter with a real YAML
   parser (all scalars as strings), body split at `##`, links `[[pred::Target|text]]`
   outside code spans and fences.
3. Node id is the wiki-relative path including `.md`, as in moltrepublic.
4. Resolve link targets by the ontology's `link_keys`. Several candidates:
   narrow by the predicate's `to` types; still several: no edge, finding
   `ambiguous_link`. None: finding `dangling_link`. Names must be unique, so a
   narrowed binding still shows: as `duplicate_name`, and in `wiki_resolve`
   given the `predicate`.
5. Front matter key that is a declared predicate becomes edges; other keys
   become node properties.
6. Symmetric predicates are stored once. Navigation predicates are dropped.
   Plain links become the ontology's `plain_link` edge type.
7. Findings: undeclared type, predicate, key or enum value; missing required
   key (`(empty)` when present without a value); `from`/`to`/`same_type`
   violation, naming the link target; dangling and ambiguous link; duplicate
   title or stem; duplicate name (a title or alias another page also carries,
   compared as the resolver does, title pairs left to duplicate title); plain
   text under a declared predicate in front matter, so no edge (`text_relation`,
   `predicate=value`; none for a predicate flagged `text: true`, e.g. corporate
   authors, or a navigation predicate); orphan (no incoming edge, a symmetric
   edge counts for both ends, pages of type `meta` are exempt); broken front
   matter (also YAML whose aliases expand past 10000 values).

## Stores

H2 tables: `node`, `node_prop`, `name` (lookup keys), `section`, `edge`
(src, dst, predicate, locator, section, header flag), `finding`.
Traversal (neighbors, transitive closure) runs as breadth-first search over
indexed `edge` lookups. Aliases and tags keep their order in `node_list`.
In the default mode the tables exist twice (schemas `G0`, `G1`): a rebuild fills the inactive one
and flips a pointer row in the same commit. Deleting all rows inside one
transaction instead grew the sample's file past 400 MB in two rebuilds (H2
keeps deleted rows in its undo log); with the swap, `COMPRESS` and
`RETENTION_TIME=0` it stays near 150 MB.

Lucene: one document per `##` section, `summary` prepended as the sample
ontology's RAG rule asks. Text fields per language; German uses lowercase,
stop words, normalization, light stemming, plus a second field with compound
splitting at lower weight. The compound dictionary is the wiki's own
vocabulary, so no external word list. The splitter is our own small filter:
it accepts a word only if dictionary words cover it completely. Lucene's
`DictionaryCompoundWordTokenFilter` emits every dictionary substring, which
with a corpus-derived dictionary is mostly noise. Name fields (title, aliases) are
indexed in both languages and weighted higher.
Only the index side splits compounds: a split query word would match every
page containing one of its parts. Each query word scores by its best field
(`DisjunctionMaxQuery`, tie breaker 0.1), since title, title_alt and
title_parts hold the same name. In the default mode the dictionary and language are stored in
the Lucene commit's user data, atomic with the index.

A default-mode rebuild fills H2's inactive schema on a connection of its own, so graph queries are not
blocked, and prepares a Lucene commit beside the served state. Only the swap (pointer flip,
Lucene commit) takes the write lock; queries hold the read lock. The replaced generation
stays intact until the next rebuild, so a failed Lucene commit flips the pointer back: any
failed rebuild keeps the old state in both stores and reports its error in `wiki_health`.

Query limits: at most 2000 characters; a hyphenated word is a phrase per field;
regular expressions are searched as text; a fuzzy word expands to 10 terms; a query
over Lucene's 1024 clauses is refused.

## Persistent snapshots

[Snapshot operations](snapshots.md) describes the separate format enabled by `--snapshots`.
The importer uses a disk inventory and ordered parser futures. It stores raw occurrences per source
and indexes normalized target spellings in reverse. Declared symmetric predicates retain the
contributing source alongside their canonical edge. A local change replaces source rows and
re-resolves sources affected by changed name bindings or types. H2 keeps word frequencies,
language counts, finding totals and directed pair counts. A changed German dictionary or
effective language triggers a staged replacement. The dictionary uses sorted fixed-width records
in a memory-mapped file with its digest recorded in the store metadata.

During an edit Lucene commits first and retains the revision currently selected by H2.
A private searcher opens that commit. The publication lock drains outstanding read leases,
then H2 commits the new revision and the searcher and status become visible together.
Restart selects the commit named by H2. Read connections come from a four-entry pool.
Relation filters stream source paths into Lucene bit sets before ranking. Deep searches
use score, path and section order and check the two winning sections per page. SQL scans
use ordered keys for links and findings.

## API key

One key per instance in `<wiki-dir>.lexikant.key` (`--key-file` overrides). Missing: 32
`SecureRandom` bytes, URL-safe base64 without padding, created exclusively with mode `600` (its
new parent directories `700`). A key of at least 32 characters (padding not counted) on one line,
in RFC 6750 `b64token` syntax, is used as is and never rewritten. Anything else (empty, shorter,
several lines, whitespace or control characters inside) is replaced by a generated key through
a `600` temp file in the same directory and an atomic rename. Refused at start (exit 2, naming
`--key-file`): a symlink, a directory or other non-regular file, an unreadable file, a file
over 4 KiB (likely a wrong path), a file that cannot be created or replaced. A file readable by
group or others is used with a warning. Rotation: stop, delete the file, start.

Start-up reports `key_file` and `key_state` (`created`, `loaded`, `replaced`) in the `started`
line on stderr, plus `event=key_replaced` with the reason or `event=key_exposed` with the
permissions. No line ever contains the key.

`AccessFilter` checks `Authorization: Bearer <key>` before anything else: before the body is
read and before Origin, Host, path and method. The scheme is case-insensitive (RFC 9110), the
key is not; exactly one `Authorization` header, one or more spaces after the scheme. Only the
key's SHA-256 is kept, and the presented credential's digest is compared with
`MessageDigest.isEqual`, so the time taken does not depend on the key or its length. A refusal
is `401` with `WWW-Authenticate: Bearer` and `Connection: close`, logged as `status=401
error=unauthorized`. The header and raw query string are omitted. Valid REST arguments appear as individual fields.

The key protects against anyone who reaches the port without it. It does not protect a key or
traffic on the wire (no TLS), nor against a local user who can read the key file or the
client's configuration. Requests Jetty rejects as malformed (`400`, `431`) never reach the
filter and serve nothing.

## Access log

One line per HTTP request in `<wiki-dir>.lexikant.log/access.N.log` (`--log` overrides; not
inside the data directory, which is wiped when corrupt; not writable: refuse to start). Fields
`key=value`, a value with anything but plain characters quoted with `\"`, `\\`, `\n` and
`\uXXXX` escapes, so a line parses back and a value cannot forge a field or a line; values over
300 characters are cut and named in `truncated`. Fields: `ts`, `ip` (the connection's; `xff`
only reported), `ua`, `http`/`path` unless `POST /mcp`, `rpc`, `client`/`client_version`/`protocol`
for `initialize`, `tool` and `arg.*` (at most 20) for `tools/call`, `result`/`unit` (bytes for
`wiki_get`, else hits, docs, edges, candidates or items), `status`, `ms`, `error`.

A shared servlet filter in front of MCP and REST is the only writer, so refused requests (key, Origin,
Host, size, malformed JSON, unknown path or method) and tool calls are seen by one mechanism. It
buffers at most the 1 MiB limit of the body and replays it to the transport, and takes errors
from the response (`sendError` reason, JSON-RPC error, tool `isError` text). The handler adds the result size and successful page path through the request context.
Jetty's completion listener counts each request once after the response, including
transport failures. See the [README](../README.md) for rotation, aggregation and ontology baselines.

`java.util.logging.FileHandler` rotates five files of 10 MB, appending across restarts; it
rotates after the record that reaches the limit, so a file exceeds it by at most one line. Each
line is flushed on write. A failed write is reported once on stderr and never fails the call.

## MCP tools

Arguments and reply keys follow moltrepublic where the tool exists there.

| Tool | Answer |
|---|---|
| `wiki_search` | BM25 hits (page, section, snippet, score). Lucene query syntax. Filters: `type`, `folder`, `tags`, `props`, `relation`. |
| `wiki_get` | One page in full, by `path`. |
| `wiki_list` | Pages under a folder prefix, paged. |
| `wiki_links` | One page's edges, `direction`, `predicate`, with locator and header flag. |
| `wiki_neighbors` | Pages within `depth` hops, or the transitive closure of one predicate, whether or not the ontology marks it `transitive`: that flag is read but descriptive only. |
| `wiki_resolve` | What a name binds to, and the candidates; with `predicate`, as a typed link under it, marked when narrowed. |
| `wiki_props` | Keys and predicates in use, with counts, next to what the ontology declares. |
| `wiki_health` | Findings per kind with totals, plus index state. One `kind` pages on with `cursor`, at most 500 per call. |

Not mirrored: everything that writes, votes, or concerns uploads, chain
revisions and semantic models.

## Out of scope for now

Embeddings and hybrid search, writing to the wiki, TLS, users or several keys, stdio
transport, RDF export.
