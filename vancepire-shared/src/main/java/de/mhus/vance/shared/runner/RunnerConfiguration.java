package de.mhus.vance.shared.runner;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** Makes {@link RunnerProperties} a bean for the brain and the admin shell alike. */
@Configuration
@EnableConfigurationProperties(RunnerProperties.class)
public class RunnerConfiguration {}
