// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

// Holds only the key's SHA-256: comparing digests takes the same time whatever the key's length.
final class ApiKey {

    enum State { CREATED, LOADED, REPLACED }

    static final int MIN_LENGTH = 32;
    private static final int MAX_FILE = 4096;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Set<PosixFilePermission> OWNER_RW =
            EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
    private static final Set<PosixFilePermission> OWNER_RWX = EnumSet.of(PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE);

    private final Path file;
    private final State state;
    private final String reason;
    private final String exposed;
    private final byte[] digest;

    private ApiKey(Path file, State state, String reason, String exposed, String key) {
        this.file = file;
        this.state = state;
        this.reason = reason;
        this.exposed = exposed;
        this.digest = sha256(key);
    }

    static ApiKey load(Path file) {
        BasicFileAttributes a;
        try {
            a = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            // CREATE_NEW never touches an existing file, so any doubt about existence goes this way
            String key = generate();
            create(file, key);
            return new ApiKey(file, State.CREATED, null, null, key);
        }
        if (a.isSymbolicLink()) {
            throw refusal(file, "symbolic link, pass the file itself");
        }
        if (!a.isRegularFile()) {
            throw refusal(file, "not a regular file, pass a file path");
        }
        byte[] raw;
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            raw = in.readNBytes(MAX_FILE + 1);
        } catch (IOException e) {
            throw refusal(file, "not readable, fix its permissions");
        }
        if (raw.length > MAX_FILE) {
            throw refusal(file, "too large for a key file, pass another path");
        }
        String weak = weakness(raw);
        if (weak != null) {
            String key = generate();
            replace(file, key);
            return new ApiKey(file, State.REPLACED, weak, null, key);
        }
        return new ApiKey(file, State.LOADED, null, exposure(file), trim(new String(raw, StandardCharsets.ISO_8859_1)));
    }

    static ApiKey of(String key) {
        return new ApiKey(null, State.LOADED, null, null, key);
    }

    static String generate() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    // null when acceptable
    private static String weakness(byte[] raw) {
        String text = new String(raw, StandardCharsets.ISO_8859_1);
        String key = trim(text);
        if (key.isEmpty()) {
            return "empty";
        }
        if (text.lines().filter(l -> !l.isBlank()).count() > 1) {
            return "malformed";
        }
        if (!b64token(key)) {
            return "malformed";
        }
        // padding carries no entropy
        return key.replaceFirst("=+$", "").length() < MIN_LENGTH ? "too_short" : null;
    }

    // String.strip would also drop control characters around the key
    private static String trim(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && " \t\r\n".indexOf(s.charAt(start)) >= 0) {
            start++;
        }
        while (end > start && " \t\r\n".indexOf(s.charAt(end - 1)) >= 0) {
            end--;
        }
        return s.substring(start, end);
    }

    // RFC 6750 b64token, the syntax of a Bearer credential
    private static boolean b64token(String s) {
        int end = s.length();
        while (end > 0 && s.charAt(end - 1) == '=') {
            end--;
        }
        if (end == 0) {
            return false;
        }
        for (int i = 0; i < end; i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || "-._~+/".indexOf(c) >= 0;
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static String exposure(Path file) {
        if (!posix(file)) {
            return null;
        }
        try {
            Set<PosixFilePermission> p = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
            return OWNER_RWX.containsAll(p) ? null : PosixFilePermissions.toString(p);
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean posix(Path file) {
        return file.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    private static void create(Path file, String key) {
        boolean posix = posix(file);
        Path parent = file.getParent();
        try {
            if (parent != null && !Files.isDirectory(parent)) {
                Files.createDirectories(parent, posix
                        ? new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(OWNER_RWX)}
                        : new FileAttribute<?>[0]);
            }
        } catch (IOException e) {
            throw refusal(file, "cannot write (" + e.getClass().getSimpleName() + "), pass a writable path");
        }
        try {
            write(file, key, posix);
        } catch (FileAlreadyExistsException e) {
            throw refusal(file, "appeared while being created, start again");
        } catch (IOException e) {
            throw refusal(file, "cannot write (" + e.getClass().getSimpleName() + "), pass a writable path");
        }
    }

    // The new file never holds less than the whole key under its final name: a crash keeps the old one.
    private static void replace(Path file, String key) {
        Path tmp = file.resolveSibling("." + file.getFileName() + "." + Long.toUnsignedString(RANDOM.nextLong(), 36));
        try {
            write(tmp, key, posix(file));
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // the refusal below is what matters
            }
            throw refusal(file, "cannot write (" + e.getClass().getSimpleName() + "), pass a writable path");
        }
    }

    // Exclusive, with the permissions set by the creating open itself, so the key is never readable by others.
    private static void write(Path path, String key, boolean posix) throws IOException {
        Set<OpenOption> opts = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        FileAttribute<?>[] attrs = posix
                ? new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(OWNER_RW)}
                : new FileAttribute<?>[0];
        FileChannel ch = FileChannel.open(path, opts, attrs);
        try (ch) {
            ByteBuffer b = ByteBuffer.wrap((key + "\n").getBytes(StandardCharsets.US_ASCII));
            while (b.hasRemaining()) {
                ch.write(b);
            }
            ch.force(true);
        } catch (IOException e) {
            Files.deleteIfExists(path);
            throw e;
        }
    }

    private static Main.Refusal refusal(Path file, String problem) {
        return new Main.Refusal("--key-file " + file + ": " + problem);
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 missing", e);
        }
    }

    // RFC 9110: the scheme is case-insensitive, the credential is not; one header only.
    boolean permits(List<String> authorization) {
        if (authorization.size() != 1) {
            return false;
        }
        String h = authorization.get(0);
        int sp = h.indexOf(' ');
        if (sp < 0 || !h.substring(0, sp).equalsIgnoreCase("Bearer")) {
            return false;
        }
        int start = sp;
        while (start < h.length() && h.charAt(start) == ' ') {
            start++;
        }
        if (start == h.length()) {
            return false;
        }
        return MessageDigest.isEqual(digest, sha256(h.substring(start)));
    }

    Path file() {
        return file;
    }

    State state() {
        return state;
    }

    String reason() {
        return reason;
    }

    String exposed() {
        return exposed;
    }

    @Override
    public String toString() {
        return "ApiKey[file=" + file + ", state=" + state + "]";
    }
}
