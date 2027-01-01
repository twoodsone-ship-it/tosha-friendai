package dev.friendai.server.agent.chat.tosha;

import dev.friendai.agent.llm.model.Message;
import dev.friendai.agent.llm.model.SystemPrompt;
import dev.friendai.agent.turn.LlmGateway;
import dev.friendai.agent.turn.ToshaAsyncChatClassifier;
import dev.friendai.entity.CompanionEntity;
import dev.friendai.foundation.companion.CompanionId;
import dev.friendai.foundation.conversation.Audience;
import dev.friendai.server.runtime.ServerRuntime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/**
 * Dual-model non-blocking voice bridge for Tosha:
 *
 * <ol>
 *   <li>If a heavy command/planner turn is currently loading on the server and the player says a conversational line
 *       or status question, answers immediately on the dedicated <b>fast-chat model</b> ({@code agent.chatProfile})
 *       in parallel without stalling or cancelling the in-flight heavy command.
 *   <li>If a player stops/cancels during a heavy load, immediately halts the command turn and confirms by voice.
 *   <li>When dispatching a new heavy command to the work/planner model, immediately speaks a short contextual Russian
 *       voice acknowledgement (&lt; 50 ms) and shows subtle particles + actionbar status so voice never feels frozen.
 * </ol>
 */
public final class ToshaAsyncVoiceBridge {
    private static final AtomicInteger ACK_COUNTER = new AtomicInteger();

    private ToshaAsyncVoiceBridge() {}

    /**
     * Intercepts player utterances before {@code CompanionRouting.deliver} when parallel voice handling applies.
     * Returns true if the utterance was completely answered in parallel (do not queue behind the heavy turn).
     */
    public static boolean interceptBeforeBrain(
            ServerRuntime runtime,
            ServerPlayer sender,
            UUID owner,
            CompanionId targetId,
            String text,
            Audience audience) {
        if (runtime == null || sender == null || owner == null || text == null || text.isBlank()) {
            return false;
        }
        if (!sender.getUUID().equals(owner)) {
            return false;
        }
        Optional<CompanionEntity> found = targetId == null
                ? runtime.companions().find(owner)
                : runtime.companions().findById(targetId);
        if (found.isEmpty()) {
            return false;
        }
        CompanionEntity companion = found.get();
        boolean heavyBusy = runtime.sessions().isHeavyTurnInFlight(companion);

        if (heavyBusy && ToshaAsyncChatClassifier.isStopCommand(text)) {
            runtime.sessions().stopOne(companion, "stopped by owner voice during planning");
            runtime.sessions().speakDirect(companion, "Остановился.", audience, sender.getUUID());
            return true;
        }

        if (heavyBusy && ToshaAsyncChatClassifier.isSidetrackChat(text)) {
            dispatchParallelFastChat(runtime, companion, sender, text, audience);
            return true;
        }

        if (!heavyBusy && ToshaAsyncChatClassifier.isHeavyAction(text)) {
            String ack = ToshaAsyncChatClassifier.instantAckFor(text, ACK_COUNTER.getAndIncrement());
            runtime.sessions().speakDirect(companion, ack, audience, sender.getUUID());
            sender.sendSystemMessage(Component.literal("§7[Тоша: думаю над командой…]"), true);
            spawnThinkingParticles(companion);
        }
        return false;
    }

    private static void dispatchParallelFastChat(
            ServerRuntime runtime, CompanionEntity companion, ServerPlayer sender, String text, Audience audience) {
        LlmGateway chatGateway = runtime.sessions().fastChatGateway(companion);
        if (chatGateway == null) {
            return;
        }
        String activity = companion
                .executionCoordinator()
                .current()
                .map(t -> t.describe() == null ? "планирую задачу" : t.describe())
                .orElse("планирую твою прошлую команду");
        String systemText = "Ты — Тоша, дружелюбный напарник в Minecraft. "
                + "Сейчас ты в фоне готовишь сложную команду (" + activity + "). "
                + "Ответь игроку кратко (1 короткое предложение на русском), живо и по делу. "
                + "Не обещай, что уже выполнил прошлую задачу или выдал предмет.";
        SystemPrompt prompt = SystemPrompt.of(systemText);
        List<Message> messages = List.of(Message.user(text));
        sender.sendSystemMessage(Component.literal("§7[Тоша: отвечаю…]"), true);
        chatGateway
                .complete(prompt, messages, List.of())
                .whenComplete((response, error) -> runtime.sessions().executeOnServer(() -> {
                    String reply = (error != null
                                    || response == null
                                    || response.text().isBlank())
                            ? "Я тут, ещё додумываю прошлую команду!"
                            : response.text().strip();
                    if (reply.length() > 220) {
                        reply = reply.substring(0, 217) + "...";
                    }
                    runtime.sessions().speakDirect(companion, reply, audience, sender.getUUID());
                }));
    }

    private static void spawnThinkingParticles(CompanionEntity companion) {
        if (companion.level() instanceof ServerLevel level) {
            level.sendParticles(
                    ParticleTypes.ENCHANT,
                    companion.getX(),
                    companion.getY() + companion.getBbHeight() + 0.35,
                    companion.getZ(),
                    8,
                    0.25,
                    0.15,
                    0.25,
                    0.02);
        }
    }
}
