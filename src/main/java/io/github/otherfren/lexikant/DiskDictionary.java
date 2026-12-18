// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;

// German dictionary entries are letter-only strings of at most MAX_PART UTF-16 code units.
// A fixed record width supports binary search without retaining the vocabulary on the Java heap.
final class DiskDictionary extends AbstractSet<String> {
    private static final String FILE = "compounds.bin";
    private static final int WIDTH = CompoundSplitFilter.MAX_PART * Character.BYTES;
    private static final int CHUNK = 1 << 17;
    private final List<ByteBuffer> buffers = new ArrayList<>();
    private final int count;
    final String digest;

    static DiskDictionary create(Path dir, java.sql.PreparedStatement words) throws IOException, java.sql.SQLException {
        Path file = dir.resolve(FILE);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE, StandardOpenOption.CREATE,
                     StandardOpenOption.TRUNCATE_EXISTING);
             var out = new DataOutputStream(new BufferedOutputStream(java.nio.channels.Channels.newOutputStream(channel)));
             var rs = words.executeQuery()) {
            String previous = "";
            while (rs.next()) {
                String word = rs.getString(1);
                if (word.length() > CompoundSplitFilter.MAX_PART || word.compareTo(previous) <= 0)
                    throw new IOException("Invalid compound dictionary order");
                out.writeChars(word);
                for (int i = word.length(); i < CompoundSplitFilter.MAX_PART; i++) out.writeChar(0);
                previous = word;
            }
            out.flush();
            channel.force(true);
        }
        return new DiskDictionary(dir);
    }

    DiskDictionary(Path dir) throws IOException {
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
        try (FileChannel file = FileChannel.open(dir.resolve(FILE))) {
            long length = file.size();
            if (length % WIDTH != 0) throw new IOException("Partial compound dictionary entry");
            count = Math.toIntExact(length / WIDTH);
            for (long offset = 0; offset < length; offset += CHUNK * WIDTH) {
                var chunk = file.map(FileChannel.MapMode.READ_ONLY, offset, Math.min(CHUNK * WIDTH, length - offset));
                sha.update(chunk.duplicate());
                buffers.add(chunk);
            }
        }
        digest = HexFormat.of().formatHex(sha.digest());
    }

    @Override public int size() { return count; }

    @Override
    public boolean contains(Object candidate) {
        if (!(candidate instanceof String word) || word.length() > CompoundSplitFilter.MAX_PART) return false;
        int low = 0;
        int high = count;
        while (low < high) {
            int middle = (low + high) >>> 1;
            ByteBuffer data = buffers.get(middle / CHUNK);
            int start = middle % CHUNK * WIDTH;
            int diff = 0;
            for (int j = 0; j < CompoundSplitFilter.MAX_PART; j++) {
                int c = j < word.length() ? word.charAt(j) : 0;
                diff = c - data.getChar(start + 2 * j);
                if (diff != 0 || c == 0) break;
            }
            if (diff == 0) return true;
            if (diff < 0) high = middle;
            else low = middle + 1;
        }
        return false;
    }

    @Override
    public Iterator<String> iterator() {
        return java.util.stream.IntStream.range(0, count).mapToObj(index -> {
            ByteBuffer data = buffers.get(index / CHUNK);
            int start = index % CHUNK * WIDTH;
            StringBuilder word = new StringBuilder();
            for (int j = 0; j < WIDTH; j += 2) {
                char c = data.getChar(start + j);
                if (c == 0) break;
                word.append(c);
            }
            return word.toString();
        }).iterator();
    }
}
