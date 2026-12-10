package com.nori.ai.integration;

import com.nori.ai.integration.api.AiRequestIdentity;
import com.nori.ai.integration.api.AiRequestIdentityResolver;
import com.nori.ai.integration.api.AiToolHandler;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.ai.integration.config.AiIntegrationAutoConfiguration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@EnableAutoConfiguration
public class Phase3LegacyHost {
    public static void main(String[] arguments) {
        if (!"1.0.6".equals(AiIntegrationAutoConfiguration.INTEGRATION_VERSION)) {
            throw new IllegalStateException("공식 1.0.6 스타터를 로드해야 합니다.");
        }
        SpringApplication.run(Phase3LegacyHost.class, arguments);
    }

    @Bean AiRequestIdentityResolver fixtureIdentity(@Value("${fixture.login-token}") String token) {
        return request -> ("Bearer " + token).equals(request.getHeader("Authorization"))
                ? new AiRequestIdentity(true, "legacy-reader", Set.of("EQP_READ", "MODEL_READ"))
                : new AiRequestIdentity(false, null, Set.of());
    }

    @Bean AiToolRegistration fixtureQuery() throws ReflectiveOperationException {
        AiToolHandler handler = call -> new AiToolResult(AiToolResult.Status.SUCCESS,
                List.of(new AiToolItem("row:1", "구판 호환 자료", Map.of("value", "actual-1.0.6"), null)),
                List.of(), List.of(), new AiToolResult.RetentionMeta(List.of(), List.of()));
        // 이 호스트는 공식 1.0.6 JAR로만 실행된다. 1.0.6에는 계약 인자가 없는 of(String, AiToolHandler)만 있어 이름으로 찾아 부른다.
        return (AiToolRegistration) AiToolRegistration.class.getMethod("of", String.class, AiToolHandler.class)
                .invoke(null, "example.read", handler);
    }

    @Bean @Order(Ordered.LOWEST_PRECEDENCE) SecurityFilterChain business(HttpSecurity http) throws Exception {
        return http.authorizeHttpRequests(authorize -> authorize.anyRequest().denyAll()).build();
    }
}
