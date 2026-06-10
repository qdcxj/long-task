package com.example.longassets.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Optional;

/**
 * 应用启动完成时打印 OpenAPI / Swagger UI 访问地址。
 */
@Slf4j
@Component
public class StartupInfoPrinter implements ApplicationListener<ApplicationReadyEvent> {

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        Environment env = event.getApplicationContext().getEnvironment();
        String port = Optional.ofNullable(env.getProperty("server.port")).orElse("8080");
        String contextPath = Optional.ofNullable(env.getProperty("server.servlet.context-path")).orElse("");
        String host = resolveHost();

        String base = "http://" + host + ":" + port + contextPath;
        log.info("================================================================");
        log.info("  Application '{}' started successfully.", env.getProperty("spring.application.name", "long-assets"));
        log.info("  Swagger UI    : {}/swagger-ui.html", base);
        log.info("  Swagger UI v2 : {}/swagger-ui/index.html", base);
        log.info("  OpenAPI JSON  : {}/v3/api-docs", base);
        log.info("  OpenAPI YAML  : {}/v3/api-docs.yaml", base);
        log.info("================================================================");
    }

    private String resolveHost() {
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (UnknownHostException e) {
            return "localhost";
        }
    }
}
