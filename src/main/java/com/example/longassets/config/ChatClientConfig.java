package com.example.longassets.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * 加载 prompts 目录下的 .st 模板到内存，构建 ChatClient。
 */
@Configuration
public class ChatClientConfig {

    @Bean
    public ChatClient chatClient(ChatModel chatModel) {
        return ChatClient.builder(chatModel).build();
    }

    /**
     * 提示词模板仓库：以文件名（不含后缀）作为 key。
     * 例如: prompts/plan.st  -> key = "plan"
     */
    @Bean
    public Map<String, String> promptTemplates(@Value("${agent.prompts.location}") String location) throws IOException {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        Resource[] resources = resolver.getResources(location + "*.st");
        Map<String, String> templates = new HashMap<>();
        for (Resource resource : resources) {
            String filename = resource.getFilename();
            if (filename == null) continue;
            String name = filename.substring(0, filename.length() - 3); // 去掉 .st
            try (var in = resource.getInputStream()) {
                templates.put(name, new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return templates;
    }
}
