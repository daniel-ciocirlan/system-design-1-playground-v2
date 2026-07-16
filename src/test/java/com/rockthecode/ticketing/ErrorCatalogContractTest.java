package com.rockthecode.ticketing;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The error catalog in docs/api.md is a contract, so it is tested like one: this
 * test scans the main sources for every error code the server can emit and fails
 * if the set differs from what the doc promises — in either direction. Add a code
 * without documenting it, or document a code nothing emits, and the build breaks.
 *
 * No containers, no HTTP — the sources themselves are the evidence. The trade-off
 * is that the scan is textual: codes must be string literals at their emit sites
 * (they are — see ErrorMapper and the ConflictException call sites). If a new
 * exception type starts carrying codes, add a pattern here.
 */
class ErrorCatalogContractTest {

    // every way a code literal reaches the wire today
    private static final Pattern[] EMIT_PATTERNS = {
            Pattern.compile("respond\\(ctx,\\s*\\d+,\\s*\"([A-Z][A-Z_]*)\""),
            Pattern.compile("new ConflictException\\(\\s*\"([A-Z][A-Z_]*)\""),
    };

    private static final Pattern DOC_ROW = Pattern.compile("^\\| `([A-Z][A-Z_]*)` \\|");

    @Test
    void docsListExactlyTheCodesTheServerCanEmit() throws IOException {
        Path root = projectRoot();
        Set<String> emitted = emittedCodes(root.resolve("src/main/java"));
        Set<String> documented = documentedCodes(root.resolve("docs/api.md"));

        // guard against the scanner itself rotting: a refactor that breaks the regexes
        // must fail loudly, not report an empty (vacuously matching) set
        assertTrue(emitted.size() >= 10,
                "source scan found only " + emitted + " — have the emit sites been refactored? update EMIT_PATTERNS");

        Set<String> undocumented = new TreeSet<>(emitted);
        undocumented.removeAll(documented);
        Set<String> ghost = new TreeSet<>(documented);
        ghost.removeAll(emitted);

        assertTrue(undocumented.isEmpty(),
                "codes the server can emit but docs/api.md does not list: " + undocumented);
        assertTrue(ghost.isEmpty(),
                "codes docs/api.md promises but nothing in src/main/java emits: " + ghost);
    }

    private static Set<String> emittedCodes(Path mainSources) throws IOException {
        assertTrue(Files.isDirectory(mainSources), "not found: " + mainSources
                + " — this test expects to run from the project root");
        Set<String> codes = new HashSet<>();
        try (Stream<Path> files = Files.walk(mainSources)) {
            files.filter(p -> p.toString().endsWith(".java")).forEach(file -> {
                String source = readString(file);
                for (Pattern pattern : EMIT_PATTERNS) {
                    Matcher m = pattern.matcher(source);
                    while (m.find()) {
                        codes.add(m.group(1));
                    }
                }
            });
        }
        return codes;
    }

    private static Set<String> documentedCodes(Path apiDoc) throws IOException {
        assertTrue(Files.isRegularFile(apiDoc), "not found: " + apiDoc);
        Set<String> codes = new HashSet<>();
        for (String line : Files.readAllLines(apiDoc)) {
            Matcher m = DOC_ROW.matcher(line);
            if (m.find()) {
                codes.add(m.group(1));
            }
        }
        return codes;
    }

    private static String readString(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path projectRoot() {
        // gradle runs tests with the module directory as the working directory
        return Path.of("").toAbsolutePath();
    }
}
