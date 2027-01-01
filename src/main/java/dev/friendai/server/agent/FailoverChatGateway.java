package dev.friendai.server.agent;

import dev.friendai.FriendaiMod;
import dev.friendai.agent.llm.RequestTelemetry;
import dev.friendai.agent.llm.model.LlmResponse;
import dev.friendai.agent.llm.model.Message;
import dev.friendai.agent.llm.model.SystemPrompt;
import dev.friendai.agent.llm.model.ToolSpec;
import dev.friendai.agent.llm.stream.StreamDelta;
import dev.friendai.agent.llm.stream.StreamingLlmGateway;
import dev.friendai.agent.turn.LlmGateway;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Wraps the dedicated fast-chat gateway so transient errors or rate limits (e.g. free-tier HTTP 429) transparently fall
 * back to the active work gateway without stalling voice replies.
 */
final class FailoverChatGateway implements StreamingLlmGateway {
    private final LlmGateway primary;
    private final LlmGateway fallback;

    FailoverChatGateway(LlmGateway primary, LlmGateway fallback) {
        this.primary = Objects.requireNonNull(primary, "primary");
        this.fallback = Objects.requireNonNull(fallback, "fallback");
    }

    @Override
    public int contextTokens() {
        return primary.contextTokens();
    }

    @Override
    public int maxOutputTokens() {
        return primary.maxOutputTokens();
    }

    @Override
    public String providerName() {
        return primary.providerName();
    }

    @Override
    public String modelName() {
        return primary.modelName();
    }

    @Override
    public CompletableFuture<LlmResponse> complete(String system, List<Message> messages, List<ToolSpec> tools) {
        return withFallback(
                () -> primary.complete(system, messages, tools),
                () -> fallback.complete(system, messages, tools),
                null);
    }

    @Override
    public CompletableFuture<LlmResponse> complete(SystemPrompt system, List<Message> messages, List<ToolSpec> tools) {
        return withFallback(
                () -> primary.complete(system, messages, tools),
                () -> fallback.complete(system, messages, tools),
                null);
    }

    @Override
    public CompletableFuture<LlmResponse> complete(
            String system, List<Message> messages, List<ToolSpec> tools, RequestTelemetry telemetry) {
        return withFallback(
                () -> primary.complete(system, messages, tools, telemetry),
                () -> fallback.complete(system, messages, tools, telemetry),
                null);
    }

    @Override
    public CompletableFuture<LlmResponse> complete(
            SystemPrompt system, List<Message> messages, List<ToolSpec> tools, RequestTelemetry telemetry) {
        return withFallback(
                () -> primary.complete(system, messages, tools, telemetry),
                () -> fallback.complete(system, messages, tools, telemetry),
                null);
    }

    @Override
    public CompletableFuture<LlmResponse> completeJson(String system, List<Message> messages, int outputMultiplier) {
        return withFallback(
                () -> primary.completeJson(system, messages, outputMultiplier),
                () -> fallback.completeJson(system, messages, outputMultiplier),
                null);
    }

    @Override
    public CompletableFuture<LlmResponse> completeJson(
            String system, List<Message> messages, int outputMultiplier, RequestTelemetry telemetry) {
        return withFallback(
                () -> primary.completeJson(system, messages, outputMultiplier, telemetry),
                () -> fallback.completeJson(system, messages, outputMultiplier, telemetry),
                null);
    }

    @Override
    public CompletableFuture<LlmResponse> completeJson(
            String system,
            List<Message> messages,
            int outputMultiplier,
            int maxOutputTokens,
            RequestTelemetry telemetry) {
        return withFallback(
                () -> primary.completeJson(system, messages, outputMultiplier, maxOutputTokens, telemetry),
                () -> fallback.completeJson(system, messages, outputMultiplier, maxOutputTokens, telemetry),
                null);
    }

    @Override
    public CompletableFuture<LlmResponse> completeStreaming(
            String system, List<Message> messages, List<ToolSpec> tools, Consumer<StreamDelta> onDelta) {
        return completeStreaming(SystemPrompt.of(system), messages, tools, onDelta, RequestTelemetry.NONE);
    }

    @Override
    public CompletableFuture<LlmResponse> completeStreaming(
            String system,
            List<Message> messages,
            List<ToolSpec> tools,
            Consumer<StreamDelta> onDelta,
            RequestTelemetry telemetry) {
        return completeStreaming(SystemPrompt.of(system), messages, tools, onDelta, telemetry);
    }

    @Override
    public CompletableFuture<LlmResponse> completeStreaming(
            SystemPrompt system,
            List<Message> messages,
            List<ToolSpec> tools,
            Consumer<StreamDelta> onDelta,
            RequestTelemetry telemetry) {
        AtomicBoolean textEmitted = new AtomicBoolean(false);
        Consumer<StreamDelta> trackedDelta = delta -> {
            if (delta instanceof StreamDelta.Text text && !text.text().isEmpty()) {
                textEmitted.set(true);
            }
            if (onDelta != null) {
                onDelta.accept(delta);
            }
        };
        return withFallback(
                () -> primary instanceof StreamingLlmGateway sg
                        ? sg.completeStreaming(system, messages, tools, trackedDelta, telemetry)
                        : primary.complete(system, messages, tools, telemetry),
                () -> fallback instanceof StreamingLlmGateway sg
                        ? sg.completeStreaming(system, messages, tools, onDelta, telemetry)
                        : fallback.complete(system, messages, tools, telemetry),
                textEmitted);
    }

    private CompletableFuture<LlmResponse> withFallback(
            Supplier<CompletableFuture<LlmResponse>> primaryCall,
            Supplier<CompletableFuture<LlmResponse>> fallbackCall,
            AtomicBoolean textEmitted) {
        CompletableFuture<LlmResponse> result = new CompletableFuture<>();
        AtomicReference<CompletableFuture<LlmResponse>> active = new AtomicReference<>();
        result.whenComplete((ignored, error) -> {
            if (result.isCancelled()) {
                CompletableFuture<LlmResponse> current = active.get();
                if (current != null) {
                    current.cancel(true);
                }
            }
        });
        CompletableFuture<LlmResponse> first;
        try {
            first = primaryCall.get();
        } catch (RuntimeException error) {
            first = CompletableFuture.failedFuture(error);
        }
        if (first == null) {
            first = CompletableFuture.failedFuture(new IllegalStateException("Primary chat gateway returned null"));
        }
        active.set(first);
        if (result.isCancelled()) {
            first.cancel(true);
            return result;
        }
        first.whenComplete((response, error) -> {
            if (result.isCancelled()) {
                return;
            }
            if (error == null) {
                result.complete(response);
                return;
            }
            Throwable cause = unwrap(error);
            if (cause instanceof CancellationException || (textEmitted != null && textEmitted.get())) {
                result.completeExceptionally(cause);
                return;
            }
            FriendaiMod.LOGGER.warn(
                    "Fast chat gateway ({}/{}) failed; falling back to active profile ({}/{})",
                    primary.providerName(),
                    primary.modelName(),
                    fallback.providerName(),
                    fallback.modelName());
            CompletableFuture<LlmResponse> second;
            try {
                second = fallbackCall.get();
            } catch (RuntimeException fallbackError) {
                result.completeExceptionally(fallbackError);
                return;
            }
            if (second == null) {
                result.completeExceptionally(cause);
                return;
            }
            active.set(second);
            if (result.isCancelled()) {
                second.cancel(true);
                return;
            }
            second.whenComplete((fallbackResponse, fallbackError) -> {
                if (result.isCancelled()) {
                    return;
                }
                if (fallbackError != null) {
                    result.completeExceptionally(unwrap(fallbackError));
                } else {
                    result.complete(fallbackResponse);
                }
            });
        });
        return result;
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
