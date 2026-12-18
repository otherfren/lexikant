# Issue: `ontology.yaml` aus `liberty-wiki-de_2026_12_16` enthält keine Relationseigenschaften

**Betrifft:** `wiki_2026_12_16/ontology.yaml` (geliefert im Archiv `liberty-wiki-de_2026_12_16.tar.gz`)
**Gefunden:** 2026-12-16, beim Umstellen von lexikant auf die neue Wiki-Version
**Schwere:** hoch. Der Index startet ohne Fehler und ohne Warnung, verliert aber still Fundstellen und Navigationsfilter und meldet falsche Befunde.

## Zusammenfassung

Die mitgelieferte `ontology.yaml` beschreibt Typen und erlaubte Richtungen (`from`/`to`), aber keine Eigenschaften der Prädikate. Es fehlen `symmetric`, `transitive`, `same_type`, `locator`, `text` und `navigation`. Das widerspricht der eigenen `ontology.md`: Sie ist laut Wiki maßgeblich und legt genau diese Eigenschaften fest. Die Ableitung `ontology.md` → `ontology.yaml` verliert also Information.

## Belege in `ontology.md`

- Zeile 109: `contradicts`, `contrasts_with` und `related_to` sind symmetrisch; "der Export fasst das Paar zu einer Kante zusammen".
- Zeilen 117-131: `is_a` ist transitiv und verbindet nur gleiche Typen; `part_of`, `presupposes` und `derived_from` sind transitiv; `contradicts`, `contrasts_with` und `related_to` sind symmetrisch.
- Zeile 166: `source` - "die Fundstelle steht im selben Listenpunkt".
- Zeile 172: Die Navigationsprädikate `startpunkt`, `gliederung` und `howto` "gehören nicht zum inhaltlichen Graphen und werden beim Export ausgelassen".

## Was die fehlenden Angaben in lexikant bewirken

Geprüft im Quellcode von lexikant (`GraphBuilder.java`, `H2Store.java`):

| Angabe | Wirkung in lexikant | Folge, wenn sie fehlt |
|---|---|---|
| `locator` bei `source` | Der Text nach dem Link wird als Fundstelle gespeichert und gehört zum Kantenschlüssel (`GraphBuilder.link`). | Fundstellen fehlen in `wiki_links`. Mehrere `source`-Links auf dasselbe Werk mit verschiedenen Fundstellen fallen zu einer Kante zusammen. |
| `navigation` bei `startpunkt`, `gliederung`, `howto` | Solche Kanten werden nicht in den Graphen aufgenommen. | Navigationskanten der Meta-Seiten landen im inhaltlichen Graphen. |
| `symmetric` bei `contradicts`, `contrasts_with`, `related_to` | A→B und B→A werden zu einer Kante zusammengefasst und in beide Richtungen ausgegeben (`H2Store`). Bei der Orphan-Prüfung zählen beide Enden. | Gegenseitig eingetragene Paare werden doppelt gezählt. Die Gegenrichtung erscheint als eingehende statt als symmetrische Kante. |
| `text` bei `author` | Werte ohne Link (zum Beispiel ein Autorenname ohne eigene Seite) sind erlaubt. | Jeder solche Wert wird als `text_relation`-Befund gemeldet. |
| `same_type` bei `is_a` | Prüft, ob Quelle und Ziel denselben Typ haben. | Die Prüfung entfällt. |
| `transitive` | Wird eingelesen, aber derzeit nicht ausgewertet. `wiki_neighbors` schließt die Relation mit `transitive: true` auch ohne diese Angabe. | Keine Folge. Die Angabe sollte aber trotzdem enthalten sein, damit die Datei der Spezifikation entspricht. |

## Messung

Dasselbe Wiki (4160 Seiten) mit drei Ontologie-Dateien, jeweils nach einem Neustart von lexikant:

| Ontologie | Kanten | Befunde | `from_violation` | `to_violation` | `ambiguous_link` | `text_relation` |
|---|---|---|---|---|---|---|
| alt: `lexikant/ontology.yaml` (Stand 2026-12-12) | 68773 | 158 | 103 | 6 | 20 | 3 |
| neu: `ontology.yaml` aus dem Archiv, unverändert | 58961 | 83 | 0 | 0 | 0 | 57 |
| neu, mit nachgetragenen Eigenschaften | 68793 | 29 | 0 | 0 | 0 | 3 |

So lassen sich die Zahlen lesen:

- **Alt:** Die Kanten stimmen, aber die `from`/`to`-Listen sind veraltet. Das ergibt 109 falsche Verletzungen der erlaubten Richtungen.
- **Neu, unverändert:** Die Richtungen stimmen, aber es fehlen 9832 Kanten. Das sind vor allem `source`-Kanten, die ohne Fundstelle zusammengefallen sind. Dazu kommen 54 zusätzliche `text_relation`-Befunde, wahrscheinlich aus `author`.
- **Neu, mit Eigenschaften:** Die Kantenzahl liegt auf dem alten Stand, die Richtungen sind aktuell. Übrig bleiben 29 Befunde, die alle echte Fehler im Inhalt sind (siehe unten).

Stichprobe zur Fundstelle: `begriffe/ordnung-ohne-staat/attentatsmarkt.md` hat nach der Korrektur sechs `source`-Kanten auf `werke/bell/bell-assassination-politics.md`, jede mit eigener Fundstelle (zum Beispiel "Part 1, S. 1-3 ..."). Ohne `locator` ist es eine einzige Kante ohne Fundstelle.

## Reproduktion

1. lexikant mit `--ontology wiki_2026_12_16/ontology.yaml` (unverändert aus dem Archiv) starten.
2. `wiki_health` aufrufen: 58961 Kanten, 57 `text_relation`.
3. `wiki_links` für `begriffe/ordnung-ohne-staat/attentatsmarkt.md` mit `predicate: source` aufrufen: Es gibt keine `locator`-Werte, und Fundstellen zum selben Werk sind zusammengefallen.
4. Beim Start erscheint keine Warnung, `ontology_error` ist null.

## Vorgeschlagene Lösung

**Im Wiki (Ursache):**
- Die Erzeugung von `ontology.yaml` aus `ontology.md` muss die Eigenschaften mitnehmen. Diese Einträge brauchen sie:
  - `is_a: same_type, transitive`
  - `part_of`, `presupposes` und `derived_from`: jeweils `transitive`
  - `contradicts`, `contrasts_with` und `related_to`: jeweils `symmetric`
  - `source: locator`
  - `author: text`
  - `startpunkt`, `gliederung` und `howto`: jeweils `navigation`
- Alternativ: `ontology.yaml` von Hand pflegen und gegen `ontology.md` prüfen.

**In lexikant (damit so etwas nicht mehr still durchgeht):**
- Beim Einlesen warnen, wenn ein Prädikat auf `work` zeigt und kein `locator` gesetzt ist. Ebenso warnen, wenn `ontology.md` Eigenschaften nennt, die `ontology.yaml` nicht enthält.
- `transitive` wird eingelesen, aber nicht ausgewertet. Entweder die Angabe nutzen, zum Beispiel `transitive: true` in `wiki_neighbors` nur für transitive Prädikate erlauben, oder dokumentieren, dass sie nur zur Beschreibung dient.

## Derzeitige Umgehung

Die Eigenschaften sind lokal in `wiki_2026_12_16/ontology.yaml` nachgetragen; die Datei ist kommentiert. `from`/`to` und `link_keys` sind unverändert aus der gelieferten Datei übernommen. Bei der nächsten Wiki-Version wird die Datei wieder überschrieben, der Fehler kommt dann zurück, solange er im Wiki nicht behoben ist.

## Nicht Teil dieses Issues: verbleibende Befunde im Inhalt (29)

- `berufslizenzen-und-qualitaetsvorschriften.md` liegt doppelt vor, in `anwendungen/interventionismus-und-sozialismus/` und in `begriffe/interventionismus-und-sozialismus/`. Daher kommen 2 `duplicate_stem`, 2 `duplicate_title` und 2 der `duplicate_name`.
- 18 weitere `duplicate_name`: Aliasse, die mehrere Seiten tragen, zum Beispiel "Enterprising Education", "Archivbombe" und "Proprietary Community".
- 1 Orphan: `personen/ordnung-ohne-staat/jim-bell.md`. Zwei Seiten nennen "Jim Bell" in `held_by` als Text statt als Link (`text_relation`).
- `personen/staat-und-besteuerung/e-c-pasour.md`: `source` ist als Text eingetragen statt als Link.
- `institutionen/persoenliche-freiheit/wikileaks.md`: `aliases` ist leer.
