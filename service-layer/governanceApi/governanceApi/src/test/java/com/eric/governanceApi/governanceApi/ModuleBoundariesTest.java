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

    // Uses that predate the rule; the list may only shrink
    private static final Set<String> KNOWN = Set.of(
        "command/service/CommandsService.java -> group",
        "device/service/DeviceProvisioningService.java -> firmware",
        "device/service/DeviceProvisioningService.java -> group",
        "device/service/DeviceService.java -> command",
        "device/service/DeviceService.java -> error",
        "device/service/DeviceService.java -> event",
        "device/service/DeviceService.java -> group",
        "device/service/FlashPackageService.java -> firmware",
        "device/service/PendingDeviceCleanupScheduler.java -> group",
        "firmware/service/FirmwareService.java -> group",
        "firmware/service/FirmwareService.java -> sensor",
        "group/service/GroupService.java -> device",
        "live/service/HotStatePersistenceScheduler.java -> device",
        "live/service/LiveStateSubscriber.java -> device",
        "live/service/SseRegistry.java -> device"
    );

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
    void noNewModuleUsesAnotherModulesRepository() throws IOException {
        Set<String> unexpected = new TreeSet<>(repositoryUsesAcrossModules());
        unexpected.removeAll(KNOWN);

        assertTrue(unexpected.isEmpty(),
            "Use the other module's public classes instead of its repository: " + unexpected);
    }

    @Test
    void theKnownListIsTrimmedWhenAUseIsRemoved() throws IOException {
        Set<String> gone = new TreeSet<>(KNOWN);
        gone.removeAll(repositoryUsesAcrossModules());

        assertTrue(gone.isEmpty(), "Remove from KNOWN, these no longer exist: " + gone);
    }
}
