package com.example.longassets.controller;

import com.example.longassets.agent.AgentEvent;
import com.example.longassets.agent.AgentRequest;
import com.example.longassets.agent.TaskDecompositionAgent;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.time.Duration;

/**
 * Agent HTTP 接口：
 *   POST /api/agent/run      接收 JSON 请求体
 *   GET  /api/agent/run/stream   通过 query 参数快速测试
 *   GET  /api/agent/health   健康检查
 */
@Slf4j
@RestController
@RequestMapping("/api/agent")
@RequiredArgsConstructor
public class AgentController {

    private final TaskDecompositionAgent agent;

    @PostMapping(path = "/run", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> run(@Valid @RequestBody AgentRequest request) {
        log.info("收到 Agent 请求: goal={}, maxPlanSteps={}, maxDepth={}, maxReflectRounds={}, projectContext={}, techStack={}",
                request.getGoal(), request.getMaxPlanSteps(),
                request.getMaxDepth(), request.getMaxReflectRounds(),
                request.getProjectContext(),
                request.getTechStack() == null ? "<null>" : "<" + request.getTechStack().length() + " 字>");
        return toSse(agent.run(request));
    }

    @GetMapping(path = "/run/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<AgentEvent>> runStream(
            @RequestParam String goal,
            @RequestParam(required = false, defaultValue = "5") Integer maxPlanSteps,
            @RequestParam(required = false, defaultValue = "3") Integer maxDepth,
            @RequestParam(required = false, defaultValue = "5") Integer maxReflectRounds,
            @RequestParam(required = false) String projectContext,
            @RequestParam(required = false) String techStack) {
        AgentRequest req = new AgentRequest();
        req.setGoal(goal);
        req.setMaxPlanSteps(maxPlanSteps);
        req.setMaxDepth(maxDepth);
        req.setMaxReflectRounds(maxReflectRounds);
        req.setProjectContext(projectContext);
        req.setTechStack(techStack);
        return toSse(agent.run(req));
    }

    @GetMapping("/health")
    public String health() {
        return "ok";
    }

    private Flux<ServerSentEvent<AgentEvent>> toSse(Flux<AgentEvent> events) {
        return events
                .map(e -> ServerSentEvent.<AgentEvent>builder()
                        .id(String.valueOf(e.getTimestamp()))
                        .event(e.getType() == null ? "message" : e.getType().name())
                        .data(e)
                        .build())
                .concatWith(Flux.just(ServerSentEvent.<AgentEvent>builder()
                        .event("close")
                        .comment("stream closed")
                        .build()))
                .timeout(Duration.ofHours(2))
                .onErrorResume(err -> {
                    log.error("SSE 流出错", err);
                    return Flux.just(ServerSentEvent.<AgentEvent>builder()
                            .event("error")
                            .data(AgentEvent.builder()
                                    .type(AgentEvent.EventType.ERROR)
                                    .content(err.getMessage())
                                    .build())
                            .build());
                });
    }
}
