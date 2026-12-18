// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import io.github.otherfren.lexikant.Model.Page;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

public final class VaultReader {

    private VaultReader() {}

    public static List<Page> read(Path wikiDir) throws IOException {
        Path root = wikiDir.toAbsolutePath().normalize();
        List<Path> files = new ArrayList<>();
        discover(root, files::add);
        List<Page> pages = new ArrayList<>();
        for (Path f : files) {
            pages.add(readPage(root, f));
        }
        pages.sort(Comparator.comparing(Page::path));
        return List.copyOf(pages);
    }

    static void discover(Path root, java.util.function.Consumer<Path> accept) throws IOException {
        discoverWithAttributes(root, (path, attrs) -> accept.accept(path));
    }

    static void discoverWithAttributes(Path root, java.util.function.BiConsumer<Path, BasicFileAttributes> accept) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                return !dir.equals(root) && hidden(dir) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile() && !hidden(file) && file.getFileName().toString().endsWith(".md")) {
                    accept.accept(file, attrs);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static String digest(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static Page readPage(Path root, Path f) throws IOException {
        return parse(root, f, Files.readAllBytes(f));
    }

    static Page parse(Path root, Path f, byte[] bytes) {
        String rel = StreamSupport.stream(root.relativize(f).spliterator(), false)
                .map(Path::toString).collect(Collectors.joining("/"));
        String text;
        boolean badEncoding = false;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            text = new String(bytes, StandardCharsets.UTF_8);
            badEncoding = true;
        }
        Page p = PageParser.parse(rel, text);
        if (badEncoding) {
            List<String> problems = new ArrayList<>(p.problems());
            problems.add("bad_encoding");
            p = new Page(p.path(), p.stem(), p.frontMatter(), p.content(), p.sections(), p.links(), List.copyOf(problems));
        }
        return p;
    }

    private static boolean hidden(Path p) {
        return p.getFileName().toString().startsWith(".");
    }
}
