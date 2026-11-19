package org.salt.regnexe.agent.core;

import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.Test;
import org.salt.jlangchain.ai.chat.strategy.AiChatActuator;
import org.salt.jlangchain.ai.common.param.AiChatInput;
import org.salt.jlangchain.ai.common.param.AiTokenUsage;
import org.salt.jlangchain.core.llm.BaseChatModel;
import org.salt.jlangchain.core.agent.AgentTokenUsageEvent;
import org.salt.jlangchain.core.agent.memory.PeriodicSummaryContext.CompactionResult;
import org.salt.jlangchain.core.message.AIMessage;
import org.salt.jlangchain.utils.JsonUtil;
import org.salt.regnexe.agent.core.event.AgentEvent;
import org.salt.regnexe.agent.core.event.AgentEventListener;
import org.salt.regnexe.agent.core.event.EventType;
import org.salt.regnexe.agent.core.event.TokenAggregatingEventListener;
import org.salt.regnexe.agent.core.task.state.ExecutionBudget;
import org.salt.regnexe.agent.core.task.state.TaskExecutionState;
import org.salt.regnexe.agent.core.task.state.TaskRequest;
import org.salt.regnexe.agent.core.task.worker.BudgetedChatModel;
import static org.junit.Assert.*;

public class SummaryObservationTest {
    private static final class Model extends BaseChatModel {
        int calls;
        boolean usage = true;
        boolean fail;
        @Override public AIMessage invoke(Object input) {
            calls++;
            if (fail) throw new IllegalStateException("controlled failure");
            var message = AIMessage.builder().content("summary").build();
            if (usage) {
                var tokens = AiTokenUsage.empty();
                tokens.setPromptTokens(100);
                tokens.setCompletionTokens(20);
                tokens.setTotalTokens(120);
                message.setResponseMetadata(Map.of(AiTokenUsage.METADATA_KEY, tokens));
            }
            return message;
        }
        @Override public BaseChatModel copy() { return this; }
        @Override public void otherInformation(AiChatInput input) {}
        @Override public Class<? extends AiChatActuator> getActuator() { throw new AssertionError("No network"); }
    }

    private TaskExecutionState state() {
        var state = new TaskExecutionState();
        state.setTaskId("task");
        state.setRequest(new TaskRequest());
        return state;
    }

    @Test public void summaryIsCountedOnceWithItsOwnSpanAndParent() throws Exception {
        var state = state();
        var model = new Model();
        List<AgentEvent> events = new ArrayList<>();
        AgentEventListener listener = new TokenAggregatingEventListener(events::add);
        listener.dispatch(AgentEvent.of("task", 0, EventType.AGENT_STARTED, "start"));
        var executeUsage = AiTokenUsage.empty();
        executeUsage.setPromptTokens(50);
        executeUsage.setTotalTokens(50);
        executeUsage.setLlmCalls(1);
        listener.dispatch(AgentEvent.ofTokenUsage("task", 0,
                AgentTokenUsageEvent.builder().taskId("executor-context")
                        .deltaUsage(executeUsage).toolCalls(3).build()));
        try (var scope = BudgetedChatModel.scope(state, listener, "execute-parent")) {
            assertEquals("summary", BudgetedChatModel.wrap(model, state, "summary").invoke("history").getContent());
        }
        listener.dispatch(AgentEvent.of("task", 0, EventType.AGENT_COMPLETED, "done"));
        var started = events.stream().filter(e -> e.getType() == EventType.SUMMARY_LLM_RESPONDED).findFirst().orElseThrow();
        var usage = events.stream().filter(e -> e.getType() == EventType.TOKEN_USAGE && started.getSpanId().equals(e.getSpanId())).findFirst().orElseThrow();
        assertEquals("execute-parent", started.getParentSpanId());
        assertEquals(started.getSpanId(), usage.getSpanId());
        assertEquals(Integer.valueOf(1), state.getModelCallAttempts().get("summary"));
        var summary = events.stream().filter(e -> e.getType() == EventType.TASK_TOKEN_SUMMARY).findFirst().orElseThrow();
        var json = JsonUtil.objectMapper.readTree(summary.getText());
        assertEquals(170, json.path("total").path("total_tokens").asInt());
        assertEquals(3, json.path("total").path("tool_calls").asInt());
        assertEquals(2, json.path("total").path("llm_calls").asInt());
        assertTrue(json.path("usage_complete").asBoolean());
    }

    @Test public void missingUsageAndTransportFailureAreExplicit() throws Exception {
        for (boolean failure : List.of(false, true)) {
            var state = state();
            var model = new Model();
            model.usage = false;
            model.fail = failure;
            List<AgentEvent> events = new ArrayList<>();
            var listener = new TokenAggregatingEventListener(events::add);
            listener.dispatch(AgentEvent.of("task", 0, EventType.AGENT_STARTED, "start"));
            try (var scope = BudgetedChatModel.scope(state, listener, "parent")) {
                if (failure) assertThrows(IllegalStateException.class,
                        () -> BudgetedChatModel.wrap(model, state, "summary").invoke("history"));
                else BudgetedChatModel.wrap(model, state, "summary").invoke("history");
            }
            listener.dispatch(AgentEvent.of("task", 0, EventType.AGENT_COMPLETED, "done"));
            assertFalse(events.stream().anyMatch(e -> e.getType() == EventType.TOKEN_USAGE));
            var summary = events.stream().filter(e -> e.getType() == EventType.TASK_TOKEN_SUMMARY).findFirst().orElseThrow();
            var json = JsonUtil.objectMapper.readTree(summary.getText());
            assertFalse(json.path("usage_complete").asBoolean());
            assertEquals(1, json.path("missing_usage_calls").asInt());
        }
    }

    @Test public void rejectedBudgetDoesNotCreateModelSpanOrFakeUsage() {
        var state = state();
        var budget = new ExecutionBudget();
        budget.setMaxModelCalls(1);
        state.getRequest().setExecutionBudget(budget);
        state.setModelCallAttempts(new LinkedHashMap<>(Map.of("execute", 1)));
        var model = new Model();
        List<AgentEvent> events = new ArrayList<>();
        try (var scope = BudgetedChatModel.scope(state, events::add, "parent")) {
            assertThrows(BudgetedChatModel.LimitExceeded.class,
                    () -> BudgetedChatModel.wrap(model, state, "summary").invoke("history"));
        }
        assertTrue(events.isEmpty());
        assertEquals(0, model.calls);
    }
    @Test
    public void compactionDecisionUsesCurrentTaskAndDoesNotCountAsModelUsage() throws Exception {
        var state = state();
        var events = new ArrayList<AgentEvent>();
        var result = new CompactionResult(9000, 4500, 5, 4, true, "ADOPTED");
        try (var scope = BudgetedChatModel.scope(state, events::add, "execute-parent")) {
            BudgetedChatModel.reportCompaction(result);
        }
        BudgetedChatModel.reportCompaction(result);
        assertEquals(1, events.size());
        var event = events.get(0);
        assertEquals(EventType.CONTEXT_COMPACTED, event.getType());
        assertEquals(state.getTaskId(), event.getTaskId());
        assertEquals("execute-parent", event.getParentSpanId());
        var json = JsonUtil.objectMapper.readTree(event.getText());
        assertEquals(9000, json.path("before_tokens").asInt());
        assertTrue(json.path("adopted").asBoolean());
        assertTrue(state.getModelCallAttempts() == null || state.getModelCallAttempts().isEmpty());
    }

}
