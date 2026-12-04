package com.videotrace.parse.agent;

import java.util.List;

/**
 * One JSON-mode chat completion used by the Plan step. The adapter is responsible for the
 * existing model configuration, admission token and HTTP error mapping.
 */
public interface AgentModel {
    Reply complete(String system, String user);

    /** Visual Plan calls override this; scripted tests can keep the two-argument method. */
    default Reply complete(String system, String user, List<AgentFrame> frames) {
        return complete(system, user);
    }

    record Reply(int status, String body, Integer promptTokens, Integer completionTokens) {}

    /** Recoverable model failure: the orchestrator falls back instead of retrying in-loop. */
    class Unavailable extends RuntimeException {
        public Unavailable(String message) {
            super(message);
        }

        public Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
