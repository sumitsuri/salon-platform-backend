package com.salonplatform.config;

import com.salonplatform.security.CustomUserDetailsService;
import com.salonplatform.security.JwtAuthenticationFilter;
import com.salonplatform.security.JwtTokenProvider;
import com.salonplatform.telemetry.ProductActivityFilter;
import com.salonplatform.telemetry.ProductTelemetryIngestService;
import org.junit.jupiter.api.Test;
import org.springdoc.core.configuration.SpringDocConfiguration;
import org.springdoc.core.properties.SpringDocConfigProperties;
import org.springdoc.core.properties.SwaggerUiConfigProperties;
import org.springdoc.core.properties.SwaggerUiOAuthProperties;
import org.springdoc.webmvc.core.configuration.MultipleOpenApiSupportConfiguration;
import org.springdoc.webmvc.core.configuration.SpringDocWebMvcConfiguration;
import org.springdoc.webmvc.ui.SwaggerConfig;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.AccessDeniedHandlerImpl;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.WebApplicationContext;

import static org.mockito.Mockito.mock;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The API docs are public in development and hidden in prod, using the real settings files and security rules. */
class ApiDocsExposureTest {

    private static final String[] DOCS = {
            "/api-docs", "/api-docs/swagger-config", "/swagger-ui.html", "/swagger-ui/index.html"};

    @Configuration
    @Import(SecurityConfig.class)
    static class App {
        @Bean
        JwtAuthenticationFilter jwtAuthenticationFilter() {
            return new JwtAuthenticationFilter(mock(JwtTokenProvider.class), mock(CustomUserDetailsService.class));
        }

        @Bean
        ProductActivityFilter productActivityFilter() {
            return new ProductActivityFilter(mock(ProductTelemetryIngestService.class));
        }

        @Bean
        AuthenticationEntryPoint authenticationEntryPoint() {
            return (request, response, ex) -> response.sendError(401);
        }

        @Bean
        AccessDeniedHandler accessDeniedHandler() {
            return new AccessDeniedHandlerImpl();
        }

        @Bean
        Endpoints endpoints() {
            return new Endpoints();
        }
    }

    @RestController
    static class Endpoints {
        @GetMapping("/api/v1/meta/ping")
        String open() {
            return "ok";
        }

        @GetMapping("/api/v1/customers/ping")
        String signedInOnly() {
            return "ok";
        }
    }

    private final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withPropertyValues("app.cors.allowed-origins=https://app.antrahq.com")
            .withConfiguration(AutoConfigurations.of(
                    JacksonAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class,
                    DispatcherServletAutoConfiguration.class, WebMvcAutoConfiguration.class,
                    SpringDocConfiguration.class, SpringDocConfigProperties.class,
                    SpringDocWebMvcConfiguration.class, MultipleOpenApiSupportConfiguration.class,
                    SwaggerConfig.class, SwaggerUiConfigProperties.class, SwaggerUiOAuthProperties.class))
            .withUserConfiguration(App.class);

    private static MockMvc mvc(WebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void prodHidesEveryDocsPage() {
        runner.withPropertyValues("spring.profiles.active=prod").run(context -> {
            for (String path : DOCS) {
                mvc(context).perform(get(path)).andExpect(status().isUnauthorized());
            }
        });
    }

    @Test
    void developmentStillServesTheDocs() {
        runner.run(context -> {
            mvc(context).perform(get("/api-docs")).andExpect(status().isOk());
            mvc(context).perform(get("/swagger-ui.html")).andExpect(status().isFound());
            mvc(context).perform(get("/swagger-ui/index.html")).andExpect(status().isOk());
        });
    }

    @Test
    void otherRulesAreUnchangedInProd() {
        runner.withPropertyValues("spring.profiles.active=prod").run(context -> {
            mvc(context).perform(get("/api/v1/meta/ping")).andExpect(status().isOk());
            mvc(context).perform(get("/api/v1/customers/ping")).andExpect(status().isUnauthorized());
        });
    }
}
