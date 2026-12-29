package vn.tmc.central;

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationContext;
import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeFormatterBuilder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import tools.jackson.databind.module.SimpleModule;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import vn.tmc.central.usermgmt.api.TokenIssuerPort;

/** PHỤ TRÁCH: Task 8. Nền tảng HTTP; Task 1 cung cấp chain xác thực thật thay fallback. */
@Configuration(proxyBeanMethods = false)
public class PlatformConfiguration {
    @Bean
    org.springframework.web.servlet.config.annotation.WebMvcConfigurer unknownQueryParameters() {
        return new org.springframework.web.servlet.config.annotation.WebMvcConfigurer() {
            @Override
            public void addInterceptors(org.springframework.web.servlet.config.annotation.InterceptorRegistry registry) {
                registry.addInterceptor(new UnknownQueryParameterInterceptor()).addPathPatterns("/api/v1/**");
            }
        };
    }
    @Bean
    JsonMapperBuilderCustomizer wireTime() {
        // Boot 4 / Jackson 3: Instant trên wire luôn UTC đúng 3 chữ số mili-giây.
        return builder -> builder.enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).addModule(new SimpleModule().addSerializer(Instant.class,
                new ValueSerializer<Instant>() {
                    @Override public void serialize(Instant value, JsonGenerator gen, SerializationContext provider) {
                        gen.writeString(new DateTimeFormatterBuilder().appendInstant(3).toFormatter().format(value));
                    }
                }));
    }
    @Bean
    @ConditionalOnMissingBean(UserDetailsService.class)
    UserDetailsService noDefaultUsers() {
        return username -> { throw new UsernameNotFoundException("Authentication not configured"); };
    }
    @Bean
    @org.springframework.context.annotation.Profile("!integration-preview & !production")
    @ConditionalOnMissingBean(PasswordEncoder.class)
    PasswordEncoder fallbackPasswordEncoder() {
        return new BCryptPasswordEncoder();
    }
    @Bean
    @org.springframework.context.annotation.Profile("!integration-preview & !production")
    @ConditionalOnMissingBean(TokenIssuerPort.class)
    TokenIssuerPort fallbackActionGrantIssuer() {
        return (id, role, scopes) -> {
            throw new ApiException(503, "DEPENDENCY_UNAVAILABLE", "Action-grant signer is not integrated.", true);
        };
    }
    @Bean
    @org.springframework.context.annotation.Profile("!integration-preview & !production")
    @ConditionalOnMissingBean(SecurityFilterChain.class)
    SecurityFilterChain platformSecurity(HttpSecurity http, ObjectMapper mapper) throws Exception {
        http.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .csrf(c -> c.disable()) // Không cookie auth; fallback chặn toàn bộ mutation.
            .requestCache(c -> c.disable())
            .formLogin(c -> c.disable()).httpBasic(c -> c.disable()).logout(c -> c.disable())
            .authorizeHttpRequests(a -> a
                .requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**").permitAll()
                .requestMatchers("/error").permitAll()
                .anyRequest().denyAll())
            .exceptionHandling(e -> e
                .authenticationEntryPoint((req, res, ex) -> PlatformErrors.write(mapper, req, res,
                    401, "UNAUTHENTICATED", "Authentication is required.", false))
                .accessDeniedHandler((req, res, ex) -> PlatformErrors.write(mapper, req, res,
                    403, "FORBIDDEN", "Access is denied.", false)));
        return http.build();
    }
}
