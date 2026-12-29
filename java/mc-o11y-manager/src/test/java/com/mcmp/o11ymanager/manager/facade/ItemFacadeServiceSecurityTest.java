package com.mcmp.o11ymanager.manager.facade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verifyNoInteractions;

import com.mcmp.o11ymanager.manager.dto.item.MonitoringItemRequestDTO;
import com.mcmp.o11ymanager.manager.dto.item.MonitoringItemUpdateDTO;
import com.mcmp.o11ymanager.manager.dto.plugin.PluginDefDTO;
import com.mcmp.o11ymanager.manager.enums.ResponseCode;
import com.mcmp.o11ymanager.manager.exception.config.TelegrafConfigException;
import com.mcmp.o11ymanager.manager.security.TelegrafPluginConfigValidator;
import com.mcmp.o11ymanager.manager.service.interfaces.AgentPluginDefService;
import com.mcmp.o11ymanager.manager.service.interfaces.InfluxDbService;
import com.mcmp.o11ymanager.manager.service.interfaces.TumblebugService;
import com.mcmp.o11ymanager.manager.service.interfaces.VMService;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ItemFacadeServiceSecurityTest {

    @Mock private TelegrafFacadeService telegrafFacadeService;
    @Mock private TumblebugService tumblebugService;
    @Mock private AgentPluginDefService agentPluginDefService;
    @Mock private InfluxDbService influxDbService;
    @Mock private VMService vmService;

    private ItemFacadeService itemFacadeService;

    @BeforeEach
    void setUp() {
        itemFacadeService =
                new ItemFacadeService(
                        telegrafFacadeService,
                        tumblebugService,
                        agentPluginDefService,
                        influxDbService,
                        vmService,
                        new TelegrafPluginConfigValidator());
    }

    @Test
    @DisplayName("addTelegrafPlugin blocks [[inputs.exec]] injection before contacting VM")
    void addPluginBlocksExecInjection() {
        String exploit =
                Base64.getEncoder()
                        .encodeToString(
                                "percpu = true\n[[inputs.exec]]\ncommands = [\"id\"]"
                                        .getBytes(StandardCharsets.UTF_8));
        MonitoringItemRequestDTO dto = new MonitoringItemRequestDTO();
        dto.setPluginSeq(1L);
        dto.setPluginConfig(exploit);

        lenient()
                .when(agentPluginDefService.getAllPluginDefinitions())
                .thenReturn(
                        List.of(
                                PluginDefDTO.builder()
                                        .seq(1L)
                                        .name("cpu")
                                        .pluginId("[[inputs.cpu]]")
                                        .pluginType("INPUT")
                                        .build()));

        TelegrafConfigException ex =
                assertThrows(
                        TelegrafConfigException.class,
                        () -> itemFacadeService.addTelegrafPlugin("ns1", "infra1", "vm1", dto));

        assertEquals(ResponseCode.BAD_REQUEST, ex.getResponseCode());
        verifyNoInteractions(tumblebugService, telegrafFacadeService, vmService);
    }

    @Test
    @DisplayName("updateTelegrafPlugin blocks bin_path injection before contacting VM")
    void updatePluginBlocksBinPathInjection() {
        String exploit =
                Base64.getEncoder()
                        .encodeToString("bin_path = \"/bin/sh\"".getBytes(StandardCharsets.UTF_8));
        MonitoringItemUpdateDTO dto = new MonitoringItemUpdateDTO();
        dto.setSeq(1L);
        dto.setPluginConfig(exploit);

        TelegrafConfigException ex =
                assertThrows(
                        TelegrafConfigException.class,
                        () -> itemFacadeService.updateTelegrafPlugin("ns1", "infra1", "vm1", dto));

        assertEquals(ResponseCode.BAD_REQUEST, ex.getResponseCode());
        verifyNoInteractions(tumblebugService, telegrafFacadeService, vmService);
    }
}
