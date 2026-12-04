package cn.knowledgeharness.web;

import cn.knowledgeharness.infrastructure.knowledge.LocalIdentityStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
class ApiSecurity {

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http.authorizeHttpRequests(requests -> requests
                        .requestMatchers("/actuator/health", "/actuator/health/**").permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().permitAll())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(Customizer.withDefaults())
                .build();
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    UserDetailsService userDetailsService(LocalIdentityStore identities) {
        return subject -> identities.credential(subject)
                .map(credential -> User.withUsername(credential.subject()).password(credential.passwordHash())
                        .roles("MEMBER").disabled(!credential.enabled()).build())
                .orElseThrow(() -> new UsernameNotFoundException("Unknown user."));
    }

    @Bean
    @ConditionalOnProperty(name = "harness.demo.enabled", havingValue = "true")
    ApplicationRunner initializeDemoAccounts(LocalIdentityStore identities, PasswordEncoder encoder,
                                             @Value("${harness.demo.owner-password}") String owner,
                                             @Value("${harness.demo.analyst-password}") String analyst,
                                             @Value("${harness.demo.other-password}") String other) {
        return args -> {
            for (String password : java.util.List.of(owner, analyst, other)) {
                int bytes = password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                if (password.isBlank() || bytes < 12 || bytes > 72) {
                    throw new IllegalArgumentException("Demo account passwords must be 12–72 UTF-8 bytes.");
                }
            }
            identities.provisionDemo(encoder.encode(owner), encoder.encode(analyst), encoder.encode(other));
        };
    }
}
