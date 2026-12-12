// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.otherfren.lexikant.Model.Page;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VaultReaderTest {

    @TempDir
    Path wiki;

    private void write(String rel, byte[] bytes) throws Exception {
        Path f = wiki.resolve(rel);
        Files.createDirectories(f.getParent());
        Files.write(f, bytes);
    }

    private void write(String rel, String text) throws Exception {
        write(rel, text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void readsMarkdownSortedAndSkipsHidden() throws Exception {
        write("z.md", "---\ntype: meta\n---\nZ");
        write("begriffe/eigentum.md", "---\ntype: concept\n---\nÜber Eigentum.");
        write("begriffe/notes.txt", "kein Markdown");
        write(".obsidian/x.md", "versteckt");
        write("begriffe/.entwurf.md", "versteckt");
        write("a/.cache/y.md", "versteckt");

        List<Page> pages = VaultReader.read(wiki);

        assertThat(pages).extracting(Page::path).containsExactly("begriffe/eigentum.md", "z.md");
        assertThat(pages.get(0).stem()).isEqualTo("eigentum");
        assertThat(pages.get(0).sections().get(0).text()).isEqualTo("Über Eigentum.");
        assertThat(pages.get(0).problems()).isEmpty();
    }

    @Test
    void flagsInvalidUtf8AndReadsWithReplacement() throws Exception {
        write("kaputt.md", new byte[] {'-', '-', '-', '\n', 't', 'y', 'p', 'e', ':', ' ', 'x', '\n', '-', '-', '-', '\n',
                'A', (byte) 0xFF, 'B'});

        Page p = VaultReader.read(wiki).get(0);

        assertThat(p.problems()).containsExactly("bad_encoding");
        assertThat(p.content()).contains("A�B");
        assertThat(p.frontMatter().get("type")).isEqualTo("x");
    }

    @Test
    void symlinksAreNotFollowed(@TempDir Path outside) throws Exception {
        write("a/seite.md", "---\ntype: concept\n---\nText.");
        Files.writeString(outside.resolve("geheim.md"), "draussen");
        Files.createSymbolicLink(wiki.resolve("a/schleife"), wiki.resolve("a"));
        Files.createSymbolicLink(wiki.resolve("raus"), outside);
        Files.createSymbolicLink(wiki.resolve("geheim.md"), outside.resolve("geheim.md"));

        assertThat(VaultReader.read(wiki)).extracting(Page::path).containsExactly("a/seite.md");
    }
}
