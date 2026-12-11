/*
 * Flint Spark Launcher (FSL), a modified version of Hello Minecraft! Launcher.
 * Copyright (C) 2026 FSL contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.ui.fsl;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/// Launch-side diagnostics.
///
/// The launcher keeps its own log next to the game's, but the packaged executable starts with
/// logging disabled, so a game that disappears right after its window shows up leaves no trace of
/// who ended the process. Every place that can stop the game or shut the launcher down therefore
/// appends one line - with the calling stack - to `%APPDATA%\.hmcl\fsl-diag.log`, which is plain
/// UTF-8 and always written.
///
/// Deliberately dependency free and failure tolerant: diagnostics must never be able to break a
/// launch.
public final class FslDiag {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private static final Object LOCK = new Object();

    private FslDiag() {
    }

    public static void log(String tag) {
        try {
            StringBuilder line = new StringBuilder(512);
            line.append(LocalDateTime.now().format(TIME))
                    .append(" [").append(Thread.currentThread().getName()).append("] ")
                    .append(tag);

            StackTraceElement[] stack = Thread.currentThread().getStackTrace();
            // Skip getStackTrace() and this method itself.
            for (int i = 2; i < stack.length; i++) {
                StackTraceElement frame = stack[i];
                String className = frame.getClassName();
                if (className.startsWith("java.lang.Thread") || className.startsWith("org.jackhuang.hmcl.ui.fsl.FslDiag"))
                    continue;
                line.append("\n    at ").append(frame);
                if (i > 22)
                    break;
            }
            line.append('\n');

            synchronized (LOCK) {
                Path file = logFile();
                Files.createDirectories(file.getParent());
                Files.write(file, line.toString().getBytes(StandardCharsets.UTF_8),
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (Throwable ignored) {
            // Never let diagnostics break the launch.
        }
    }

    /// Writes a single line without the calling stack. Used for launch-path timing marks, where the
    /// stack would only bloat the file and the order of the lines already tells the story.
    public static void timing(String tag) {
        try {
            StringBuilder line = new StringBuilder(128);
            line.append(LocalDateTime.now().format(TIME))
                    .append(" [").append(Thread.currentThread().getName()).append("] ")
                    .append(tag).append('\n');

            synchronized (LOCK) {
                Path file = logFile();
                Files.createDirectories(file.getParent());
                Files.write(file, line.toString().getBytes(StandardCharsets.UTF_8),
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (Throwable ignored) {
            // Never let diagnostics break the launch.
        }
    }

    private static Path logFile() throws IOException {
        String appData = System.getenv("APPDATA");
        if (appData == null)
            appData = System.getProperty("user.home");
        return Paths.get(appData, ".hmcl", "fsl-diag.log");
    }
}
