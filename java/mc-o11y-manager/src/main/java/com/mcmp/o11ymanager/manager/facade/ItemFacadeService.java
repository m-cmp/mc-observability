package com.mcmp.o11ymanager.manager.facade;

import com.mcmp.o11ymanager.manager.dto.item.MonitoringItemDTO;
import com.mcmp.o11ymanager.manager.dto.item.MonitoringItemRequestDTO;
import com.mcmp.o11ymanager.manager.dto.item.MonitoringItemUpdateDTO;
import com.mcmp.o11ymanager.manager.dto.plugin.PluginDefDTO;
import com.mcmp.o11ymanager.manager.dto.tumblebug.TumblebugInfra;
import com.mcmp.o11ymanager.manager.enums.ResponseCode;
import com.mcmp.o11ymanager.manager.exception.config.TelegrafConfigException;
import com.mcmp.o11ymanager.manager.security.TelegrafPluginConfigValidator;
import com.mcmp.o11ymanager.manager.service.interfaces.AgentPluginDefService;
import com.mcmp.o11ymanager.manager.service.interfaces.InfluxDbService;
import com.mcmp.o11ymanager.manager.service.interfaces.TumblebugService;
import com.mcmp.o11ymanager.manager.service.interfaces.VMService;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class ItemFacadeService {

    private final TelegrafFacadeService telegrafFacadeService;

    @Value("${deploy.site-code}")
    private String deploySiteCode;

    private final TumblebugService tumblebugService;
    private final AgentPluginDefService agentPluginDefService;
    private final InfluxDbService influxDbService;
    private final VMService vmService;
    private final TelegrafPluginConfigValidator telegrafPluginConfigValidator;

    private static final Pattern INPUT_PATTERN = Pattern.compile("\\[\\[inputs\\.(\\w+)]]");

    private String getTelegrafConfigPath() {
        return "/cmp-agent/sites/" + deploySiteCode + "/telegraf/etc/telegraf.conf";
    }

    public void addTelegrafPlugin(
            String nsId, String infraId, String nodeId, MonitoringItemRequestDTO dto) {

        telegrafPluginConfigValidator.validateRawConfig(dto.getPluginConfig());

        // Find and validate plugin definition before contacting target VM
        PluginDefDTO pluginDef =
                agentPluginDefService.getAllPluginDefinitions().stream()
                        .filter(def -> def.getSeq().equals(dto.getPluginSeq()))
                        .findFirst()
                        .orElseThrow(
                                () ->
                                        new TelegrafConfigException(
                                                ResponseCode.NOT_FOUND,
                                                "Plugin definition not found"));

        String decodedConfig =
                telegrafPluginConfigValidator.validateAndDecode(
                        pluginDef.getPluginId(), dto.getPluginConfig());

        ReentrantLock hostLock = vmService.getHostLock(nsId, infraId, nodeId);

        try {
            hostLock.lock();

            TumblebugInfra.Node node = tumblebugService.getNode(nsId, infraId, nodeId);
            if (node == null) {
                String errorMsg =
                        String.format("VM not found for vm: %s/%s/%s", nsId, infraId, nodeId);
                log.error(errorMsg);
                throw new TelegrafConfigException(ResponseCode.NOT_FOUND, errorMsg);
            }

            if (!tumblebugService.isConnectedVM(nsId, infraId, nodeId)) {
                String errorMsg =
                        String.format("VM not connected for vm: %s/%s/%s", nsId, infraId, nodeId);
                log.error(errorMsg);
                throw new TelegrafConfigException(ResponseCode.VM_CONNECTION_FAILED, errorMsg);
            }

            // read config
            String configContent =
                    tumblebugService.executeCommand(
                            nsId, infraId, nodeId, "sudo cat " + getTelegrafConfigPath());

            if (configContent == null || configContent.isEmpty()) {
                String errorMsg =
                        String.format(
                                "Monitoring agent is not properly installed on this node:"
                                        + " telegraf config '%s' is missing. Please (re)install the"
                                        + " monitoring agent before changing metrics. [vm: %s/%s/%s]",
                                getTelegrafConfigPath(), nsId, infraId, nodeId);
                log.error(errorMsg);
                throw new TelegrafConfigException(ResponseCode.TELEGRAF_CONFIG_NOT_FOUND, errorMsg);
            }

            // add plugin
            String newPluginSection = pluginDef.getPluginId() + "\n" + decodedConfig + "\n\n";

            // add config section
            String updatedConfig = configContent + "\n" + newPluginSection;

            // update File
            String updateCommand =
                    String.format(
                            "echo '%s' | sudo tee %s > /dev/null",
                            updatedConfig.replace("'", "'\"'\"'"), getTelegrafConfigPath());
            tumblebugService.executeCommand(nsId, infraId, nodeId, updateCommand);

            telegrafFacadeService.restart(nsId, infraId, nodeId);

        } catch (TelegrafConfigException e) {
            throw e;
        } catch (Exception e) {
            String errorMsg =
                    String.format(
                            "Failed to add telegraf plugin for vm: %s/%s/%s",
                            nsId, infraId, nodeId);
            log.error(errorMsg, e);
            throw new TelegrafConfigException(
                    ResponseCode.INTERNAL_SERVER_ERROR, errorMsg + ": " + e.getMessage());
        } finally {
            hostLock.unlock();
        }
    }

    public void updateTelegrafPlugin(
            String nsId, String infraId, String nodeId, MonitoringItemUpdateDTO dto) {

        telegrafPluginConfigValidator.validateRawConfig(dto.getPluginConfig());

        ReentrantLock hostLock = vmService.getHostLock(nsId, infraId, nodeId);

        try {
            hostLock.lock();

            TumblebugInfra.Node node = tumblebugService.getNode(nsId, infraId, nodeId);
            if (node == null) {
                String errorMsg =
                        String.format("VM not found for vm: %s/%s/%s", nsId, infraId, nodeId);
                log.error(errorMsg);
                throw new TelegrafConfigException(ResponseCode.NOT_FOUND, errorMsg);
            }

            if (!tumblebugService.isConnectedVM(nsId, infraId, nodeId)) {
                String errorMsg =
                        String.format("VM not connected for vm: %s/%s/%s", nsId, infraId, nodeId);
                log.warn(errorMsg);
                throw new TelegrafConfigException(ResponseCode.VM_CONNECTION_FAILED, errorMsg);
            }

            // read config and parsing
            String configContent =
                    tumblebugService.executeCommand(
                            nsId, infraId, nodeId, "sudo cat " + getTelegrafConfigPath());

            if (configContent == null || configContent.isEmpty()) {
                String errorMsg =
                        String.format(
                                "Monitoring agent is not properly installed on this node:"
                                        + " telegraf config '%s' is missing. Please (re)install the"
                                        + " monitoring agent before changing metrics. [vm: %s/%s/%s]",
                                getTelegrafConfigPath(), nsId, infraId, nodeId);
                log.warn(errorMsg);
                throw new TelegrafConfigException(ResponseCode.TELEGRAF_CONFIG_NOT_FOUND, errorMsg);
            }

            // update plugin
            List<MonitoringItemDTO> currentItems = getTelegrafItems(nsId, infraId, nodeId);
            MonitoringItemDTO vmItem =
                    currentItems.stream()
                            .filter(item -> item.getSeq().equals(dto.getSeq()))
                            .findFirst()
                            .orElseThrow(
                                    () ->
                                            new TelegrafConfigException(
                                                    ResponseCode.NOT_FOUND,
                                                    "Plugin not found in current config"));

            // update plugin section
            String pluginId = toPluginId(vmItem.getName(), vmItem.getPluginType());
            String decodedNewConfig =
                    telegrafPluginConfigValidator.validateAndDecode(
                            pluginId, dto.getPluginConfig());
            String updatedConfig =
                    replacePluginInConfig(configContent, vmItem.getName(), decodedNewConfig);

            // update file
            String updateCommand =
                    String.format(
                            "echo '%s' | sudo tee %s > /dev/null",
                            updatedConfig.replace("'", "'\"'\"'"), getTelegrafConfigPath());
            tumblebugService.executeCommand(nsId, infraId, nodeId, updateCommand);

            telegrafFacadeService.restart(nsId, infraId, nodeId);
        } catch (TelegrafConfigException e) {
            throw e;
        } catch (Exception e) {
            String errorMsg =
                    String.format(
                            "Failed to update telegraf plugin for vm: %s/%s/%s",
                            nsId, infraId, nodeId);
            log.error(errorMsg, e);
            throw new TelegrafConfigException(
                    ResponseCode.INTERNAL_SERVER_ERROR, errorMsg + ": " + e.getMessage());
        } finally {
            hostLock.unlock();
        }
    }

    public void deleteTelegrafPlugin(String nsId, String infraId, String nodeId, Long itemSeq) {

        ReentrantLock hostLock = vmService.getHostLock(nsId, infraId, nodeId);

        try {
            hostLock.lock();

            TumblebugInfra.Node node = tumblebugService.getNode(nsId, infraId, nodeId);
            if (node == null) {
                String errorMsg =
                        String.format("VM not found for vm: %s/%s/%s", nsId, infraId, nodeId);
                log.error(errorMsg);
                throw new TelegrafConfigException(ResponseCode.NOT_FOUND, errorMsg);
            }

            if (!tumblebugService.isConnectedVM(nsId, infraId, nodeId)) {
                String errorMsg =
                        String.format("VM not connected for vm: %s/%s/%s", nsId, infraId, nodeId);
                log.warn(errorMsg);
                throw new TelegrafConfigException(ResponseCode.VM_CONNECTION_FAILED, errorMsg);
            }

            String configContent =
                    tumblebugService.executeCommand(
                            nsId, infraId, nodeId, "sudo cat " + getTelegrafConfigPath());

            if (configContent == null || configContent.isEmpty()) {
                String errorMsg =
                        String.format(
                                "Monitoring agent is not properly installed on this node:"
                                        + " telegraf config '%s' is missing. Please (re)install the"
                                        + " monitoring agent before changing metrics. [vm: %s/%s/%s]",
                                getTelegrafConfigPath(), nsId, infraId, nodeId);
                log.warn(errorMsg);
                throw new TelegrafConfigException(ResponseCode.TELEGRAF_CONFIG_NOT_FOUND, errorMsg);
            }

            List<MonitoringItemDTO> currentItems = getTelegrafItems(nsId, infraId, nodeId);
            MonitoringItemDTO vmItem =
                    currentItems.stream()
                            .filter(item -> item.getSeq().equals(itemSeq))
                            .findFirst()
                            .orElseThrow(
                                    () ->
                                            new TelegrafConfigException(
                                                    ResponseCode.NOT_FOUND,
                                                    "Plugin not found in current config"));

            String updatedConfig = removePluginFromConfig(configContent, vmItem.getName());

            String updateCommand =
                    String.format(
                            "echo '%s' | sudo tee %s > /dev/null",
                            updatedConfig.replace("'", "'\"'\"'"), getTelegrafConfigPath());
            tumblebugService.executeCommand(nsId, infraId, nodeId, updateCommand);

            telegrafFacadeService.restart(nsId, infraId, nodeId);
        } catch (TelegrafConfigException e) {
            throw e;
        } catch (Exception e) {
            String errorMsg =
                    String.format(
                            "Failed to delete telegraf plugin for vm: %s/%s/%s",
                            nsId, infraId, nodeId);
            log.error(errorMsg, e);
            throw new TelegrafConfigException(
                    ResponseCode.INTERNAL_SERVER_ERROR, errorMsg + ": " + e.getMessage());
        } finally {
            hostLock.unlock();
        }
    }

    private String toPluginId(String name, String type) {
        return "[[inputs." + name + "]]";
    }

    public List<MonitoringItemDTO> getTelegrafItems(String nsId, String infraId, String nodeId) {

        ReentrantLock hostLock = vmService.getHostLock(nsId, infraId, nodeId);

        try {
            hostLock.lock();

            if (!tumblebugService.isConnectedVM(nsId, infraId, nodeId)) {
                String errorMsg =
                        String.format("VM not connected for vm: %s/%s/%s", nsId, infraId, nodeId);
                log.warn(errorMsg);
                throw new TelegrafConfigException(ResponseCode.VM_CONNECTION_FAILED, errorMsg);
            }

            String configContent =
                    tumblebugService.executeCommand(
                            nsId, infraId, nodeId, "sudo cat " + getTelegrafConfigPath());

            if (configContent == null || configContent.isEmpty()) {
                String errorMsg =
                        String.format(
                                "Monitoring agent is not properly installed on this node:"
                                        + " telegraf config '%s' is missing. Please (re)install the"
                                        + " monitoring agent before changing metrics. [vm: %s/%s/%s]",
                                getTelegrafConfigPath(), nsId, infraId, nodeId);
                log.warn(errorMsg);
                throw new TelegrafConfigException(ResponseCode.TELEGRAF_CONFIG_NOT_FOUND, errorMsg);
            }

            List<TelegrafPlugin> activePlugins = parseTelegrafConfig(configContent);

            Map<String, PluginDefDTO> pluginDefMap =
                    agentPluginDefService.getAllPluginDefinitions().stream()
                            .collect(Collectors.toMap(PluginDefDTO::getPluginId, entity -> entity));

            List<MonitoringItemDTO> items = new ArrayList<>();
            int seq = 1;

            for (TelegrafPlugin plugin : activePlugins) {
                String key = toPluginId(plugin.getName(), plugin.getType());

                PluginDefDTO pluginDef = pluginDefMap.get(key);
                if (pluginDef == null) {
                    log.info("❗ pluginDef NOT FOUND for pluginId: " + key);
                }

                pluginDef = pluginDefMap.get(key);

                MonitoringItemDTO item =
                        MonitoringItemDTO.builder()
                                .seq((long) seq++)
                                .nsId(nsId)
                                .infraId(infraId)
                                .nodeId(nodeId)
                                .name(plugin.getName())
                                .state("ACTIVE")
                                .pluginSeq(pluginDef != null ? pluginDef.getSeq() : null)
                                .pluginName(plugin.getName())
                                .pluginType(plugin.getType())
                                .pluginConfig(plugin.getConfig())
                                .build();

                items.add(item);
            }

            return items;

        } catch (TelegrafConfigException e) {
            throw e; // Re-throw custom exceptions
        } catch (Exception e) {
            String errorMsg =
                    String.format(
                            "Failed to read telegraf config for vm: %s/%s/%s",
                            nsId, infraId, nodeId);
            log.error(errorMsg, e);
            throw new TelegrafConfigException(
                    ResponseCode.INTERNAL_SERVER_ERROR, errorMsg + ": " + e.getMessage());
        } finally {
            hostLock.unlock();
        }
    }

    private List<TelegrafPlugin> parseTelegrafConfig(String configContent) {
        List<TelegrafPlugin> plugins = new ArrayList<>();
        String[] lines = configContent.split("\n");

        TelegrafPlugin currentPlugin = null;
        StringBuilder configBuilder = new StringBuilder();

        for (String line : lines) {
            line = line.trim();

            Matcher inputMatcher = INPUT_PATTERN.matcher(line);

            if (inputMatcher.find()) {
                if (currentPlugin != null) {
                    String config = configBuilder.toString().trim();
                    String encodedConfig = Base64.getEncoder().encodeToString(config.getBytes());
                    currentPlugin.setConfig(encodedConfig);
                    plugins.add(currentPlugin);
                }
                currentPlugin = new TelegrafPlugin(inputMatcher.group(1), "INPUT");
                configBuilder = new StringBuilder();

            } else if (currentPlugin != null && !line.isEmpty()) {
                if (line.startsWith("[[")
                        && !line.startsWith("[[inputs." + currentPlugin.getName() + ".")) {
                    String config = configBuilder.toString().trim();
                    String encodedConfig = Base64.getEncoder().encodeToString(config.getBytes());
                    currentPlugin.setConfig(encodedConfig);
                    plugins.add(currentPlugin);
                    currentPlugin = null;
                    configBuilder = new StringBuilder();
                } else {
                    configBuilder.append(line).append("\n");
                }
            }
        }

        if (currentPlugin != null) {
            String config = configBuilder.toString().trim();
            String encodedConfig = Base64.getEncoder().encodeToString(config.getBytes());
            currentPlugin.setConfig(encodedConfig);
            plugins.add(currentPlugin);
        }

        return plugins;
    }

    private String replacePluginInConfig(
            String configContent, String pluginName, String newConfig) {
        String[] lines = configContent.split("\n");
        StringBuilder result = new StringBuilder();
        String expectedHeader = "[[inputs." + pluginName + "]]";
        String subtablePrefix = "[[inputs." + pluginName + ".";
        boolean inVMPlugin = false;

        for (String line : lines) {
            String trimmedLine = line.trim();

            if (trimmedLine.equals(expectedHeader)) {
                inVMPlugin = true;
                result.append(expectedHeader).append("\n");
                result.append(newConfig).append("\n");
            } else if (inVMPlugin
                    && trimmedLine.startsWith("[[")
                    && !trimmedLine.startsWith(subtablePrefix)) {
                inVMPlugin = false;
                result.append(line).append("\n");
            } else if (!inVMPlugin) {
                result.append(line).append("\n");
            }
        }

        return result.toString();
    }

    private String removePluginFromConfig(String configContent, String pluginName) {
        String[] lines = configContent.split("\n");
        StringBuilder result = new StringBuilder();
        String expectedHeader = "[[inputs." + pluginName + "]]";
        String subtablePrefix = "[[inputs." + pluginName + ".";
        boolean inVMPlugin = false;

        for (String line : lines) {
            String trimmedLine = line.trim();

            if (trimmedLine.equals(expectedHeader)) {
                inVMPlugin = true;
            } else if (inVMPlugin
                    && trimmedLine.startsWith("[[")
                    && !trimmedLine.startsWith(subtablePrefix)) {
                inVMPlugin = false;
                result.append(line).append("\n");
            } else if (!inVMPlugin) {
                result.append(line).append("\n");
            }
        }

        return result.toString();
    }

    @Getter
    @Setter
    private static class TelegrafPlugin {
        private String name;
        private String type;
        private String config;

        public TelegrafPlugin(String name, String type) {
            this.name = name;
            this.type = type;
        }
    }
}
