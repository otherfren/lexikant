// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import io.github.otherfren.lexikant.Model.Graph;
import io.github.otherfren.lexikant.Model.Page;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// Small German wiki shared by store, index and engine tests.
final class FixtureWiki {

    static final Map<String, String> PAGES = new LinkedHashMap<>();

    static {
        PAGES.put("themen/eigentumsordnung.md", """
                ---
                type: topic
                title: Eigentumsordnung
                aliases: [Property order]
                summary: Überblick über Begriffe und Prinzipien des Eigentums.
                status: draft
                lang: de
                tags: [recht]
                ---
                # Eigentumsordnung

                Dieses Thema sammelt [[Eigentum]], [[Privateigentum]] und [[Selbsteigentum]].
                """);
        PAGES.put("begriffe/norm.md", """
                ---
                type: concept
                title: Norm
                aliases: [Rule]
                summary: Eine Regel des Handelns.
                status: draft
                lang: de
                topic: "[[Eigentumsordnung]]"
                tags: [recht]
                ---
                # Norm

                Eine Norm ist eine Regel des Handelns. Normen lassen sich in einer Datenbank erfassen.
                Jede Datenbank braucht Pflege, und die Datenbank bleibt ein Werkzeug.
                """);
        PAGES.put("begriffe/recht.md", """
                ---
                type: concept
                title: Recht
                aliases: [Right, Law]
                summary: Eine durchsetzbare Norm.
                status: draft
                lang: de
                topic: "[[Eigentumsordnung]]"
                is_a: "[[Norm]]"
                tags: [recht]
                ---
                # Recht

                Ein Recht ist eine durchsetzbare Norm.
                """);
        PAGES.put("begriffe/eigentum.md", """
                ---
                type: concept
                title: Eigentum
                aliases: [Property]
                summary: Das umfassende Herrschaftsrecht an einer Sache.
                status: reviewed
                lang: de
                topic: "[[Eigentumsordnung]]"
                is_a: "[[Recht]]"
                tags: [recht, oekonomie]
                ---
                # Eigentum

                Eigentum ist das umfassende Recht an einer Sache.

                ## Erwerb

                Eigentum wird durch Aneignung oder Vertrag erworben.

                ## Übertragung

                Eigentum geht durch Einigung und Übergabe über.

                ## Abgrenzung

                Eigentum ist nicht [[contrasts_with::Besitz]].
                """);
        PAGES.put("begriffe/besitz.md", """
                ---
                type: concept
                title: Besitz
                aliases: [Possession]
                summary: Die tatsächliche Herrschaft über eine Sache.
                status: draft
                lang: de
                topic: "[[Eigentumsordnung]]"
                tags: [recht]
                ---
                # Besitz

                Besitz ist die tatsächliche Herrschaft über eine Sache.
                """);
        PAGES.put("begriffe/privateigentum.md", """
                ---
                type: concept
                title: Privateigentum
                aliases: [Private property]
                summary: Eigentum Einzelner an Gütern und Produktionsmitteln.
                status: draft
                lang: de
                topic: "[[Eigentumsordnung]]"
                is_a: "[[Eigentum]]"
                tags: [oekonomie]
                ---
                # Privateigentum

                Privateigentum an Produktionsmitteln steht im Zentrum der Marktwirtschaft.

                - [[source::Die Ethik der Freiheit]], S. 45
                """);
        PAGES.put("prinzipien/selbsteigentum.md", """
                ---
                type: principle
                title: Selbsteigentum
                aliases: [Self-ownership]
                summary: Jeder Mensch gehört sich selbst.
                status: draft
                lang: de
                topic: "[[Eigentumsordnung]]"
                held_by: "[[Murray Rothbard]]"
                presupposes: "[[Eigentum]]"
                ---
                # Selbsteigentum

                Jeder Mensch ist Eigentümer seiner selbst.

                - [[source::Die Ethik der Freiheit]], Kap. 6
                """);
        PAGES.put("personen/rothbard.md", """
                ---
                type: person
                title: Murray Rothbard
                aliases: [Rothbard]
                summary: Ökonom und Philosoph.
                status: stub
                lang: de
                topic: "[[Eigentumsordnung]]"
                born: 1926
                ---
                # Murray Rothbard

                Ökonom und Philosoph. Seine Schriften gehören in jede Wissensdatenbank zur Freiheit.
                """);
        PAGES.put("werke/ethik-der-freiheit.md", """
                ---
                type: work
                title: Die Ethik der Freiheit
                aliases: [The Ethics of Liberty]
                summary: Hauptwerk zur Ethik des Eigentums.
                status: draft
                lang: de
                topic: "[[Eigentumsordnung]]"
                author: "[[Murray Rothbard]]"
                year: 1982
                ---
                # Die Ethik der Freiheit

                Das Buch bündelt Wissen über Ethik. Wissen über Recht steht neben Wissen über Eigentum.
                """);
    }

    private FixtureWiki() {}

    static List<Page> pages() {
        return PAGES.entrySet().stream().map(e -> PageParser.parse(e.getKey(), e.getValue())).toList();
    }

    static Graph graph() {
        return GraphBuilder.build(pages(), OntologyTest.fixture());
    }

    static void writeTo(Path dir) throws IOException {
        for (var e : PAGES.entrySet()) {
            Path f = dir.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
        }
    }
}
