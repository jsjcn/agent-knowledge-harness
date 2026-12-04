package cn.knowledgeharness.web;

import cn.knowledgeharness.knowledge.catalog.KnowledgeException;
import cn.knowledgeharness.runtime.AgentModel.Event;
import cn.knowledgeharness.runtime.AgentModel.Question;
import cn.knowledgeharness.runtime.AgentRunLog;
import cn.knowledgeharness.runtime.AgentWorkflow;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Component
class AgentEventStream {

    private final AgentWorkflow workflow;
    private final AgentRunLog log;
    private final Set<Stream> active = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(12), Thread.ofPlatform().name("agent-console-", 0).factory());

    AgentEventStream(AgentWorkflow workflow, AgentRunLog log) {
        this.workflow = workflow;
        this.log = log;
    }

    SseEmitter open(String subject, Question request) {
        var stream = new Stream(subject);
        stream.emitter.onCompletion(() -> active.remove(stream));
        stream.emitter.onError(ignored -> active.remove(stream));
        stream.emitter.onTimeout(stream::close);
        active.add(stream);
        try {
            executor.execute(() -> execute(stream, request));
        } catch (RejectedExecutionException busy) {
            active.remove(stream);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The agent is busy. Retry shortly.");
        }
        return stream.emitter;
    }

    private void execute(Stream stream, Question request) {
        try {
            var answer = workflow.ask(stream.subject, request, stream::started);
            stream.events();
            stream.send("answer", answer);
        } catch (KnowledgeException failure) {
            stream.send("problem", Map.of("code", failure.kind().name(), "detail", failure.getMessage()));
        } catch (RuntimeException failure) {
            stream.send("problem", Map.of("code", "EXECUTION_FAILED", "detail", "The agent execution failed."));
        } finally {
            stream.close();
        }
    }

    @Scheduled(fixedDelay = 600)
    void poll() {
        active.forEach(Stream::events);
    }

    @PreDestroy
    void stop() {
        active.forEach(Stream::close);
        executor.shutdown();
    }

    private class Stream {
        private final String subject;
        private final SseEmitter emitter = new SseEmitter(240_000L);
        private UUID taskId;
        private long sequence;

        Stream(String subject) {
            this.subject = subject;
        }

        synchronized void started(UUID id) {
            taskId = id;
            send("task", Map.of("taskId", id));
        }

        synchronized void events() {
            if (taskId == null || !active.contains(this)) {
                return;
            }
            try {
                for (var event : log.events(taskId, subject, sequence)) {
                    send("step", event);
                    sequence = event.sequence();
                }
            } catch (KnowledgeException missing) {
                // Access to the task may have changed.
            }
        }

        synchronized void send(String name, Object data) {
            if (active.contains(this)) {
                try {
                    var event = SseEmitter.event().name(name);
                    if (data instanceof Event step) event.id(Long.toString(step.sequence()));
                    emitter.send(event.data(data));
                } catch (IOException | IllegalStateException disconnected) {
                    active.remove(this);
                }
            }
        }

        synchronized void close() {
            active.remove(this);
            emitter.complete();
        }
    }
}
