package de.mhus.vance.shared.messaging;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * Provides the in-process {@link MessagingService} when no other implementation is registered.
 */
@AutoConfiguration
public class LocalMessagingAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(MessagingService.class)
    public LocalMessagingService localMessagingService() {
        return new LocalMessagingService();
    }
}
