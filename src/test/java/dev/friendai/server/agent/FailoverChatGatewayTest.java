package dev.friendai.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.friendai.agent.llm.RequestTelemetry;
import dev.friendai.agent.llm.model.LlmErrorKind;
import dev.friendai.agent.llm.model.LlmException;
import dev.friendai.agent.llm.model.LlmResponse;
import dev.friendai.agent.llm.model.Message;
import dev.friendai.agent.llm.model.StopReason;
import dev.friendai.agent.llm.model.SystemPrompt;
import dev.friendai.agent.llm.model.ToolSpec;
import dev.friendai.agent.llm.model.Usage;
import dev.friendai.agent.llm.stream.StreamDelta;
import dev.friendai.agent.llm.stream.StreamingLlmGateway;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class FailoverChatGatewayTest {
    private static LlmResponse reply(String text) {
        return new LlmResponse(text, List.of(), StopReason.END, new Usage(10, 5, 0, 0));
    }

    private static StreamingLlmGateway stub(
            String provider,
            String model,
            AtomicInteger calls,
            CompletableFuture<LlmResponse> result,
            String deltaBeforeFail) {
        return new StreamingLlmGateway() {
            @Override
            public String providerName() {
                return provider;
            }

            @Override
            public String modelName() {
                return model;
            }

            @Override
            public CompletableFuture<LlmResponse> complete(
                    String system, List<Message> messages, List<ToolSpec> tools) {
                calls.incrementAndGet();
                return result;
            }

            @Override
            public CompletableFuture<LlmResponse> completeStreaming(
                    String system, List<Message> messages, List<ToolSpec> tools, Consumer<StreamDelta> onDelta) {
                return completeStreaming(SystemPrompt.of(system), messages, tools, onDelta, RequestTelemetry.NONE);
            }

            @Override
            public CompletableFuture<LlmResponse> completeStreaming(
                    SystemPrompt system,
                    List<Message> messages,
                    List<ToolSpec> tools,
                    Consumer<StreamDelta> onDelta,
                    RequestTelemetry telemetry) {
                calls.incrementAndGet();
                if (deltaBeforeFail != null && onDelta != null) {
                    onDelta.accept(new StreamDelta.Text(deltaBeforeFail));
                }
                return result;
            }
        };
    }

    @Test
    void usesPrimaryWhenItSucceedsOnCompleteAndStreaming() {
        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger fallbackCalls = new AtomicInteger();
        FailoverChatGateway gateway = new FailoverChatGateway(
                stub(
                        "openai_compat",
                        "gemini-3.1-flash-lite",
                        primaryCalls,
                        CompletableFuture.completedFuture(reply("ok")),
                        "ok"),
                stub(
                        "openrouter",
                        "deepseek/deepseek-v4.1-flash-1214",
                        fallbackCalls,
                        CompletableFuture.completedFuture(reply("fallback")),
                        null));

        assertEquals(
                "ok",
                gateway.complete("sys", List.of(Message.user("hi")), List.of())
                        .join()
                        .text());
        List<StreamDelta> deltas = new ArrayList<>();
        assertEquals(
                "ok",
                gateway.completeStreaming(
                                SystemPrompt.of("sys"),
                                List.of(Message.user("hi")),
                                List.of(),
                                deltas::add,
                                RequestTelemetry.NONE)
                        .join()
                        .text());
        assertEquals(2, primaryCalls.get());
        assertEquals(0, fallbackCalls.get());
        assertEquals(1, deltas.size());
    }

    @Test
    void fallsBackOnRateLimitBeforeTextDelta() {
        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger fallbackCalls = new AtomicInteger();
        LlmException rateLimit = new LlmException(LlmErrorKind.RATE_LIMIT, "HTTP 429", 429);
        FailoverChatGateway gateway = new FailoverChatGateway(
                stub(
                        "openai_compat",
                        "gemini-3.1-flash-lite",
                        primaryCalls,
                        CompletableFuture.failedFuture(rateLimit),
                        null),
                stub(
                        "openrouter",
                        "deepseek/deepseek-v4.1-flash-1214",
                        fallbackCalls,
                        CompletableFuture.completedFuture(reply("from-deepseek")),
                        "from-deepseek"));

        assertEquals(
                "from-deepseek",
                gateway.complete("sys", List.of(Message.user("hi")), List.of())
                        .join()
                        .text());

        List<StreamDelta> deltas = new ArrayList<>();
        assertEquals(
                "from-deepseek",
                gateway.completeStreaming(
                                SystemPrompt.of("sys"),
                                List.of(Message.user("hi")),
                                List.of(),
                                deltas::add,
                                RequestTelemetry.NONE)
                        .join()
                        .text());
        assertEquals(2, primaryCalls.get());
        assertEquals(2, fallbackCalls.get());
        assertTrue(deltas.stream()
                .anyMatch(d -> d instanceof StreamDelta.Text t && t.text().equals("from-deepseek")));
    }

    @Test
    void doesNotFallbackAfterTextWasAlreadyStreamed() {
        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger fallbackCalls = new AtomicInteger();
        LlmException streamBreak = new LlmException(LlmErrorKind.SERVER, "mid-stream drop", 500);
        FailoverChatGateway gateway = new FailoverChatGateway(
                stub(
                        "openai_compat",
                        "gemini-3.1-flash-lite",
                        primaryCalls,
                        CompletableFuture.failedFuture(streamBreak),
                        "Привет"),
                stub(
                        "openrouter",
                        "deepseek/deepseek-v4.1-flash-1214",
                        fallbackCalls,
                        CompletableFuture.completedFuture(reply("dup")),
                        "dup"));

        List<StreamDelta> deltas = new ArrayList<>();
        CompletableFuture<LlmResponse> future = gateway.completeStreaming(
                SystemPrompt.of("sys"), List.of(Message.user("hi")), List.of(), deltas::add, RequestTelemetry.NONE);
        CompletionException thrown = assertThrows(CompletionException.class, future::join);
        assertEquals(streamBreak, thrown.getCause());
        assertEquals(1, primaryCalls.get());
        assertEquals(0, fallbackCalls.get());
        assertEquals(1, deltas.size());
    }
}
