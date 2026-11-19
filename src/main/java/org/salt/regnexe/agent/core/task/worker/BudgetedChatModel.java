package org.salt.regnexe.agent.core.task.worker;

import java.util.ArrayList;
import org.salt.jlangchain.ai.common.param.AiTokenUsage;
import org.salt.jlangchain.core.agent.AgentTokenUsageEvent;
import org.salt.jlangchain.core.agent.memory.PeriodicSummaryContext.CompactionResult;
import org.salt.jlangchain.utils.JsonUtil;
import org.salt.regnexe.agent.core.event.AgentEvent;
import org.salt.regnexe.agent.core.event.AgentEventListener;
import org.salt.regnexe.agent.core.event.EventType;
import org.salt.regnexe.agent.core.event.SpanIds;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import org.salt.jlangchain.ai.chat.strategy.AiChatActuator;
import org.salt.jlangchain.ai.common.param.AiChatInput;
import org.salt.jlangchain.core.llm.BaseChatModel;
import org.salt.jlangchain.core.message.AIMessage;
import org.salt.jlangchain.core.message.BaseMessage;
import org.salt.jlangchain.core.message.HumanMessage;
import org.salt.jlangchain.core.prompt.value.ChatPromptValue;
import org.salt.jlangchain.core.prompt.value.StringPromptValue;
import org.salt.regnexe.agent.core.common.enums.TaskStatus;
import org.salt.regnexe.agent.core.task.state.TaskExecutionState;

/** Counts attempted synchronous model requests, including failures and parse retries. */
public final class BudgetedChatModel extends BaseChatModel {
    public static final class LimitExceeded extends RuntimeException {
        public LimitExceeded() {
            super("Task model call limit reached");
        }
    }

    private static final ThreadLocal<TaskExecutionState> ACTIVE = new ThreadLocal<>();
    private record Observation(AgentEventListener listener, String parentSpan) {}
    private static final ThreadLocal<Observation> OBSERVATION = new ThreadLocal<>();

    public static TaskExecutionState currentTask() {
        return ACTIVE.get();
    }

    public static AutoCloseableScope scope(TaskExecutionState state) {
        return new AutoCloseableScope(state, OBSERVATION.get());
    }

    public static AutoCloseableScope scope(TaskExecutionState state, AgentEventListener listener, String parentSpan) {
        return new AutoCloseableScope(state, new Observation(listener, parentSpan));
    }

    /** Bridge context decisions into the current task's existing event stream. */
    public static void reportCompaction(CompactionResult result) {
        TaskExecutionState task = ACTIVE.get();
        Observation observation = OBSERVATION.get();
        if (task == null || observation == null) {
            return;
        }
        observation.listener().dispatch(AgentEvent.of(task.getTaskId(), task.getCurrentRound(),
                EventType.CONTEXT_COMPACTED, JsonUtil.toJson(result))
                .inSpan(SpanIds.next(), observation.parentSpan()));
    }

    public static final class AutoCloseableScope implements AutoCloseable {
        private final TaskExecutionState prior = ACTIVE.get();
        private final Observation priorObservation = OBSERVATION.get();
        private AutoCloseableScope(TaskExecutionState state, Observation observation) {
            ACTIVE.set(state);
            if (observation == null) OBSERVATION.remove();
            else OBSERVATION.set(observation);
        }
        @Override
        public void close() {
            if (priorObservation == null) OBSERVATION.remove();
            else OBSERVATION.set(priorObservation);
            if (prior == null) {
                ACTIVE.remove();
            }
            else {
                ACTIVE.set(prior);
            }
        }
    }

    private final BaseChatModel delegate;
    private final TaskExecutionState state;
    private final String phase;
    private BudgetedChatModel(BaseChatModel delegate, TaskExecutionState state, String phase) {
        this.delegate = delegate;
        this.state = state;
        this.phase = phase;
        setVendor(delegate.getVendor());
        setModel(delegate.getModel());
        setTemperature(delegate.getTemperature());
        setModelKwargs(delegate.getModelKwargs());
        setTools(delegate.getTools());
    }

    public static BaseChatModel wrap(BaseChatModel delegate, TaskExecutionState state, String phase) {
        if (state == null) {
            return delegate;
        }
        if (delegate instanceof TaskBudgetAwareModel aware) {
            return aware.withTaskBudget(state, phase);
        }
        return new BudgetedChatModel(delegate, state, phase);
    }

    public static void rethrowLimit(TaskExecutionState state) {
        if ("MODEL_CALL_LIMIT".equals(state.getTerminationReason())) {
            throw new LimitExceeded();
        }
    }

    @Override
    public AIMessage invoke(Object input) {
        synchronized (state) {
            rethrowLimit(state);
            if (state.getModelCallAttempts() == null) {
                state.setModelCallAttempts(new LinkedHashMap<>());
            }
            int used = state.getModelCallAttempts().values().stream().mapToInt(Integer::intValue).sum();
            var budget = state.getRequest().getExecutionBudget();
            if (budget != null && budget.getMaxModelCalls() > 0 && used >= budget.getMaxModelCalls()) {
                state.setTerminationReason("MODEL_CALL_LIMIT");
                state.setStatus(TaskStatus.TIMEOUT);
                throw new LimitExceeded();
            }
            state.getModelCallAttempts().merge(phase, 1, Integer::sum);
        }
        if (!"summary".equals(phase) || OBSERVATION.get() == null) {
            return configured().invoke(withLimitNotice(input));
        }
        return invokeObservedSummary(input, OBSERVATION.get());
    }

    private AIMessage invokeObservedSummary(Object input, Observation observation) {
        String span = SpanIds.next();
        int round = state.getCurrentRound();
        var listener = observation.listener();
        listener.dispatch(AgentEvent.of(state.getTaskId(), round, EventType.SUMMARY_LLM_RESPONDED,
                String.valueOf(input)).inSpan(span, observation.parentSpan()));
        long started = System.nanoTime();
        AIMessage response = null;
        AiTokenUsage usage = null;
        String error = null;
        try {
            response = configured().invoke(input);
            Object raw = response == null || response.getResponseMetadata() == null ? null
                    : response.getResponseMetadata().get(AiTokenUsage.METADATA_KEY);
            if (raw instanceof AiTokenUsage tokens) usage = tokens.copy();
            else if (raw instanceof Map<?, ?>) {
                try {
                    usage = JsonUtil.objectMapper.convertValue(raw, AiTokenUsage.class);
                } catch (IllegalArgumentException ignored) {
                    // An unreadable usage record is missing telemetry, not a failed summary.
                }
            }
            return response;
        } catch (RuntimeException failure) {
            error = failure.getClass().getSimpleName();
            throw failure;
        } finally {
            long elapsed = (System.nanoTime() - started) / 1_000_000;
            var details = new LinkedHashMap<String, Object>();
            details.put("output", response == null ? null : response.getContent());
            details.put("usage_available", usage != null);
            details.put("duration_ms", elapsed);
            details.put("provider", getVendor());
            details.put("model", getModel());
            details.put("error_type", error);
            listener.dispatch(AgentEvent.of(state.getTaskId(), round, EventType.SUMMARY_LLM_COMPLETED,
                    JsonUtil.toJson(details)).inSpan(span, null));
            if (usage != null) {
                if (usage.getProvider() == null) usage.setProvider(getVendor());
                if (usage.getModel() == null) usage.setModel(getModel());
                usage.setLlmCalls(1);
                usage.setToolCalls(0);
                var event = AgentTokenUsageEvent.builder().taskId(span).deltaUsage(usage)
                        .totalUsage(usage.copy()).llmCalls(1).toolCalls(0)
                        .deltaDurationMs(elapsed).llmDurationMs(elapsed).build();
                listener.dispatch(AgentEvent.ofTokenUsage(state.getTaskId(), round, event).inSpan(span, null));
            }
        }
    }

    private Object withLimitNotice(Object input) {
        if (!"execute".equals(phase) || state.getRounds() == null || state.getRounds().isEmpty()) {
            return input;
        }
        var round = state.getRounds().get(state.getRounds().size() - 1);
        round.setExecutorModelCalls(round.getExecutorModelCalls() + 1);
        if (state.getRequest().getExecutionBudget() == null || round.getAppliedMaxIterations() == null) {
            return input;
        }
        int remaining = round.getAppliedMaxIterations() - round.getExecutorModelCalls() + 1;
        if (remaining < 1 || remaining > 2) {
            return input;
        }
        List<BaseMessage> messages = new ArrayList<>();
        if (input instanceof ChatPromptValue chat) {
            messages.addAll(chat.getMessages());
        }
        else messages.add(HumanMessage.builder().content(
                input instanceof StringPromptValue text
                        ? text.getText() : String.valueOf(input)).build());
        messages.add(HumanMessage.builder().content(
                "[SYSTEM NOTICE] Only " + remaining + " model invocation(s), including this one, remain in this execution round. "
                + "Finish with the available evidence if sufficient; do not claim unperformed work.").build());
        return ChatPromptValue.builder().messages(messages).build();
    }

    private BaseChatModel configured() {
        BaseChatModel copy = delegate.copy();
        copy.setTools(getTools());
        copy.setTemperature(getTemperature());
        copy.setModelKwargs(getModelKwargs());
        return copy;
    }

    @Override
    public void otherInformation(AiChatInput input) {
        delegate.otherInformation(input);
    }

    @Override
    public Class<? extends AiChatActuator> getActuator() {
        return delegate.getActuator();
    }

    @Override
    public BaseChatModel copy() {
        return new BudgetedChatModel(configured(), state, phase);
    }

    @Override
    public BaseChatModel withJsonMode() {
        return new BudgetedChatModel(configured().withJsonMode(), state, phase);
    }
}
