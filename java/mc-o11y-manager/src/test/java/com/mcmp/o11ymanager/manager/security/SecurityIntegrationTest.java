package com.mcmp.o11ymanager.manager.security;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("swaggergen")
class SecurityIntegrationTest {

    @Autowired private MockMvc mockMvc;

    @MockBean private ConnectionFactory connectionFactory;

    private static String basicAuth(String user, String pass) {
        return "Basic "
                + Base64.getEncoder()
                        .encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("Unauthenticated call to monitoring item API returns 401")
    void unauthenticatedItemPostReturns401() throws Exception {
        String exploit =
                Base64.getEncoder()
                        .encodeToString(
                                "[[inputs.exec]]\ncommands = [\"id\"]"
                                        .getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(
                        post("/api/o11y/monitoring/ns1/infra1/node/vm1/item")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"pluginSeq\":1,\"pluginConfig\":\"" + exploit + "\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("Authenticated call with Telegraf [[inputs.exec]] payload is rejected with 400")
    void authenticatedExecInjectionReturns400() throws Exception {
        String exploit =
                Base64.getEncoder()
                        .encodeToString(
                                "[[inputs.exec]]\ncommands = [\"id\"]"
                                        .getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(
                        post("/api/o11y/monitoring/ns1/infra1/node/vm1/item")
                                .header(HttpHeaders.AUTHORIZATION, basicAuth("default", "default"))
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"pluginSeq\":1,\"pluginConfig\":\"" + exploit + "\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName(
            "Unauthenticated access to /actuator/env returns 401 while /v3/api-docs returns 200")
    void actuatorProtectedAndApiDocsAccessible() throws Exception {
        mockMvc.perform(get("/actuator/env")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/v3/api-docs")).andExpect(status().isOk());
    }
}
