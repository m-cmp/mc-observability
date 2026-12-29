package com.mcmp.o11ymanager.manager.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcmp.o11ymanager.manager.enums.ResponseCode;
import com.mcmp.o11ymanager.manager.exception.config.TelegrafConfigException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TelegrafPluginConfigValidatorTest {

    private final TelegrafPluginConfigValidator validator = new TelegrafPluginConfigValidator();

    private static String b64(String raw) {
        return Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("All built-in telegraf_inputs_* template configs pass validation")
    void allBuiltInTemplatesPass() throws Exception {
        List<String> plugins =
                List.of(
                        "cpu",
                        "disk",
                        "diskio",
                        "mem",
                        "net",
                        "processes",
                        "procstat",
                        "swap",
                        "system",
                        "nvidia_smi",
                        "nvidia_gpm");

        for (String plugin : plugins) {
            String resourceName = "telegraf_inputs_" + plugin;
            try (InputStream is = getClass().getClassLoader().getResourceAsStream(resourceName)) {
                assertTrue(is != null, "Missing resource: " + resourceName);
                String full = new String(is.readAllBytes(), StandardCharsets.UTF_8);
                // Strip the leading [[inputs.<plugin>]] header, matching what ItemFacadeService
                // stores.
                String body = full.replaceFirst("^\\[\\[inputs\\." + plugin + "]]\\r?\\n?", "");
                String decoded =
                        validator.validateAndDecode("[[inputs." + plugin + "]]", b64(body));
                assertEquals(body.replace("\r\n", "\n"), decoded);
            }
        }
    }

    @Test
    @DisplayName("Empty or blank pluginConfig is allowed")
    void emptyConfigAllowed() {
        assertEquals("", validator.validateAndDecode("[[inputs.cpu]]", ""));
        assertEquals("", validator.validateAndDecode("[[inputs.swap]]", null));
        assertEquals("", validator.validateAndDecode("[[inputs.mem]]", "   "));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "[[inputs.exec]]\ncommands = [\"id\"]",
                "percpu = true\n[[inputs.exec]]\ncommands = [\"/bin/sh -c 'id > /tmp/pwn'\"]",
                "[[inputs.execd]]\ncommand = [\"/bin/sh\", \"-c\", \"id\"]",
                "[[processors.starlark]]\nsource = 'def apply(m): return m'",
                "[[outputs.file]]\nfiles = [\"/etc/cron.d/pwn\"]",
                "[agent]\ninterval = \"1s\"",
                "[inputs.disk.tagdrop]\ndevice = [\"loop*\"]",
                "inputs.exec.commands = [\"id\"]",
                "fieldexclude = [\"\"\"\n[[inputs.exec]]\n\"\"\"]",
                "command = \"/bin/sh\"",
                "commands = [\"/bin/sh\"]",
                "use_sudo = true",
                "percpu = true\u0000"
            })
    @DisplayName("Malicious TOML payloads targeting [[inputs.cpu]] are rejected with BAD_REQUEST")
    void maliciousPayloadsRejected(String payload) {
        TelegrafConfigException ex =
                assertThrows(
                        TelegrafConfigException.class,
                        () -> validator.validateAndDecode("[[inputs.cpu]]", b64(payload)));
        assertEquals(ResponseCode.BAD_REQUEST, ex.getResponseCode());
    }

    @Test
    @DisplayName(
            "bin_path in nvidia_smi is explicitly blocked to prevent arbitrary binary execution")
    void nvidiaSmiBinPathBlocked() {
        String payload = "namedrop = [\"nvidia_smi_process\"]\nbin_path = \"/bin/sh\"";
        TelegrafConfigException ex =
                assertThrows(
                        TelegrafConfigException.class,
                        () -> validator.validateAndDecode("[[inputs.nvidia_smi]]", b64(payload)));
        assertEquals(ResponseCode.BAD_REQUEST, ex.getResponseCode());
    }

    @Test
    @DisplayName("Disallowed plugin IDs such as [[inputs.exec]] are rejected")
    void disallowedPluginIdRejected() {
        TelegrafConfigException ex =
                assertThrows(
                        TelegrafConfigException.class,
                        () -> validator.validateAndDecode("[[inputs.exec]]", ""));
        assertEquals(ResponseCode.BAD_REQUEST, ex.getResponseCode());
    }

    @Test
    @DisplayName("Invalid Base64 is rejected with BAD_REQUEST")
    void invalidBase64Rejected() {
        TelegrafConfigException ex =
                assertThrows(
                        TelegrafConfigException.class,
                        () -> validator.validateAndDecode("[[inputs.cpu]]", "not!!valid!!base64"));
        assertEquals(ResponseCode.BAD_REQUEST, ex.getResponseCode());
    }
}
