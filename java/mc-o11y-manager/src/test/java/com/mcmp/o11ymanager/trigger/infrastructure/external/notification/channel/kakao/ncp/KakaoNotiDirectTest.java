package com.mcmp.o11ymanager.trigger.infrastructure.external.notification.channel.kakao.ncp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class KakaoNotiDirectTest {

    private static final String ALERT_TEMPLATE =
            "[M-CMP] #{alertCounts} alerts triggered in #{title}\n"
                    + "- scope: #{scope}\n"
                    + "- targetId: #{targetId}\n"
                    + "- info: #{infoCount}, warning: #{warningCount}, critical: #{criticalCount}";

    private static final String DIRECT_TEMPLATE = "[M-CMP] #{title}\n#{message}";

    private KakaoProperties properties;
    private KakaoTemplateProvider templateProvider;

    @BeforeEach
    void setUp() {
        properties = new KakaoProperties();
        properties.setChannelId("@channel");
        properties.setAccessKey("access");
        properties.setSecretKey("secret");
        properties.setServiceId("ncp:kkobizmsg:kr:0:test");
        properties.setBaseUrl("https://sens.example");
        templateProvider = mock(KakaoTemplateProvider.class);
    }

    @Test
    @DisplayName("a test send through the alert template fills its variables with test values")
    void directSendRendersAlertTemplate() {
        properties.setDirectTemplateCode("alertCode");
        when(templateProvider.getContent("alertCode")).thenReturn(ALERT_TEMPLATE);

        KakaoNoti noti =
                KakaoNoti.direct(
                        properties,
                        templateProvider,
                        List.of("01000000000"),
                        "Test notification",
                        "This is a test");

        String content = noti.getBody().getMessages().get(0).getContent();
        assertThat(content)
                .isEqualTo(
                        "[M-CMP] 0 alerts triggered in Test notification\n"
                                + "- scope: test\n"
                                + "- targetId: test\n"
                                + "- info: 0, warning: 0, critical: 0");
        assertThat(noti.getBody().getTemplateCode()).isEqualTo("alertCode");
    }

    @Test
    @DisplayName("a test send through a title/message template keeps the title and message")
    void directSendRendersDirectTemplate() {
        properties.setDirectTemplateCode("directCode");
        when(templateProvider.getContent("directCode")).thenReturn(DIRECT_TEMPLATE);

        KakaoNoti noti =
                KakaoNoti.direct(
                        properties,
                        templateProvider,
                        List.of("01000000000"),
                        "Test notification",
                        "This is a test");

        assertThat(noti.getBody().getMessages().get(0).getContent())
                .isEqualTo("[M-CMP] Test notification\nThis is a test");
    }
}
