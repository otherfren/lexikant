// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.encoder.PatternLayoutEncoder;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.slf4j.LoggerFactory;

final class ApplicationLog extends AppenderBase<ILoggingEvent> implements AutoCloseable {
    private final Logger root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    private final PatternLayoutEncoder encoder = new PatternLayoutEncoder();
    private final RollingLog file;
    private boolean failed;

    ApplicationLog(RollingLog file) throws IOException {
        this.file = file;
        file.append(new byte[0]);
        setContext(root.getLoggerContext());
        encoder.setContext(getContext());
        encoder.setCharset(StandardCharsets.UTF_8);
        encoder.setPattern("%date{yyyy-MM-dd'T'HH:mm:ss.SSSXXX} %level %logger{0} - %msg%n%ex");
        encoder.start();
        start();
        root.addAppender(this);
    }

    @Override
    protected void append(ILoggingEvent event) {
        try {
            file.append(encoder.encode(event));
            failed = false;
        } catch (IOException e) {
            if (!failed) {
                System.err.println("event=application_log_failed error=" + Engine.oneLine(e));
                failed = true;
            }
        }
    }

    @Override
    public void close() {
        root.detachAppender(this);
        stop();
        encoder.stop();
    }
}
