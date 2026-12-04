package com.videotrace.parse;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.videotrace.parse.agent.AgentOrchestrator;
import com.videotrace.parse.agent.AgentOutcome;
import com.videotrace.parse.agent.AgentRunStore;
import com.videotrace.parse.agent.AgentSettings;
import com.videotrace.parse.agent.AgentStatus;
import com.videotrace.parse.agent.AgentTrace;
import com.videotrace.parse.agent.EvidenceRef;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
class ConversationService {
    private static final Logger log = LoggerFactory.getLogger(ConversationService.class);
    record History(long conversationId, List<ConversationStore.Message> messages) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Answer(long conversationId, long messageId, String answer, List<QaService.Citation> citations,
                  QaService.Trace trace, AgentTrace agent) {}
    private record Saved(Answer answer, int videoTurn, int cursor) {}

    private final ConversationStore store;
    private final TimelineStore timeline;
    private final QaService qa;
    private final boolean includeHistory;
    private final boolean includePreviousEvidence;
    private final boolean includeSummary;
    private final ConversationSummary summaries;
    private final AgentSettings agentSettings;
    private final AgentOrchestrator agents;
    private final AgentRunStore agentRuns;
    private final TransactionTemplate write;

    ConversationService(ConversationStore store, TimelineStore timeline, QaService qa,
                        ConversationSummary summaries, PlatformTransactionManager transactions,
                        AgentSettings agentSettings, AgentOrchestrator agents, AgentRunStore agentRuns,
                        @Value("${videotrace.qa.include-history:true}") boolean includeHistory,
                        @Value("${videotrace.qa.include-previous-evidence:true}") boolean includePreviousEvidence,
                        @Value("${videotrace.qa.include-summary:true}") boolean includeSummary) {
        this.store = store;
        this.timeline = timeline;
        this.qa = qa;
        this.includeHistory = includeHistory;
        this.includePreviousEvidence = includePreviousEvidence;
        this.includeSummary = includeSummary;
        this.summaries = summaries;
        this.agentSettings = agentSettings;
        this.agents = agents;
        this.agentRuns = agentRuns;
        this.write = new TransactionTemplate(transactions);
        this.write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.write.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public History latest(TaskStore.Task task) {
        if (!store.published(task,false)) throw stale();
        var conversation = store.latest(task);
        return conversation == null ? null : new History(conversation.id(),store.recent(conversation.id(),50));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<ConversationStore.Session> sessions(TaskStore.Task task) {
        if (!store.published(task,false)) throw stale();
        return store.sessions(task);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ConversationStore.Session create(TaskStore.Task task) {
        if (!store.published(task,true)) throw stale();
        return store.create(task);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public History history(TaskStore.Task task, long id) {
        if (!store.published(task,false)) throw stale();
        if (store.find(task,id) == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND,"会话不存在");
        return new History(id,store.history(id));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public QaService.Answer single(TaskStore.Task task, String question) {
        if (!store.published(task,false)) throw stale();
        var answer = qa.ask(task,question,question,QaMemory.EMPTY);
        if (!store.published(task,true)) throw stale();
        return answer;
    }

    public Answer ask(TaskStore.Task task, Long requestedId, String question) {
        var saved = write.execute(status -> answer(task, requestedId, question));
        // Release the answer transaction (including its connection) before best-effort compaction.
        if (includeSummary && ConversationSummary.due(saved.videoTurn(), saved.cursor())) {
            try {
                summaries.refresh(task, saved.answer().conversationId());
            } catch (RuntimeException failure) {
                log.warn("会话 {} 摘要更新失败，后续轮次将重试", saved.answer().conversationId(), failure);
            }
        }
        return saved.answer();
    }

    private Saved answer(TaskStore.Task task, Long requestedId, String question) {
        var conversation = store.lock(task,requestedId);
        if (conversation == null || !store.published(task,false)) throw stale();
        var recent = store.recent(conversation.id(),4);
        int turn = recent.isEmpty() ? 1 : recent.getLast().turnNo() + 1;
        var notice = QaNotice.askedAbout(question,recent.isEmpty() ? null : recent.getLast().content());
        if (notice != null) {
            return save(task,conversation,turn,null,conversation.topicStartTurn(),question,qa.explainNotice(notice),null,null);
        }
        String previousSocial = recent.isEmpty() || recent.getLast().videoTurnNo() != null ? ""
                : recent.get(recent.size()-2).content();
        if (ChatIntent.isSocial(question,previousSocial)) {
            var answer = qa.chat(question,recentSocial(recent));
            return save(task,conversation,turn,null,conversation.topicStartTurn(),question,answer,null,null);
        }
        var messages = store.recentVideo(conversation.id(),4);
        QaService.ChatDecision decision = null;
        if (ChatIntent.needsSemanticCheck(question,!messages.isEmpty(),!previousSocial.isEmpty())) {
            decision = qa.decideChat(question,recentSocial(recent));
            if (decision.social() != null) {
                return save(task,conversation,turn,null,conversation.topicStartTurn(),question,decision.social(),null,null);
            }
        }
        int videoTurn = messages.isEmpty() ? 1 : messages.getLast().videoTurnNo() + 1;
        String previous = messages.isEmpty() ? "" : messages.get(messages.size()-2).content();
        boolean followUp = QuestionResolver.isFollowUp(question, previous);
        boolean earliest = followUp && QuestionResolver.refersToFirstTurn(question);
        int topicStart = videoTurn;
        if (followUp) {
            topicStart = conversation.topicStartTurn() == null ? store.restoreTopicStart(conversation.id(),videoTurn - 1)
                    : conversation.topicStartTurn();
        }
        if (earliest) previous = store.firstQuestion(conversation.id());
        String query = QuestionResolver.retrievalQuery(question,previous);
        var memory = QaMemory.EMPTY;
        if (followUp) {
            // An explicit return to the first topic may cross a later topic boundary.
            if (earliest && topicStart > 1) topicStart = videoTurn;
            List<TimelineEntry> evidence = List.of();
            if (includePreviousEvidence && topicStart < videoTurn) {
                var seqs = messages.getLast().citations().stream().map(QaService.Citation::seq).distinct().limit(3).toList();
                evidence = timeline.evidenceBySeq(task.id(),task.generation(),seqs);
            }
            var turns = includeHistory ? recentTopic(messages,topicStart) : List.<QaMemory.Message>of();
            String summary = includeSummary ? ConversationSummary.forTopic(conversation.summary(),topicStart,earliest) : "";
            memory = new QaMemory(summary, turns, evidence);
        }
        QaService.Answer answer;
        AgentTrace agentTrace = null;
        Long agentRunId = null;
        if (agentSettings.enabled() && "timeline".equals(task.pipeline())) {
            agentRunId = agentRuns.start(conversation.id(), task.id(), task.generation(), question);
            AgentOutcome outcome = null;
            try {
                outcome = agents.ask(task,question,query,memory);
            } catch (RuntimeException failure) {
                log.warn("Agent 执行失败，回退 one-shot RAG", failure);
            }
            if (outcome != null) {
                agentTrace = outcome.trace();
                if (!outcome.succeeded()) log.info("Agent 回退 one-shot：{}", outcome.reason());
            } else {
                agentTrace = new AgentTrace(AgentStatus.FAILED, 0, 0, 0, List.of());
            }
            if (!agentRuns.finish(agentRunId, agentTrace)) log.warn("Agent run {} 未能落库", agentRunId);
            if (outcome != null && outcome.succeeded()) {
                answer = new QaService.Answer(outcome.answer(), agentCitations(outcome.citations(), task.id()), null);
            } else {
                answer = decision == null ? qa.ask(task,question,query,memory)
                        : qa.askAfterRouting(task,question,query,memory,decision);
            }
        } else {
            answer = decision == null ? qa.ask(task,question,query,memory)
                    : qa.askAfterRouting(task,question,query,memory,decision);
        }
        return save(task,conversation,turn,videoTurn,topicStart,question,answer,agentTrace,agentRunId);
    }

    private static List<QaService.Citation> agentCitations(List<EvidenceRef> refs, long taskId) {
        return refs.stream().map(ref -> new QaService.Citation(ref.seq(), ref.startSeconds(), ref.endSeconds(),
                ref.frameIndex() == null ? null : "/api/parse-tasks/" + taskId + "/frames/" + ref.frameIndex())).toList();
    }

    private Saved save(TaskStore.Task task, ConversationStore.Conversation conversation, int turn, Integer videoTurn,
                       Integer topicStart, String question, QaService.Answer answer, AgentTrace agentTrace,
                       Long agentRunId) {
        // Fence publication for the commit after the model call: a republished task cannot inherit this turn.
        if (!store.published(task,true)) throw stale();
        long messageId = store.append(conversation.id(),turn,videoTurn,topicStart,question,answer);
        if (agentRunId != null && !agentRuns.linkMessage(agentRunId, messageId))
            log.warn("Agent run {} 未能关联回答 {}", agentRunId, messageId);
        return new Saved(new Answer(conversation.id(),messageId,answer.answer(),answer.citations(),answer.trace(),agentTrace),
                videoTurn == null ? 0 : videoTurn, conversation.summaryThroughTurn());
    }

    private List<QaMemory.Message> recentSocial(List<ConversationStore.Message> messages) {
        if (!includeHistory) return List.of();
        int start = messages.size();
        while (start > 0 && messages.get(start-1).videoTurnNo() == null) start--;
        return dialogue(messages.subList(start,messages.size()));
    }

    private static List<QaMemory.Message> recentTopic(List<ConversationStore.Message> messages, int topicStart) {
        return dialogue(messages.stream().filter(m -> m.videoTurnNo() >= topicStart).toList());
    }

    private static List<QaMemory.Message> dialogue(List<ConversationStore.Message> messages) {
        return messages.stream().map(m -> new QaMemory.Message(m.role(),m.content())).toList();
    }

    private static ResponseStatusException stale() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"当前任务或解析版本与会话不匹配，请重新打开视频");
    }
}
