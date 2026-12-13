# lexikant

lexikant serves one Markdown wiki to MCP clients over HTTP, read-only: pages, typed links, ontology findings and BM25 full-text search.

## Build

Needs JDK 21 or newer and Maven.

```
mvn package
```

The jar is `target/lexikant.jar`.

## Start

```
java -jar target/lexikant.jar <wiki-dir> --ontology FILE [--port N] [--bind ADDR] [--data DIR] [--log DIR] [--key-file FILE] [--lang de|en]
```

| Parameter | Default | Meaning |
|---|---|---|
| `<wiki-dir>` | required | the wiki; it is only read |
| `--ontology FILE` | required | the wiki's schema, format as in [`src/test/resources/ontology.yaml`](src/test/resources/ontology.yaml) |
| `--port N` | `8765` | HTTP port, `0` picks a free one |
| `--bind ADDR` | `127.0.0.1` | listen address |
| `--data DIR` | `<wiki-dir>.lexikant` | graph store and search index |
| `--log DIR` | `<wiki-dir>.lexikant.log` | access log |
| `--key-file FILE` | `<wiki-dir>.lexikant.key` | API key, generated with mode `600` if missing |
| `--lang de\|en` | the pages' most frequent `lang` | search language |

The data directory is disposable: every start rebuilds it, and it can be deleted while lexikant is stopped. Changed files in the wiki are picked up without a restart.

The access log gets one `key=value` line per request: time, IP, `User-Agent`, client name, tool, arguments, result size, duration, status and error. It contains the search queries. Five files of 10 MB rotate, so it stays under 50 MB; follow it with `tail -F <log-dir>/access.0.log`.

Memory: `-Xmx256m` serves a 3.7k-page wiki at about 480 MB RSS, rebuilds included; the default heap takes 0.8 to 1.2 GB.

## Connect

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
