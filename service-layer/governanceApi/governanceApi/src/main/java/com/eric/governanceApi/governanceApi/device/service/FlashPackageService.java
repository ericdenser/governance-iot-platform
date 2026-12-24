package com.eric.governanceApi.governanceApi.device.service;

import com.eric.governanceApi.governanceApi.hardware.domain.HardwareFile;
import com.eric.governanceApi.governanceApi.hardware.domain.HardwareFamily;
import com.eric.governanceApi.governanceApi.hardware.domain.HardwareProfile;
import com.eric.governanceApi.governanceApi.hardware.service.HardwareProfiles;
import com.eric.governanceApi.governanceApi.firmware.storage.FirmwareStorageService;

import com.eric.governanceApi.governanceApi.audit.Auditable;
import com.eric.governanceApi.governanceApi.audit.domain.AuditAction;
import com.eric.governanceApi.governanceApi.shared.exception.ErrorCode;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareStatus;
import com.eric.governanceApi.governanceApi.shared.exception.ResourceNotFoundException;
import com.eric.governanceApi.governanceApi.firmware.domain.FirmwareVersion;
import com.eric.governanceApi.governanceApi.device.domain.ProvisioningToken;
import com.eric.governanceApi.governanceApi.device.dto.GenerateFlashPackageRequest;
import com.eric.governanceApi.governanceApi.device.dto.RegisterDeviceRequest;
import com.eric.governanceApi.governanceApi.firmware.service.FirmwareVersions;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@Service
@Slf4j
public class FlashPackageService {



    // Erased otadata (0xe000, 8 KB). Without it a board that already ran an OTA keeps
    // booting the old ota_1 app and ignores the provisioning firmware written to ota_0.
    private static final int OTADATA_SIZE = 0x2000;
    private static final String LITTLEFS_SCRIPT_RESOURCE = "/scripts/gen_prov_littlefs.py";

    @Value("${provisioning.nvs-python-path:python3}")
    private String nvsPythonPath;

    @Value("${provisioning.nvs-script-path:}")
    private String nvsScriptPath;

    @Value("${provisioning.nvs-partition-size:0x5000}")
    private String nvsPartitionSize;

    // Addresses a device uses to reach the platform: Linux config file and ESP32 NVS
    @Value("${provisioning.linux.mqtt-uri:}")
    private String linuxMqttUri;

    @Value("${provisioning.linux.keycloak-url:}")
    private String linuxKeycloakUrl;

    @Value("${provisioning.linux.keycloak-realm:}")
    private String linuxKeycloakRealm;

    @Value("${provisioning.linux.api-url:}")
    private String linuxApiUrl;

    private final DeviceProvisioningService provisioningService;
    private final FirmwareVersions firmwareVersions;
    private final FirmwareStorageService storageService;
    private final HardwareProfiles hardwareProfiles;


    public FlashPackageService(DeviceProvisioningService provisioningService,
                              FirmwareVersions firmwareVersions, FirmwareStorageService storageService,
                              HardwareProfiles hardwareProfiles) {
        this.provisioningService = provisioningService;
        this.firmwareVersions = firmwareVersions;
        this.storageService = storageService;
        this.hardwareProfiles = hardwareProfiles;
    }

    // deviceId goes back to the client so it can follow the activation
    public record GeneratedPackage(byte[] zip, String deviceId) {}

    @Auditable(action = AuditAction.FLASH_PACKAGE_GENERATED, targetType = "DEVICE")
    public GeneratedPackage generatePackage(GenerateFlashPackageRequest request) throws IOException {

        Path tempDir = Files.createTempDirectory("flash_pkg_");
        try {

            HardwareProfile hardware = hardwareProfiles.forNew(request.chip());
            String chip = hardware.getCode();
            if (hardware.getFamily() == HardwareFamily.ESP8266 && (request.wifiSsid() == null || request.wifiSsid().isBlank())) {
                throw new IllegalArgumentException("ESP8266 não tem captive portal: informe o WiFi.");
            }

            boolean hasBackup = request.wifiSsid2() != null && !request.wifiSsid2().isBlank();
            if (hasBackup && hardware.getFamily() != HardwareFamily.ESP_IDF) {
                throw new IllegalArgumentException(hardware.getLabel() + " não guarda uma rede Wi-Fi reserva.");
            }

            if (hardware.isLinux()) requireLinuxEndpoints();

            FirmwareVersion firmware = resolveProvisioningFirmware(chip);
            Path firmwarePath   = fetchFirmware(firmware, tempDir);
            String firmwareLabel = firmwarePath.getFileName().toString();

            ProvisioningToken token = provisioningService.registerDevice(
                    new RegisterDeviceRequest(request.deviceName(), request.groupId(), chip)
            );
            String deviceId = token.getDevice().getDeviceId();
            if (request.wifiSsid() != null && !request.wifiSsid().isBlank()) {
                provisioningService.rememberNetworks(deviceId, request.wifiSsid(), hasBackup ? request.wifiSsid2() : null);
            }

            log.info("Generating {} flash package for device '{}', token={}", chip, request.deviceName(), token.getToken());

            try {
                byte[] zip;
                if (hardware.isLinux()) {
                    zip = buildLinuxPackage(request, token.getToken(), deviceId, firmware, firmwarePath, tempDir);
                } else if (hardware.getFamily() == HardwareFamily.ESP8266) {
                    zip = buildEsp8266Package(request, token.getToken(), deviceId, firmware, firmwarePath, firmwareLabel, tempDir, hardware);
                } else {
                    zip = buildEsp32Package(request, token.getToken(), deviceId, firmware, firmwarePath, firmwareLabel, tempDir, hardware);
                }

                log.info("Package generated for '{}' — firmware='{}'", request.deviceName(), firmwareLabel);
                return new GeneratedPackage(zip, deviceId);
            } catch (IOException | RuntimeException e) {
                provisioningService.discardPendingDevice(deviceId);
                throw e;
            }

        } finally {
            deleteDirectory(tempDir);
        }
    }

    // -------------------------------------------------------------------------

    private byte[] buildEsp32Package(GenerateFlashPackageRequest request, String token, String deviceId,
                                     FirmwareVersion firmware, Path firmwarePath, String firmwareLabel,
                                     Path tempDir, HardwareProfile hardware) throws IOException {
        requireFlashLayout(hardware);
        Path bootloaderPath = fetchHardwareFile(hardware, HardwareFile.BOOTLOADER, tempDir);
        Path partTablePath  = fetchHardwareFile(hardware, HardwareFile.PARTITION_TABLE, tempDir);
        Path csvPath    = tempDir.resolve("nvs_data.csv");
        Path nvsBinPath = tempDir.resolve("nvs_device.bin");

        writeCsv(csvPath, request, token, deviceId, firmware.getVersion());
        generateNvsBin(csvPath, nvsBinPath, hardware.getNvsSize() != null ? hex(hardware.getNvsSize()) : nvsPartitionSize);

        Path otadataPath = tempDir.resolve("ota_data_initial.bin");
        byte[] erased = new byte[OTADATA_SIZE];
        java.util.Arrays.fill(erased, (byte) 0xFF);
        Files.write(otadataPath, erased);

        return buildZip(List.of(
                new ZipItem(bootloaderPath, "bootloader.bin"),
                new ZipItem(partTablePath,  "partition-table.bin"),
                new ZipItem(otadataPath,    "ota_data_initial.bin"),
                new ZipItem(firmwarePath,   firmwareLabel),
                new ZipItem(nvsBinPath,     "nvs_device.bin")),
            espIdfReadme(request.deviceName(), token, firmwareLabel, hardware));
    }

    // ESP8266 nao tem NVS: os dados de provisioning vao num /prov.txt dentro de uma imagem LittleFS
    private byte[] buildEsp8266Package(GenerateFlashPackageRequest request, String token, String deviceId,
                                       FirmwareVersion firmware, Path firmwarePath, String firmwareLabel,
                                       Path tempDir, HardwareProfile hardware) throws IOException {
        if (hardware.getFsOffset() == null) {
            throw new IllegalArgumentException("Hardware " + hardware.getCode() + " sem o endereço do LittleFS.");
        }
        Path scriptPath = tempDir.resolve("gen_prov_littlefs.py");
        try (InputStream in = getClass().getResourceAsStream(LITTLEFS_SCRIPT_RESOURCE)) {
            if (in == null) throw new IOException("Recurso " + LITTLEFS_SCRIPT_RESOURCE + " não encontrado");
            Files.copy(in, scriptPath);
        }

        Path fsPath = tempDir.resolve("littlefs.bin");
        runPython(List.of(
                nvsPythonPath, scriptPath.toString(),
                "--ssid", request.wifiSsid(),
                "--password", request.wifiPass() != null ? request.wifiPass() : "",
                "--token", token,
                "--device-id", deviceId,
                "--fw-version", firmware.getVersion(),
                "--fw-sha", firmware.getSha256(),
                "-o", fsPath.toString()),
            "gen_prov_littlefs");

        return buildZip(List.of(
                new ZipItem(firmwarePath, firmwareLabel),
                new ZipItem(fsPath,       "littlefs.bin")),
            esp8266Readme(request.deviceName(), token, firmwareLabel, hex(hardware.getFsOffset())));
    }

    private void requireLinuxEndpoints() {
        if (linuxMqttUri.isBlank() || linuxKeycloakUrl.isBlank() || linuxKeycloakRealm.isBlank() || linuxApiUrl.isBlank()) {
            throw new IllegalArgumentException(
                "Endereços para dispositivos Linux não configurados no servidor "
                + "(DEVICE_MQTT_URI, DEVICE_KEYCLOAK_URL, DEVICE_KEYCLOAK_REALM, DEVICE_API_URL).");
        }
    }

    // Linux has no flash: the package is the agent binary plus an installer that registers the service
    private byte[] buildLinuxPackage(GenerateFlashPackageRequest request, String token, String deviceId,
                                     FirmwareVersion firmware, Path firmwarePath, Path tempDir) throws IOException {
        Path configPath  = tempDir.resolve("config");
        Path installPath = tempDir.resolve("install.sh");
        Path unitPath    = tempDir.resolve("governance.service");
        Path uninstallPath = tempDir.resolve("uninstall.sh");

        Files.writeString(configPath, """
                # Governance IoT - device configuration
                mqtt_broker_uri = %s
                keycloak_url    = %s
                keycloak_realm  = %s
                api_url         = %s

                # How the application delivered by the platform is started ({app} = the file)
                # app_cmd = python3 -u {app}
                """.formatted(linuxMqttUri, linuxKeycloakUrl, linuxKeycloakRealm, linuxApiUrl));

        Files.writeString(unitPath, """
                [Unit]
                Description=Governance IoT device agent
                After=network-online.target
                Wants=network-online.target

                [Service]
                User=governance
                Environment=GOV_HOME=/var/lib/governance
                ExecStart=/usr/local/bin/gov-linux
                Restart=always
                RestartSec=5
                NoNewPrivileges=true
                ProtectSystem=full
                ProtectHome=true
                PrivateTmp=true

                [Install]
                WantedBy=multi-user.target
                """);

        Files.writeString(installPath, """
                #!/bin/sh
                # Governance IoT - installs this device. Usage: sh install.sh
                set -e

                # Asks for the password itself instead of failing without sudo
                if [ "$(id -u)" != "0" ]; then
                    exec sudo sh "$0" "$@"
                fi

                HERE=$(cd "$(dirname "$0")" && pwd)
                GOV_HOME=/var/lib/governance

                # The agent must match this machine: read the architecture from the binary itself
                case "$(od -An -tu2 -j18 -N2 "$HERE/gov-linux" | tr -d ' ')" in
                    183) BIN_ARCH=aarch64 ;;
                    62)  BIN_ARCH=x86_64 ;;
                    *)   BIN_ARCH=desconhecida ;;
                esac
                if [ "$BIN_ARCH" != "$(uname -m)" ]; then
                    echo "ERRO: o agente deste pacote e para $BIN_ARCH e esta maquina e $(uname -m)."
                    exit 1
                fi
                if ! command -v apt-get >/dev/null 2>&1 || ! command -v systemctl >/dev/null 2>&1; then
                    echo "ERRO: instalador feito para Debian / Raspberry Pi OS (apt e systemd)."
                    exit 1
                fi

                echo "[1/4] Instalando dependencias..."
                apt-get update -qq
                apt-get install -y -qq libmosquitto1 libcjson1 python3 >/dev/null
                apt-get install -y -qq libcurl4 >/dev/null 2>&1 || apt-get install -y -qq libcurl4t64 >/dev/null

                echo "[2/4] Preparando usuario e pasta..."
                id governance >/dev/null 2>&1 || useradd --system --home-dir "$GOV_HOME" --shell /usr/sbin/nologin governance
                for g in gpio i2c spi dialout; do
                    if getent group "$g" >/dev/null; then usermod -aG "$g" governance; fi
                done
                systemctl stop governance 2>/dev/null || true
                if [ -d "$GOV_HOME" ]; then
                    echo "      Substituindo uma instalacao anterior (o device antigo deixa de existir nesta maquina)."
                fi
                # a new package is a new device: state of an earlier install would keep the old identity
                rm -rf "$GOV_HOME"
                install -d -o governance -g governance -m 750 "$GOV_HOME"
                install -m 755 "$HERE/gov-linux" /usr/local/bin/gov-linux
                install -m 755 "$HERE/uninstall.sh" /usr/local/sbin/governance-uninstall
                install -o governance -g governance -m 640 "$HERE/config" "$GOV_HOME/config"

                echo "[3/4] Gravando a identidade do device..."
                as_gov() { runuser -u governance -- env GOV_HOME="$GOV_HOME" /usr/local/bin/gov-linux set "$@" >/dev/null; }
                as_gov crypto_store device_id  "%s"
                as_gov crypto_store prov_token "%s"
                as_gov main_store   fw_version "%s"

                echo "[4/4] Iniciando o servico..."
                START=$(date '+%%Y-%%m-%%d %%H:%%M:%%S')
                install -m 644 "$HERE/governance.service" /etc/systemd/system/governance.service
                systemctl daemon-reload
                systemctl enable --now governance >/dev/null 2>&1

                echo "      Aguardando o registro na plataforma (ate 60 s)..."
                i=0
                while [ $i -lt 60 ]; do
                    LOG=$(journalctl -u governance --since "$START" --no-pager -o cat 2>/dev/null || true)
                    if echo "$LOG" | grep -q "activation: device registered"; then
                        echo ""
                        echo "OK: device registrado e servico rodando."
                        echo "Logs:        journalctl -u governance -f"
                        echo "Desinstalar: sudo governance-uninstall"
                        exit 0
                    fi
                    if echo "$LOG" | grep -q -E "activation refused|unexpected answer|api_url missing"; then
                        echo ""
                        echo "ERRO: a plataforma recusou o registro:"
                        echo "$LOG" | grep "activation" | tail -3
                        echo "Gere um pacote novo (o token e de uso unico) e rode o instalador de novo."
                        # a refused token never works: stop retrying it against the platform
                        systemctl disable --now governance >/dev/null 2>&1 || true
                        exit 1
                    fi
                    sleep 2
                    i=$((i + 2))
                done
                echo ""
                echo "AVISO: o servico esta rodando, mas o registro ainda nao foi confirmado. Ultimas linhas:"
                journalctl -u governance --since "$START" --no-pager -o cat 2>/dev/null | tail -5
                echo "Acompanhe com: journalctl -u governance -f"
                """.formatted(deviceId, token, firmware.getVersion()));

        Files.writeString(uninstallPath, """
                #!/bin/sh
                # Governance IoT - removes the agent from this machine. Usage: sh uninstall.sh (or sudo governance-uninstall)
                set -e

                if [ "$(id -u)" != "0" ]; then
                    exec sudo sh "$0" "$@"
                fi

                echo "Parando e removendo o servico..."
                systemctl disable --now governance >/dev/null 2>&1 || true
                rm -f /etc/systemd/system/governance.service
                systemctl daemon-reload

                echo "Removendo o agente, a configuracao e a identidade do device..."
                rm -rf /var/lib/governance
                rm -f /usr/local/bin/gov-linux /usr/local/sbin/governance-uninstall
                if id governance >/dev/null 2>&1; then userdel governance; fi

                echo ""
                echo "OK: agente removido desta maquina."
                echo "O device continua cadastrado na plataforma: revogue ou exclua pela interface."
                """);

        return buildZip(List.of(
                new ZipItem(firmwarePath,  "gov-linux"),
                new ZipItem(configPath,    "config"),
                new ZipItem(unitPath,      "governance.service"),
                new ZipItem(installPath,   "install.sh"),
                new ZipItem(uninstallPath, "uninstall.sh")),
            buildLinuxReadme(request.deviceName()));
    }

    private String buildLinuxReadme(String deviceName) {
        return """
                Pacote de instalacao (Linux) — %s
                ==================================
                Requisitos: Debian / Raspberry Pi OS 64 bits, internet e um usuario com sudo.

                Instalar (dentro desta pasta):

                  sh install.sh

                O instalador pede a senha do sudo, confere se o agente e da arquitetura
                desta maquina, instala as dependencias, cria o servico "governance" e
                espera o device se registrar na plataforma, dizendo se deu certo.
                O servico sobe sozinho a cada boot.

                Logs:        journalctl -u governance -f
                Desinstalar: sudo governance-uninstall   (ou: sh uninstall.sh nesta pasta)

                Rodar o instalador de novo registra um device NOVO: o token e de uso unico,
                entao gere outro pacote na plataforma antes.
                """.formatted(deviceName);
    }

    private FirmwareVersion resolveProvisioningFirmware(String chip) {
        return firmwareVersions.latestProvisioning(chip)
                .orElseThrow(() -> new ResourceNotFoundException(ErrorCode.FIRMWARE_NOT_FOUND,
                    "No provisioning firmware registered for " + chip + ". Upload a firmware with isProvisioning=true."));
    }

    private Path fetchFirmware(FirmwareVersion fw, Path tempDir) throws IOException {
       
        if (fw.getStatus() == FirmwareStatus.DEPRECATED) {
            throw new IllegalArgumentException(
                    "Firmware v" + fw.getVersion() + " is DEPRECATED and cant be used.");
        }

        return fetchFromStorage(fw.getFilename(), tempDir, fw.getFilename());
    }

    // Files uploaded for the profile; the ESP32-S3 keeps working with the ones from before profiles existed
    private Path fetchHardwareFile(HardwareProfile hardware, HardwareFile file, Path tempDir) throws IOException {
        String key = file.keyFor(hardware.getCode());
        if (!storageService.exists(key)) {
            if (!HardwareProfiles.DEFAULT_CODE.equals(hardware.getCode()) || !storageService.exists(file.legacyKey())) {
                throw new IllegalArgumentException("Hardware " + hardware.getLabel() + " sem " + file.fileName()
                    + ". Envie o arquivo na tela de Hardware.");
            }
            key = file.legacyKey();
        }
        return fetchFromStorage(key, tempDir, file.fileName());
    }

    private Path fetchFromStorage(String key, Path tempDir, String localName) throws IOException {
        Path dest = tempDir.resolve(localName);
        try (InputStream in = storageService.open(key)) {
            Files.copy(in, dest);
        }
        return dest;
    }


    private void writeCsv(Path csvPath, GenerateFlashPackageRequest request, String token, String deviceId, String firmwareVersion) throws IOException {
        Files.writeString(csvPath, nvsCsv(request.wifiSsid(), request.wifiPass(), request.wifiSsid2(), request.wifiPass2(), token, deviceId, firmwareVersion,
            platformLines(linuxMqttUri, linuxKeycloakUrl, linuxKeycloakRealm, linuxApiUrl)));
    }

    static String nvsCsv(String wifiSsid, String wifiPass, String backupSsid, String backupPass,
                         String token, String deviceId, String firmwareVersion, String platformLines) {
        return """
                key,type,encoding,value
                crypto_store,namespace,,
                wifi_ssid,data,string,%s
                wifi_pass,data,string,%s
                %sprov_token,data,string,%s
                device_id,data,string,%s
                %smain_store,namespace,,
                fw_version,data,string,%s
                """.formatted(csvField(wifiSsid), csvField(wifiPass), backupLines(backupSsid, backupPass),
                              token, deviceId, platformLines, firmwareVersion);
    }

    // Platform address of the device. Not all of it configured: none goes, and the one compiled in the firmware is used
    static String platformLines(String mqttUri, String keycloakUrl, String realm, String apiUrl) {
        if (mqttUri.isBlank() || keycloakUrl.isBlank() || realm.isBlank() || apiUrl.isBlank()) return "";
        return "plat_mqtt,data,string," + csvField(withoutSlash(mqttUri)) + "\n"
             + "plat_kc,data,string," + csvField(withoutSlash(keycloakUrl)) + "\n"
             + "plat_realm,data,string," + csvField(realm.strip()) + "\n"
             + "plat_api,data,string," + csvField(withoutSlash(apiUrl)) + "\n";
    }

    private static String withoutSlash(String url) {
        return url.strip().replaceAll("/+$", "");
    }

    // Backup network lines, only when one was given
    private static String backupLines(String backupSsid, String backupPass) {
        if (backupSsid == null || backupSsid.isBlank()) return "";
        return "wifi2_ssid,data,string," + csvField(backupSsid) + "\n"
             + "wifi2_pass,data,string," + csvField(backupPass) + "\n";
    }

    // Quoted CSV field (nvs_partition_gen reads it with Python's csv): commas and quotes stay inside the value
    private static String csvField(String value) {
        return "\"" + (value == null ? "" : value).replace("\"", "\"\"") + "\"";
    }

    private void generateNvsBin(Path csvPath, Path outPath, String partitionSize) throws IOException {
        List<String> cmd = buildNvsCommand(csvPath, outPath, partitionSize);
        log.info("Executing: {}", cmd);
        runPython(cmd, "nvs_partition_gen");
    }

    private void runPython(List<String> cmd, String tool) throws IOException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes());

        int exitCode;
        try {
            exitCode = process.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(tool + " interrupted");
        }

        if (exitCode != 0) {
            throw new IOException(tool + " failed (exit " + exitCode + "): " + output);
        }
    }

    private List<String> buildNvsCommand(Path csvPath, Path outPath, String partitionSize) {
        List<String> cmd = new ArrayList<>();
        cmd.add(nvsPythonPath);
        if (!nvsScriptPath.isBlank()) {
            // Modo script: python3 /path/nvs_partition_gen.py generate ...
            cmd.add(nvsScriptPath);
        } else {
            // Modo módulo: python3 -m esp_idf_nvs_partition_gen generate ...
            // (requer: pip install esp-idf-nvs-partition-gen no venv)
            cmd.add("-m");
            cmd.add("esp_idf_nvs_partition_gen");
        }
        cmd.add("generate");
        cmd.add(csvPath.toString());
        cmd.add(outPath.toString());
        cmd.add(partitionSize);
        return cmd;
    }

    private record ZipItem(Path path, String entryName) {}

    private byte[] buildZip(List<ZipItem> files, String readme) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(baos)) {
            for (ZipItem f : files) {
                addFileToZip(zip, f.path(), f.entryName());
            }
            zip.putNextEntry(new ZipEntry("README.txt"));
            zip.write(readme.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return baos.toByteArray();
    }

    private void addFileToZip(ZipOutputStream zip, Path file, String entryName) throws IOException {
        zip.putNextEntry(new ZipEntry(entryName));
        Files.copy(file, zip);
        zip.closeEntry();
    }

    static String hex(int value) {
        return String.format("0x%x", value);
    }

    // An ESP-IDF install package cannot be built without every flash address of the hardware
    private static void requireFlashLayout(HardwareProfile hw) {
        if (hw.getBootloaderOffset() == null || hw.getPartitionTableOffset() == null || hw.getNvsOffset() == null
                || hw.getOtadataOffset() == null || hw.getAppOffset() == null) {
            throw new IllegalArgumentException("Hardware " + hw.getCode() + " sem os endereços de gravação completos.");
        }
    }

    static String espIdfReadme(String deviceName, String token, String firmwareLabel, HardwareProfile hw) {
        String boot = hex(hw.getBootloaderOffset());
        String table = hex(hw.getPartitionTableOffset());
        String nvs = hex(hw.getNvsOffset());
        String otadata = hex(hw.getOtadataOffset());
        String app = hex(hw.getAppOffset());
        return """
                Flash Package (%s) — %s
                ==========================================
                Token: %s
                Firmware: %s

                Dependencia: pip install esptool

                Comando de flash completo (substituir <PORT> pela porta serial):

                  python3 -m esptool --port <PORT> --baud 460800 write_flash \\
                    %-8s bootloader.bin \\
                    %-8s partition-table.bin \\
                    %-8s nvs_device.bin \\
                    %-8s ota_data_initial.bin \\
                    %-8s %s

                Enderecos de flash:
                  Bootloader       -> %s
                  Partition table  -> %s
                  NVS              -> %s
                  OTA data         -> %s  (zerado: garante boot no firmware gravado)
                  Firmware         -> %s

                ATENCAO: nao use erase_flash antes deste comando.
                O write_flash apaga automaticamente apenas os setores necessarios.

                Apos o flash, o device ira:
                  1. Conectar ao WiFi (o do pacote, ou o configurado no portal)
                  2. Registrar-se na plataforma usando o token acima
                  3. Obter as credenciais e conectar no broker
                  4. Aguardar o comando OTA com o firmware definitivo
                """.formatted(hw.getLabel(), deviceName, token, firmwareLabel,
                    boot, table, nvs, otadata, app, firmwareLabel,
                    boot, table, nvs, otadata, app);
    }

    static String esp8266Readme(String deviceName, String token, String firmwareLabel, String fsOffset) {
        return """
                Flash Package (ESP8266) — %s
                ==========================================
                Token: %s
                Firmware: %s

                Dependencia: pip install esptool

                Comando de flash completo (substituir <PORT> pela porta serial):

                  python3 -m esptool --chip esp8266 --port <PORT> --baud 460800 write_flash \\
                    0x0      %s \\
                    %s littlefs.bin

                Enderecos de flash:
                  Firmware (inclui bootloader) -> 0x0
                  LittleFS (/prov.txt)         -> %s

                O firmware precisa ter sido compilado com Flash Size 4MB (FS:2MB OTA:~1019KB).

                Apos o flash, o device ira:
                  1. Ler WiFi, token e device_id do /prov.txt
                  2. Registrar-se no govApi usando o token acima
                  3. Apagar o /prov.txt e seguir operando no mesmo firmware
                """.formatted(deviceName, token, firmwareLabel, firmwareLabel, fsOffset, fsOffset);
    }

    private void deleteDirectory(Path dir) {
        try {
            Files.walk(dir)
                    .sorted(Comparator.reverseOrder())
                    .forEach(p -> {
                        try { Files.delete(p); } catch (IOException ignored) {}
                    });
        } catch (IOException ignored) {}
    }
}
