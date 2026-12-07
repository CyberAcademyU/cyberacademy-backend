package com.cyberacademy.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration(proxyBeanMethods = false)
public class RegistrationExecutorConfig {

    @Bean(defaultCandidate = false)
    ThreadPoolTaskExecutor registrationExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1); // Bound concurrent Argon2 and mail work on the small Render instance.
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("signup-");
        executor.setStrictEarlyShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        return executor;
    }
}
