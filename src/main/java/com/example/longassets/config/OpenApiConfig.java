package com.example.longassets.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OpenAPI 文档元信息配置。
 * 文档地址：
 *   - Swagger UI:  /swagger-ui.html  或  /swagger-ui/index.html
 *   - OpenAPI JSON: /v3/api-docs
 *   - OpenAPI YAML: /v3/api-docs.yaml
 */
@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI longAssetsOpenAPI() {
        return new OpenAPI()
                .info(new Info()
                        .title("Long Assets Agent API")
                        .description("基于 Spring AI Alibaba 的递归任务拆解 + 反思迭代 Agent 接口文档")
                        .version("0.0.1")
                        .contact(new Contact()
                                .name("long-assets")
                                .email("noreply@example.com"))
                        .license(new License()
                                .name("Apache 2.0")
                                .url("https://www.apache.org/licenses/LICENSE-2.0")));
    }
}
