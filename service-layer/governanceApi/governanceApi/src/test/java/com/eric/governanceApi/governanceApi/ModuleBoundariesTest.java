package com.eric.governanceApi.governanceApi;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

// A module reaches another module through its public classes, never through its repositories
class ModuleBoundariesTest {

    private static final Path SOURCES = Path.of("src/main/java/com/eric/governanceApi/governanceApi");
    private static final Pattern REPOSITORY_IMPORT =
        Pattern.compile("^import com\\.eric\\.governanceApi\\.governanceApi\\.(\\w+)\\.repository\\.", Pattern.MULTILINE);

    private static Set<String> repositoryUsesAcrossModules() throws IOException {
        Set<String> found = new TreeSet<>();
        try (Stream<Path> files = Files.walk(SOURCES)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                Path relative = SOURCES.relativize(file);
                if (relative.getNameCount() < 2) continue;
                String module = relative.getName(0).toString();
                Matcher m = REPOSITORY_IMPORT.matcher(Files.readString(file));
                while (m.find()) {
                    if (!m.group(1).equals(module)) {
                        found.add(relative.toString().replace('\\', '/') + " -> " + m.group(1));
                    }
                }
            }
        }
        return found;
    }

    @Test
    void noModuleUsesAnotherModulesRepository() throws IOException {
        Set<String> found = repositoryUsesAcrossModules();

        assertTrue(found.isEmpty(), "Use the other module's public classes instead of its repository: " + found);
    }
}
