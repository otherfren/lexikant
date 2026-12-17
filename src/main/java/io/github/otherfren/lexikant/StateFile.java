// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import tools.jackson.databind.json.JsonMapper;

final class StateFile {
    static final JsonMapper JSON = JsonMapper.builder().build();

    static void save(Path path, Object state) throws IOException {
        Path tmp = Files.createTempFile(path.getParent(), ".state-", ".tmp");
        try {
            Files.write(tmp, JSON.writeValueAsBytes(state));
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
