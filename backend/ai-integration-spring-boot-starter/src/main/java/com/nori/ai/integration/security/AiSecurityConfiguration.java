package com.nori.ai.integration.security;

import com.nori.ai.integration.admission.AiAdmissionOriginStore;
import com.nori.ai.integration.api.AiRequestIdentityResolver;
import com.nori.ai.integration.web.AiAdmissionOriginController;
import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.ai.integration.web.AiAccessDecisionController;
import com.nori.ai.integration.web.AiContractController;
import org.springframework.beans.factory.ObjectProvider;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.config.AiContractCatalog;
import com.nori.ai.integration.config.AiIntegrationProperties;
import com.nori.ai.integration.config.AiRuntimeResources;
import com.nori.ai.integration.observability.AiRequestLog;
import com.nori.ai.integration.web.AiBrowserController;
import com.nori.ai.integration.web.AiGatewayRelay;
import com.nori.ai.integration.web.AiSseRelay;
import com.nori.ai.integration.web.AiInternalQueryController;
import com.nori.ai.integration.tool.AiToolDispatcher;
import com.nori.ai.integration.tool.AiCallControl;
import com.nori.ai.integration.web.AiInternalResponseWriter;
import com.nori.ai.integration.tool.AiToolEnvelopeAssembler;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Clock;
import java.util.Arrays;
import java.util.Set;
import java.util.List;
import org.springframework.beans.factory.BeanFactoryUtils;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableWebSecurity
public class AiSecurityConfiguration {
    public static final int BROWSER_ORDER = Ordered.HIGHEST_PRECEDENCE + 100;
    public static final int INTERNAL_ORDER = Ordered.HIGHEST_PRECEDENCE;
    // 내부 체인을 추가할 때도 공통 jar의 체인 이름은 이 집합에서 함께 관리한다.
    private static final Set<String> INTEGRATION_CHAIN_BEAN_NAMES = Set.of("aiBrowserSecurityFilterChain", "aiInternalSecurityFilterChain");

    @Bean SmartInitializingSingleton aiRuntimeDatabaseVerifier(AiRuntimeResources resources,List<AiToolRegistration> registrations,ConfigurableListableBeanFactory beans) {
        return ()->{
            if(registrations.isEmpty()||resources.properties().database()==null)return;
            var sources=beans.getBeansOfType(javax.sql.DataSource.class);
            if(sources.size()!=1)return;
            var source=sources.values().iterator().next();
            try { resources.verifyDatabase(((Number)source.getClass().getMethod("getMaximumPoolSize").invoke(source)).intValue(),
                    ((Number)source.getClass().getMethod("getMinimumIdle").invoke(source)).intValue()); }
            catch(ReflectiveOperationException unavailable){throw new IllegalStateException("AI 업무 DB 실제 풀 예산을 확인할 수 없습니다.",unavailable);}
        };
    }
    @Bean AiRuntimeResources aiRuntimeResources(AiIntegrationProperties properties, List<AiToolRegistration> registrations) { return new AiRuntimeResources(properties, registrations); }
    @Bean AiToolDispatcher aiToolDispatcher(AiRuntimeResources resources) { return new AiToolDispatcher(Clock.systemUTC(), resources); }
    @Bean AiCallControl aiCallControl(AiIntegrationProperties properties,AiRuntimeResources resources){return new AiCallControl(properties,resources,Clock.systemUTC());}
    @Bean AiInternalResponseWriter aiInternalResponseWriter(AiRuntimeResources resources){return new AiInternalResponseWriter(resources,Clock.systemUTC());}
    @Bean AiToolEnvelopeAssembler aiToolEnvelopeAssembler() { return new AiToolEnvelopeAssembler(); }
    @Bean AiInternalQueryController aiInternalQueryController(AiIntegrationProperties properties, AiDelegationCodec codec,
            AiToolDispatcher dispatcher, AiToolEnvelopeAssembler assembler, List<AiToolRegistration> registrations,AiCallControl control,AiInternalResponseWriter responses,
            AiAccessDecisionController access) {
        return new AiInternalQueryController(properties, codec, dispatcher, assembler, registrations, Clock.systemUTC(), control, responses, access);
    }

    @Bean AiAccessDecisionController aiAccessDecisionController(AiIntegrationProperties properties, AiDelegationCodec codec,
            AiActorSigner actors, ObjectProvider<AiAccessDecisionProvider> provider, AiContractCatalog catalog) {
        return new AiAccessDecisionController(properties, codec, actors, provider.getIfAvailable(), catalog, Clock.systemUTC());
    }
    @Bean AiContractController aiContractController(AiIntegrationProperties properties, AiContractCatalog catalog) {
        return new AiContractController(properties, catalog);
    }

    @Bean
    @Order(INTERNAL_ORDER)
    SecurityFilterChain aiInternalSecurityFilterChain(HttpSecurity http, AiInternalQueryController controller,
            AiAccessDecisionController access, AiContractController contract) throws Exception {
        Filter endpoint = (input, output, chain) -> {
            var request = (HttpServletRequest) input;
            var response = (HttpServletResponse) output;
            String path = AiBrowserController.path(request);
            if (path.equals(AiAccessDecisionController.PATH)) access.handle(request, response);
            else if (path.equals(AiContractController.PATH)) contract.handle(request, response);
            else controller.handle(request, response);
        };
        return http.securityMatcher(request -> request.getMethod().equals("POST")
                        && Set.of(AiInternalQueryController.PATH, AiAccessDecisionController.PATH).contains(AiBrowserController.path(request))
                        || request.getMethod().equals("GET") && AiBrowserController.path(request).equals(AiContractController.PATH))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable()).securityContext(context -> context.disable())
                .csrf(csrf -> csrf.disable()).headers(headers -> headers.cacheControl(cache -> cache.disable()))
                .authorizeHttpRequests(authorize -> authorize.anyRequest().permitAll())
                .addFilterBefore(endpoint, AuthorizationFilter.class).build();
    }

    @Bean
    SmartInitializingSingleton aiHostSecurityChainValidator(ConfigurableListableBeanFactory beanFactory) {
        return () -> {
            String[] chains = BeanFactoryUtils.beanNamesForTypeIncludingAncestors(beanFactory, SecurityFilterChain.class);
            if (Arrays.stream(chains).allMatch(INTEGRATION_CHAIN_BEAN_NAMES::contains)) {
                throw new IllegalStateException("AI 연동을 켜려면 호스트 앱에 기존 업무 Spring Security 체인이 필요합니다.");
            }
        };
    }

    @Bean AiIdentityService aiIdentityService(AiRequestIdentityResolver resolver, AiContractCatalog catalog) {
        return new AiIdentityService(resolver, catalog);
    }
    @Bean AiDelegationCodec aiDelegationCodec(AiIntegrationProperties properties, AiContractCatalog catalog) {
        return new AiDelegationCodec(properties, catalog, Clock.systemUTC());
    }
    @Bean AiActorSigner aiActorSigner(AiIntegrationProperties properties, AiContractCatalog catalog, AiDelegationCodec codec) {
        return new AiActorSigner(properties, catalog, codec, Clock.systemUTC());
    }
    @Bean AiGatewayRelay aiGatewayRelay(AiIntegrationProperties properties, AiRuntimeResources resources) { return new AiGatewayRelay(properties, resources); }
    @Bean AiSseRelay aiSseRelay(AiGatewayRelay gateway, AiIdentityService identities) { return new AiSseRelay(gateway, identities); }
    @Bean AiAdmissionOriginController aiAdmissionOriginController(AiIntegrationProperties properties,
            ObjectProvider<AiAdmissionOriginStore> store) {
        return new AiAdmissionOriginController(properties, properties.admissionOrigin().enabled() ? store.getIfAvailable() : null);
    }
    @Bean AiBrowserController aiBrowserController(AiIntegrationProperties properties, AiActorSigner signer,
            AiGatewayRelay gateway, AiSseRelay sse, AiAdmissionOriginController origins) {
        return new AiBrowserController(properties, signer, gateway, sse, origins);
    }

    @Bean
    @Order(BROWSER_ORDER)
    SecurityFilterChain aiBrowserSecurityFilterChain(HttpSecurity http, AiIntegrationProperties properties,
            AiIdentityService identities, AiBrowserController controller) throws Exception {
        http.securityMatcher(request -> AiBrowserController.path(request).equals("/api/ai")
                        || AiBrowserController.path(request).startsWith("/api/ai/"))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .securityContext(context -> context.disable())
                .headers(headers -> headers.cacheControl(cache -> cache.disable()))
                .authorizeHttpRequests(authorize -> authorize.anyRequest().permitAll());
        boolean headerCredential = properties.browserCredential() == AiIntegrationProperties.BrowserCredential.HEADER;
        if (headerCredential && !properties.admissionOrigin().enabled()) http.csrf(csrf -> csrf.disable());
        else {
            var repository = new CookieCsrfTokenRepository();
            repository.setCookieName("NORI_AI_XSRF");
            repository.setHeaderName("X-Nori-AI-CSRF");
            repository.setCookiePath("/");
            repository.setCookieCustomizer(cookie -> cookie.sameSite("Strict"));
            http.csrf(csrf -> {
                csrf.csrfTokenRepository(repository).csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler());
                if (headerCredential) {
                    csrf.requireCsrfProtectionMatcher(request -> AiAdmissionOriginController.issuanceRequest(request)
                            || ("POST".equals(request.getMethod()) && AiAdmissionOriginController.questionPath(
                                    AiBrowserController.path(request).substring("/api/ai".length()))));
                }
            });
        }
        http.exceptionHandling(exceptions -> exceptions.accessDeniedHandler((request, response, failure) ->
                ((AiRequestLog) request.getAttribute(AiRequestLog.ATTRIBUTE)).error(response,
                        new AiIdentityService.Failure(403, "CSRF_INVALID", "identity"))));
        Filter identity = (input, output, chain) -> {
            var request = (HttpServletRequest) input;
            var response = (HttpServletResponse) output;
            var log = new AiRequestLog(properties);
            request.setAttribute(AiRequestLog.ATTRIBUTE, log);
            response.setHeader("X-Request-Id", log.requestId());
            response.setHeader("Cache-Control", "no-store");
            log.record("identity", null, null, null, null);
            try {
                if (!AiBrowserController.asset(request)) request.setAttribute(AiBrowserController.IDENTITY, identities.current(request));
                chain.doFilter(input, output);
            } catch (AiIdentityService.Failure failure) { log.error(response, failure); }
        };
        Filter endpoint = (input, output, chain) -> controller.handle((HttpServletRequest) input, (HttpServletResponse) output);
        http.addFilterBefore(identity, CsrfFilter.class);
        http.addFilterBefore(endpoint, AuthorizationFilter.class);
        return http.build();
    }
}
