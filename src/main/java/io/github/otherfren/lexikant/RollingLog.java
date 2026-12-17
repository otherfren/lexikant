// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

record RollingLog(Path dir, String name, long limit) {
    Path file(int number) {
        return dir.resolve(name + "." + number + ".log");
    }

    // Only rotate between records. The caller serializes writes.
    void append(byte[] record) throws IOException {
        Path current = file(0);
        if (Files.exists(current) && Files.size(current) + record.length > limit) {
            for (int i = AccessLog.COUNT - 1; i > 0; i--) {
                Path older = file(i - 1);
                if (Files.exists(older)) {
                    Files.move(older, file(i), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        Files.write(current, record, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
