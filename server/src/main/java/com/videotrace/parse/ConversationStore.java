package com.videotrace.parse;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.videotrace.parse.agent.AgentTrace;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

@Repository
class ConversationStore {
    record Conversation(long id, String summary, int summaryThroughTurn, Integer topicStartTurn) {}
    record Session(long conversationId, String title, String updatedAt) {}
    record Turn(int number, String question, String answer) {}
    private record Question(int number, String content, String previous) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Message(long id, int turnNo, String role, String content, List<QaService.Citation> citations,
                   @JsonIgnore Integer videoTurnNo, AgentTrace agent) {}

    private final JdbcTemplate db;
    private final ObjectMapper json;

    ConversationStore(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    boolean published(TaskStore.Task task, boolean lock) {
        return published(task, lock ? " FOR SHARE" : "");
    }

    boolean publishedForSummary(TaskStore.Task task) {
        return published(task, " FOR SHARE SKIP LOCKED");
    }

    private boolean published(TaskStore.Task task, String lockingClause) {
        var matches = db.queryForList("""
                SELECT id FROM parse_task WHERE id=? AND generation=? AND status='SUCCEEDED'
                AND pipeline='timeline' AND chapter_count>0 AND (results_expires_at IS NULL OR results_expires_at>NOW(6))
                """ + lockingClause, Long.class, task.id(), task.generation());
        return !matches.isEmpty();
    }

    Conversation latest(TaskStore.Task task) {
        return conversation(task, null, "");
    }

    List<Session> sessions(TaskStore.Task task) {
        return db.query("""
                SELECT c.id,COALESCE(LEFT(m.content,60),'新对话'),c.updated_at
                FROM qa_conversation c LEFT JOIN qa_message m
                  ON m.conversation_id=c.id AND m.turn_no=1 AND m.role='USER'
                WHERE c.task_id=? AND c.generation=? ORDER BY c.updated_at DESC,c.id DESC
                """, this::session, task.id(), task.generation());
    }

    Session create(TaskStore.Task task) {
        var key = new GeneratedKeyHolder();
        db.update(connection -> {
            var insert = connection.prepareStatement(
                    "INSERT INTO qa_conversation(task_id,generation,default_session) VALUES(?,?,NULL)",
                    Statement.RETURN_GENERATED_KEYS);
            insert.setLong(1,task.id());
            insert.setLong(2,task.generation());
            return insert;
        }, key);
        return db.queryForObject("SELECT id,'新对话',updated_at FROM qa_conversation WHERE id=?",
                this::session, key.getKey().longValue());
    }

    private Session session(ResultSet rs, int row) throws SQLException {
        return new Session(rs.getLong(1),rs.getString(2),rs.getTimestamp(3).toInstant().toString());
    }

    Conversation find(TaskStore.Task task, long id) {
        return conversation(task, id, "");
    }

    // Only legacy, ID-less requests may create the unique default session lazily.
    Conversation lock(TaskStore.Task task, Long requestedId) {
        var current = conversation(task, requestedId, " FOR UPDATE");
        if (requestedId != null || current != null) return current;
        db.update("""
                INSERT INTO qa_conversation(task_id,generation)
                SELECT id,generation FROM parse_task WHERE id=? AND generation=? AND status='SUCCEEDED'
                AND pipeline='timeline' AND chapter_count>0 AND (results_expires_at IS NULL OR results_expires_at>NOW(6))
                ON DUPLICATE KEY UPDATE id=qa_conversation.id
                """, task.id(), task.generation());
        return conversation(task, null, " FOR UPDATE");
    }

    Conversation lockForSummary(TaskStore.Task task, long id) {
        return conversation(task, id, " FOR UPDATE SKIP LOCKED");
    }

    private Conversation conversation(TaskStore.Task task, Long id, String lock) {
        String session = id == null ? " AND default_session=1" : " AND id=?";
        Object[] args = id == null ? new Object[]{task.id(),task.generation()} : new Object[]{task.id(),task.generation(),id};
        return db.query("""
                SELECT id,summary,summary_through_turn,topic_start_turn FROM qa_conversation WHERE task_id=? AND generation=?
                """ + session + lock, rs -> rs.next()
                ? new Conversation(rs.getLong(1),rs.getString(2),rs.getInt(3),rs.getObject(4,Integer.class))
                : null, args);
    }

    String firstQuestion(long id) {
        return db.queryForObject("SELECT content FROM qa_message WHERE conversation_id=? AND video_turn_no=1 AND role='USER'",
                String.class,id);
    }

    // V6 conversations acquire their scope on the first successful turn after migration.
    int restoreTopicStart(long id, int previousTurn) {
        int before = previousTurn + 1;
        while (before > 1) {
            var questions = db.query("""
                    SELECT m.video_turn_no,m.content,p.content FROM qa_message m
                    LEFT JOIN qa_message p ON p.conversation_id=m.conversation_id AND p.video_turn_no=m.video_turn_no-1 AND p.role='USER'
                    WHERE m.conversation_id=? AND m.role='USER' AND m.video_turn_no<? ORDER BY m.video_turn_no DESC LIMIT 32
                    """, (rs,n) -> new Question(rs.getInt(1),rs.getString(2),rs.getString(3)), id,before);
            if (questions.isEmpty()) break;
            for (var q : questions) if (!QuestionResolver.isFollowUp(q.content(),q.previous())) return q.number();
            before = questions.getLast().number();
        }
        return 1;
    }

    List<Turn> excerpts(long id, int through, int topicStart) {
        return db.query("""
                SELECT q.video_turn_no,LEFT(q.content,500),LEFT(a.content,500) FROM qa_message q
                JOIN qa_message a ON a.conversation_id=q.conversation_id AND a.turn_no=q.turn_no AND a.role='ASSISTANT'
                WHERE q.conversation_id=? AND q.role='USER' AND q.video_turn_no IN (1,?,?,?,?) ORDER BY q.video_turn_no
                """, (rs,n) -> new Turn(rs.getInt(1),rs.getString(2),rs.getString(3)),
                id,(through+1)/2,through-1,through,Math.min(through,topicStart));
    }

    int lastVideoTurn(long id) {
        return db.queryForObject("SELECT COALESCE(MAX(video_turn_no),0) FROM qa_message WHERE conversation_id=?", Integer.class,id);
    }

    void saveSummary(TaskStore.Task task, long id, int before, int through, String summary) {
        db.update("""
                UPDATE qa_conversation SET summary=?,summary_through_turn=?
                WHERE id=? AND task_id=? AND generation=? AND summary_through_turn=?
                """,summary,through,id,task.id(),task.generation(),before);
    }

    List<Message> recent(long conversation, int limit) {
        return recent(conversation, limit, false);
    }

    List<Message> recentVideo(long conversation, int limit) {
        return recent(conversation, limit, true);
    }

    private List<Message> recent(long conversation, int limit, boolean videoOnly) {
        String order = videoOnly ? " AND m.video_turn_no IS NOT NULL ORDER BY m.video_turn_no DESC,m.role DESC LIMIT ?"
                : " ORDER BY m.turn_no DESC,m.role DESC LIMIT ?";
        var newestFirst = db.query("""
                SELECT m.id,m.turn_no,m.role,m.content,m.citations,m.video_turn_no,
                  (SELECT r.trace_json FROM qa_agent_run r WHERE r.message_id=m.id ORDER BY r.id DESC LIMIT 1) AS agent_trace
                FROM qa_message m WHERE m.conversation_id=?
                """ + order,this::message,conversation,limit);
        return List.copyOf(newestFirst.reversed());
    }

    List<Message> history(long id) {
        return db.query("""
                SELECT m.id,m.turn_no,m.role,m.content,m.citations,m.video_turn_no,
                  (SELECT r.trace_json FROM qa_agent_run r WHERE r.message_id=m.id ORDER BY r.id DESC LIMIT 1) AS agent_trace
                FROM qa_message m WHERE m.conversation_id=? ORDER BY m.turn_no,m.role
                """,this::message,id);
    }

    private Message message(ResultSet rs, int row) throws SQLException {
        String stored = rs.getString(5);
        try {
            List<QaService.Citation> citations = stored == null ? List.of()
                    : json.readValue(stored, new TypeReference<List<QaService.Citation>>() {});
            String trace = rs.getString(7);
            AgentTrace agent = trace == null ? null : json.readValue(trace, AgentTrace.class);
            return new Message(rs.getLong(1),rs.getInt(2),rs.getString(3),rs.getString(4),citations,
                    rs.getObject(6,Integer.class),agent);
        } catch (JsonProcessingException malformed) {
            throw new SQLException("会话引用或 Agent trace 格式无效", malformed);
        }
    }

    long append(long conversation, int turn, Integer videoTurn, Integer topicStart, String question, QaService.Answer answer) {
        String citations;
        try { citations = json.writeValueAsString(answer.citations()); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("无法保存回答引用", invalid); }
        db.update("""
                INSERT INTO qa_message(conversation_id,turn_no,video_turn_no,role,content,citations) VALUES
                (?,?,?,'USER',?,NULL),(?,?,?,'ASSISTANT',?,?)
                """, conversation,turn,videoTurn,question, conversation,turn,videoTurn,answer.answer(),citations);
        db.update("UPDATE qa_conversation SET topic_start_turn=?,updated_at=CURRENT_TIMESTAMP(6) WHERE id=?",topicStart,conversation);
        return db.queryForObject("SELECT id FROM qa_message WHERE conversation_id=? AND turn_no=? AND role='ASSISTANT'",
                Long.class, conversation,turn);
    }
}
