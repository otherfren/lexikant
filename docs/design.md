# lexikant design (draft, open for discussion)

Status: draft. Nothing here is decided until the open questions are answered.

## Goal

Read an Obsidian-style wiki with a custom ontology, store it as a graph,
and expose it read-only over MCP with BM25 search for German and English
queries. The vault stays the source of truth; the store is a derived index
that can be rebuilt from scratch at any time.

## Input, as measured on the sample vault (2026-12-12)

| Measure | Value |
|---|---|
| Pages (`.md`, all with front matter) | 3674 |
| Page types in use | 14 (13 declared + `organization`) |
| `##` sections (search chunks) | 22940 |
| Words | 1.18 M |
| Typed links in body (`[[pred::Target]]`) | 20477, of which `source` 18895 |
| Link values in front matter | 7777, of which `topic` 6772 |
| Plain links (`[[Target]]`) | 36532 |
| Links with display text (`[[Target\|text]]`) | 2883 |
| Heading anchors, embeds | 0, 0 |
| Page language | `de` throughout; English only in aliases, work titles, terms |

Ontology features that drive the design:

- Node label = `type`; scalar front matter = node properties.
- Edge type = predicate, about 25, closed vocabulary, written in one
  canonical direction. Plain links become `links_to`.
- `source` edges carry a free-text locator (the rest of the list item).
- Three symmetric predicates (stored once), four transitive ones.
- Domain/range per predicate.
- Links resolve by title, alias, or (for works) file stem.
- Three navigation predicates are excluded from the content graph.

Deviations found in the sample; the importer must report these, not guess:

- Undeclared type `organization` (2 pages).
- Undeclared predicates `related` (3), front matter keys `birth`/`death` (1 each).
- File stem is declared the stable ID, but 2 stems occur twice (a
  `concept` and an `application` each), and 1 title occurs twice.
- 68 front matter lines use YAML block lists despite the "flat YAML" rule.
- `lang` and `status` missing on 5 and 6 pages.

## Decision: property graph, not RDF

- 18895 of the typed edges need an edge property (the locator). In RDF
  that means reification or RDF-star on the dominant edge type.
- The ontology already defines the property-graph mapping itself.
- The vocabulary is small and closed. The only inference needed is
  symmetric and transitive closure, which is a traversal, not a reasoner.
- Embedded RDF stores bring no BM25, so search would live elsewhere anyway.
- RDF/SKOS stays available as an export, using the mapping table in the
  ontology.

Node identity is the vault-relative path without extension. Stem, title
and aliases are lookup keys; an ambiguous key is a validation error.

## Components

| Part | Choice | Verdict |
|---|---|---|
| Language | Rust | single static binary next to the vault |
| Markdown / front matter | `pulldown-cmark`, a YAML crate | wikilink + `pred::` parsing is a small custom pass |
| Ontology | machine-readable schema file in this repo | derived once from `ontology.md`; types, predicates, domain/range, symmetric/transitive, required fields |
| Search | `tantivy` | BM25, German and English stemmers, compound splitting filter |
| MCP | `rmcp` (official Rust SDK), stdio | 3.12.x seen on docs.rs, to be pinned at implementation |
| Graph store | see open question 1 | |

Versions and exact APIs are verified against the real crates before
implementation; nothing above is pinned yet.

### Search

- One document per `##` section, `summary` prepended, as the ontology
  specifies. Metadata: path, title, type, topics, status, cited works.
- Body: German analyzer (lowercase, compound split, German stemmer).
- Title and aliases: indexed raw, German-stemmed and English-stemmed,
  boosted. This is where English queries hit, since page text is German.
- A query runs against all fields; no language detection.
- Filters: type, topic, status.

### MCP tools (read-only)

`search`, `get` (page or section), `neighbors` (predicate, direction,
transitive), `path` (between two nodes), `schema` (types and predicates
with usage counts), `health` (validation report).

## Open questions

1. **Graph store.** At 3.7k nodes and 64k edges any store works; the
   question is the query surface.
   - SQLite (node and edge tables, recursive CTEs): most durable, fixed
     tools only. Recommended if agents use the tools above.
   - Ladybug (community fork of the archived Kuzu, Cypher, C++ via FFI):
     recommended only if agents should send free-form Cypher. Young fork,
     maintenance to be checked.
   - Pure-Rust newcomers (Grafeo and others): unproven.
2. **Free-form query tool** for agents (Cypher), or fixed tools only?
   Decides question 1.
3. **Ingest path.** A directory dump as today, or the live wiki that the
   sample's own tooling (`wiki_get`, `wiki_neighbors`, ...) serves? And
   rebuild on demand or watch for changes?
4. **Tool names.** Mirror the existing `wiki_*` names or use new ones?
5. **Compound dictionary.** The splitter needs a German word list;
   source and license to be chosen.
6. **Strictness.** Should deviations (list above) fail the import or be
   imported and reported?
7. **Vectors.** The ontology mentions RAG. BM25 only for now, or plan for
   embeddings?
