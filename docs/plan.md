# Plan für Logging, Zugriffsstatistik, Schemafehler-Erkennung und REST

Die folgenden Werte sind Vorschläge für die Umsetzung. Das bestehende Access-Log bleibt kompatibel.

## Dateien und Rotation

Alle Dateien liegen unter `--log`, standardmäßig in `<wiki-dir>.lexikant.log/`. Jede Logreihe rotiert unabhängig bei rund 10 MB und behält fünf Dateien. Die aktive Datei trägt die Nummer 0. Beim Neustart wird weiter angehängt. Zusammen belegen die drei Reihen rund 150 MB bei voller Auslastung. Der Statistikzustand kommt separat hinzu.

| Datei | Inhalt | Format |
|---|---|---|
| `application.0.log` | Start, Version, Konfiguration ohne Geheimnisse, Indexaufbau, Ontologie, Dateiwächter, Fehler samt Stacktraces und Shutdown | Text mit Zeitstempel und Log-Level |
| `access.0.log` | Einzelne HTTP-Anfragen einschließlich abgewiesener Anfragen | Bestehendes Key-Value-Format |
| `statistics.0.log` | Eine Zusammenfassung je abgeschlossenem Zeitintervall | JSON Lines |
| `statistics.state` | Laufende Zähler und zuletzt geschriebene Intervalle | Atomar ersetzter Zwischenstand ohne Rotation |

## Was gezählt wird

Ein View ist ein erfolgreicher Seitenabruf über `wiki_get` oder `GET /api/v1/page`. Wiederholte Abrufe zählen erneut. Suchtreffer, unbekannte Pfade, abgebrochene Übertragungen und MCP-Fehler zählen nicht als Views. Ein HTTP-Status 200 allein reicht dafür nicht aus.

| Feld | Bedeutung |
|---|---|
| `views`, `unique_pages` | Seitenabrufe und Anzahl verschiedener abgerufener Wiki-Pfade im Intervall |
| `requests` | Alle HTTP-Anfragen, einschließlich abgewiesener Anfragen |
| `tool_calls`, `tools` | Werkzeugaufrufe insgesamt und je Werkzeug |
| `searches`, `searches_without_results` | Erfolgreiche Suchen und davon Suchen ohne Treffer |
| `errors`, `unauthorized` | Fehlgeschlagene Anfragen und davon wegen fehlender oder ungültiger Authentifizierung abgewiesene Anfragen |
| `avg_duration_ms`, `max_duration_ms`, `p95_duration_ms` | Mittlere, maximale und 95. Perzentil der HTTP-Antwortzeit in Millisekunden |
| `bytes_served` | Übertragene Antwortkörper in Bytes |
| `top_pages` | Bis zu 20 Seiten nach Views absteigend, bei Gleichstand nach Pfad |

Die Statistik enthält keine IP-Adressen, Clientkennungen, User-Agents, API-Schlüssel, Rohargumente oder Suchtexte. Für Seitenstatistiken nur erfolgreich aufgelöste Wiki-Pfade verwenden.

## Zeitintervalle

Stunden enden zur vollen Stunde, Tage um Mitternacht, Wochen montags um Mitternacht und Monate am ersten Kalendertag um Mitternacht. Maßgeblich ist die lokale Systemzeitzone. Beginn und Ende mit UTC-Offset speichern, damit doppelte Stunden bei der Zeitumstellung unterscheidbar bleiben.

Der Abschlusszeitpunkt der Anfrage bestimmt das Intervall. Der Beginn gehört dazu, das Ende bereits zum Folgeintervall. Für jede Zeitspanne eigene Zähler, Seitenhäufigkeiten und ein speicherbegrenztes Laufzeithistogramm führen. Dadurch bleiben eindeutige Seiten und Perzentile auch über mehrere Stunden aussagekräftig.

Beispiel für eine Zeile in `statistics.0.log`

```json
{"period":"hour","start":"2026-12-17T14:00:00+01:00","end":"2026-12-17T15:00:00+01:00","views":3,"unique_pages":1,"requests":5,"tool_calls":4,"searches":1,"searches_without_results":0,"errors":1,"unauthorized":1,"avg_duration_ms":12,"max_duration_ms":20,"p95_duration_ms":20,"bytes_served":8400,"tools":{"wiki_get":3,"wiki_search":1},"top_pages":[{"path":"begriffe/freiheit.md","views":3}]}
```

## Umsetzung

1. In `pom.xml` SLF4J Simple durch Logback ersetzen. In `Main` die Dateiausgabe vor den ersten Startwarnungen einrichten. Konsolenausgabe und bisherige Log-Level erhalten. Beim Herunterfahren das letzte Betriebsereignis vor dem Schließen schreiben.
2. In `HttpService` den Erfolg des Werkzeugaufrufs und den aufgelösten Seitenpfad an den vorhandenen Request-Kontext übergeben. Im `AccessFilter` beim Abschluss genau einmal Status, Dauer, Antwortgröße und Werkzeugdaten an `Statistics` übergeben. Das Access-Log unverändert weiterführen.
3. In `Statistics` parallel eintreffende Ereignisse sicher aggregieren. Eine austauschbare Uhr erleichtert Grenzfalltests. Ein Hintergrundjob schließt Intervalle auch ohne eintreffende Requests ab. `StatisticsLog` schreibt die Zusammenfassungen und rotiert die Dateien.
4. In `StatisticsState` alle 60 Sekunden und beim regulären Herunterfahren einen konsistenten Zwischenstand über eine temporäre Datei im selben Verzeichnis atomar ersetzen. Die Statistik bleibt unabhängig vom löschbaren Wiki-Index.
5. Beim Start den Zustand laden und fällige Intervalle nachtragen. Vor erneutem Schreiben anhand von Zeitraum, Beginn und Ende mit den zuletzt protokollierten Intervallen abgleichen. Reine Ausfallzeiten nicht als gemessene Nullwerte ausgeben.
6. Schreibfehler im Betriebslog melden und die Wiki-Abfragen weiter bedienen. Fehlgeschlagene Statistikschreibvorgänge erneut versuchen. Bei einem Absturz können seit der letzten erfolgreichen Sicherung erfasste Zugriffe verloren gehen, im Normalbetrieb bis zu 60 Sekunden.
7. Formate, Zählregeln, Dateipfade, Aufbewahrung und Datenschutz in der README dokumentieren.

## Abnahmetests

- Rotation und Aufbewahrung aller drei Reihen mit kleinen Testgrenzen, Fortsetzung nach Neustart.
- Parallelzugriffe, wiederholte Views, MCP-Fehler mit HTTP 200, abgelehnte Anfragen und leere Suchergebnisse.
- Stunden-, Tages-, Wochen- und Monatswechsel, beide Zeitumstellungen und Intervalle ohne Anfragen.
- Neustart mitten im Intervall und nach dem Schreiben vor der Zustandssicherung, ohne doppelte Zusammenfassungen.
- Schreibfehler, beschädigter Zwischenstand und Weiterbetrieb der Wiki-Abfragen.
- Keine Zugangsdaten in den Logs und keine personenbezogenen Anfragedaten im Statistik-Log.
- Gesamte Testsuite mit `mvn verify` ausführen.

## Automatische Schemafehler-Erkennung

Zuerst den Vergleich der Ontologien und die Erkennung statistischer Auffälligkeiten umsetzen. Ziel ist, auch teilweise fehlende Relationseigenschaften nach einem Wiki-Update zu erkennen. Die bestehende Warnung für vollständig fehlende Flags bleibt erhalten.

### Vergleichsgrundlage

- Nach dem ersten erfolgreichen Indexaufbau je Wiki die normalisierte Ontologie, Seiten- und Kantenzahlen sowie Befunde je Art in `ontology-baseline.json` im Logverzeichnis atomar speichern. Die Datei übersteht Neustarts und den Neuaufbau des Index. Bei fehlender Vergleichsbasis nur die Prüfungen der aktuellen Ontologie ausführen.
- Bei jedem Neuaufbau die neuen Werte mit dem letzten unauffälligen oder ausdrücklich bestätigten Stand vergleichen. Die Referenz nur nach erfolgreichem Indexwechsel aktualisieren. Bei Warnungen die bisherige Referenz behalten, bis die Auffälligkeit behoben oder der neue Stand ausdrücklich übernommen wurde.
- Beim Vergleich Kommentare und die Reihenfolge von YAML-Schlüsseln ignorieren. Die Reihenfolge der Auflösungsschlüssel in `link_keys` berücksichtigen.

### Warnregeln

| Prüfung | Auslöser |
|---|---|
| Schemaänderung | Typ oder Prädikat entfällt, ein bisher aktives Flag fehlt oder wird deaktiviert, etwa `source.locator` oder `author.text` |
| Linkauflösung | Änderungen an `from`, `to`, `plain_link` oder `link_keys` mit altem und neuem Wert ausweisen |
| Kantenverlust | Als Startwert mindestens 10 % und mindestens 20 Kanten weniger. Die Veränderung der Seitenzahl zur Einordnung mit ausgeben |
| Auffällige Befunde | Je Befundart mindestens 10 zusätzliche Fälle und mindestens eine Verdopplung. Bei einem Ausgangswert von null genügen 10 neue Fälle |

Die Schwellenwerte sind Vorschläge. Statistische Auffälligkeiten können auch durch reguläre Inhaltsänderungen entstehen. Sie begründen einen Prüfhinweis und lösen keine automatische Korrektur aus.

### Ausgabe und Fehlerverhalten

Warnungen beim Start und bei Änderungen ins Betriebslog schreiben und über `wiki_health` als strukturierte Liste mit Prüfregel, betroffenem Feld, Vergleichswert und aktuellem Wert bereitstellen. Das bestehende Feld `status.ontology_warning` kompatibel halten. Identische Warnungen bis zur Behebung sichtbar halten, ohne sie bei jedem Neuaufbau erneut zu protokollieren.

Beispiel mit Messwerten aus dem dokumentierten Wiki-Export vom 16.12.2026

```text
WARN event=ontology_flag_lost predicate=source flag=locator previous=true current=missing
WARN event=edge_count_drop previous=68773 current=58961 change_pct=-14.3
WARN event=finding_increase kind=text_relation previous=3 current=57
```

Gültige Ontologien mit Warnungen bleiben nutzbar. Bei ungültiger Ontologie gilt das bisherige Verhalten. Der Start schlägt fehl, beim Neuladen bleibt die letzte gültige Ontologie aktiv.

### Weitere Prüfungen

- YAML auf unbekannte Schlüssel, Tippfehler, doppelte Definitionen und falsche Werttypen prüfen.
- Widersprüche erkennen, etwa `same_type: true` bei disjunkten, ausdrücklich eingeschränkten Quell- und Zieltypen.
- Häufige gegenseitige Links als möglichen Hinweis auf fehlendes `symmetric` melden. Solche Hinweise getrennt von eindeutigen Schemafehlern ausweisen.
- Optional eine geprüfte Referenzontologie vorgeben, damit der Vergleich schon beim ersten Import möglich ist.

### Abnahmetests

- Erstimport, Neustart, unveränderte Ontologie und reine YAML-Umformatierung.
- Einzelnes fehlendes Flag bei weiterhin gesetzten anderen Flags sowie vollständiger Verlust aller Flags.
- Kantenverlust und Anstieg einzelner Befundarten an den Schwellenwerten, einschließlich Ausgangswert null.
- Fehlgeschlagener Neuaufbau, wiederholte Warnung, Behebung und bewusste Übernahme einer geänderten Referenz.
- Übereinstimmende Meldungen in Betriebslog und `wiki_health` ohne automatische Änderung der Wiki-Dateien.

## REST parallel zu MCP

Vorschlag für Version 1: Im bestehenden Jetty-Server auf demselben Port ein zusätzliches Servlet unter `/api/v1/*` registrieren. Die bestehende MCP-Schnittstelle unter `/mcp` bleibt unverändert. Beide greifen über die Abfragemethoden in `Tools` auf dieselbe `Engine` und denselben Index zu. Alle Operationen sind lesend.

| REST-Endpunkt | MCP-Werkzeug |
|---|---|
| `POST /api/v1/search` | `wiki_search` |
| `GET /api/v1/page?path=begriffe/freiheit.md` | `wiki_get` |
| `GET /api/v1/pages` | `wiki_list` |
| `GET /api/v1/links?path=…` | `wiki_links` |
| `GET /api/v1/neighbors?path=…` | `wiki_neighbors` |
| `GET /api/v1/resolve?name=…` | `wiki_resolve` |
| `GET /api/v1/props` | `wiki_props` |
| `GET /api/v1/health` | `wiki_health` |

### Vertrag und Betrieb

- Die Suche nimmt wegen der verschachtelten Filter für `props` und `relation` einen JSON-Body entgegen. GET-Anfragen verwenden URL-kodierte Parameter. Namen, Standardwerte, Limits und Cursor entsprechen den MCP-Werkzeugen. REST liefert die Ergebnisobjekte direkt als JSON.
- Einheitliche JSON-Fehler mit `code` und `message`. HTTP 400 bei ungültigen Parametern, 401 bei fehlender oder falscher Authentifizierung, 404 bei unbekannter Seite, 405 bei falscher Methode, 413 bei zu großem Body und 503 bei noch nicht verfügbarem Index. Der Health-Endpunkt bleibt während des Aufbaus abfragbar.
- Den vorhandenen Bearer-Schlüssel und `AccessFilter` für beide Schnittstellen nutzen. Die bisher im MCP-Transport durchgesetzten Host- und Origin-Prüfungen sowie die Größenbegrenzung von 1 MiB auch für REST sicherstellen.
- Im Access-Log und in der Statistik nach `mcp` und `rest` unterscheiden. Views und Suchen zusätzlich gemeinsam ausweisen. Pro Anfrage nur einmal zählen. `tool_calls` und `tools` bleiben MCP-spezifisch. REST-Aufrufe je Route separat zählen.
- Endpunkte, Parameter, Fehler und Beispiele in einer OpenAPI-Datei und der README dokumentieren.

### Abnahmetests

- Alle acht Abfragen über beide Schnittstellen mit denselben Testdaten vergleichen, einschließlich Filtern, Umlauten in Pfaden und Folgeseiten.
- Gleichzeitige REST- und MCP-Zugriffe während eines Indexwechsels prüfen.
- Authentifizierung, Host, Origin, Größenlimits, Fehlerantworten und Schutz des Schlüssels in den Logs für beide Schnittstellen testen.
- Je ein erfolgreicher Seitenabruf über REST und MCP für denselben Pfad ergibt zwei Views und eine eindeutige Seite.

### Wiki-Übersicht in `../wikis` anpassen

Zum REST-Rollout auch den Generator der Wiki-Übersicht aktualisieren.

- In `../wikis/src/main.rs` pro Wiki das optionale TOML-Feld `rest_endpoint` für die öffentliche REST-Basis-URL ergänzen, etwa `https://example.org/api/v1/`. Das bisherige Feld `endpoint` bleibt die MCP-URL.
- Die REST-URL neben der MCP-URL mit eigenem Kopierknopf auf Deutsch und Englisch anzeigen. Für beide gilt derselbe API-Key. Schlüssel oder Kontaktverweis wie bisher nur einmal anzeigen.
- `example.toml`, README und die Konfiguration der Wikis mit aktivierter REST-Schnittstelle aktualisieren. Die Übersicht mit `./generate.sh` neu erzeugen.
- Direkt neben jeder REST-URL einen Link „REST-Anleitung für Agenten“ / „REST guide for agents“ anzeigen. Als gemeinsames Ziel beim Generieren der Übersicht eine statische Seite `site/rest.html` erzeugen, die ohne JavaScript lesbar ist.
- Auf der Anleitungsseite erklären, wie ein Agent die REST-Basis-URL des ausgewählten Wikis verwendet und den gemeinsamen API-Key im Header `Authorization: Bearer <API_KEY>` übermittelt. Nur Platzhalter für Schlüssel verwenden.
- Anhand konkreter HTTP-Anfragen und JSON-Antworten zeigen, wie ein Agent mit `POST search` sucht, einen Treffer mit `GET page` über den URL-kodierten Pfad abruft und mit `GET links` Beziehungen verfolgt. Alle acht Endpunkte, Filter, Paginierung per `next_cursor` und den Umgang mit Fehlern und Indexaufbau erläutern. Die OpenAPI-Datei verlinken.
- Testen, dass beide URLs einzeln kopierbar sind, der Anleitungslink zur erzeugten Seite führt und Wikis ohne `rest_endpoint` unverändert erscheinen. Die Beispiele gegen die REST-Implementierung prüfen.

## Optionale Erweiterungen

Eine tägliche Aufschlüsselung aller Seiten einschließlich ungelesener Seiten und ein MCP-Werkzeug `wiki_statistics` können später ergänzt werden. Vorher den zusätzlichen Speicherbedarf und die gewünschte Aufbewahrungsdauer klären.
