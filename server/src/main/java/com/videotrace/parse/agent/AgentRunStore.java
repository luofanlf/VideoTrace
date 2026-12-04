package com.videotrace.parse.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Statement;
import java.util.List;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

/** Persists the bounded run and its trace next to the conversation turn. */
@Repository
public class AgentRunStore {
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public AgentRunStore(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    public long start(long conversationId, long taskId, long generation, String question) {
        var key = new GeneratedKeyHolder();
        db.update(connection -> {
            var insert = connection.prepareStatement("""
                    INSERT INTO qa_agent_run(conversation_id,task_id,generation,question,status)
                    VALUES(?,?,?,?,'RUNNING')
                    """, Statement.RETURN_GENERATED_KEYS);
            insert.setLong(1, conversationId);
            insert.setLong(2, taskId);
            insert.setLong(3, generation);
            insert.setString(4, question);
            return insert;
        }, key);
        return key.getKey().longValue();
    }

    public boolean finish(long id, AgentTrace trace) {
        Integer prompt = tokens(trace.steps(), AgentStep::promptTokens);
        Integer completion = tokens(trace.steps(), AgentStep::completionTokens);
        String body;
        try {
            body = json.writeValueAsString(trace);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("无法保存 Agent trace", invalid);
        }
        return db.update("""
                UPDATE qa_agent_run SET status=?,iterations=?,tool_calls=?,prompt_tokens=?,completion_tokens=?,
                    elapsed_ms=?,trace_json=? WHERE id=? AND status='RUNNING'
                """, trace.status().name(), trace.iterations(), trace.toolCalls(), prompt, completion,
                (int) Math.min(Integer.MAX_VALUE, trace.elapsedMs()), body, id) == 1;
    }

    public boolean linkMessage(long id, long messageId) {
        return db.update("UPDATE qa_agent_run SET message_id=? WHERE id=?", messageId, id) == 1;
    }

    private static Integer tokens(List<AgentStep> steps, Function<AgentStep, Integer> reader) {
        int total = 0;
        int seen = 0;
        for (var step : steps) {
            Integer value = reader.apply(step);
            if (value == null) continue;
            total += value;
            seen++;
        }
        return seen == 0 ? null : total;
    }
}
