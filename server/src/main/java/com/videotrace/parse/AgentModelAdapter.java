package com.videotrace.parse;

import com.videotrace.parse.agent.AgentFrame;
import com.videotrace.parse.agent.AgentModel;
import java.util.List;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Component;
import org.springframework.util.MimeTypeUtils;

/** Connects the agent's Plan calls to the existing chat client and admission token. */
@Component
class AgentModelAdapter implements AgentModel {
    private final DeepSeekChat chat;
    private final ParseLimits limits;

    AgentModelAdapter(DeepSeekChat chat, ParseLimits limits) {
        this.chat = chat;
        this.limits = limits;
    }

    @Override
    public Reply complete(String system, String user) {
        return complete(system, user, List.of());
    }

    @Override
    public Reply complete(String system, String user, List<AgentFrame> frames) {
        long wait;
        try {
            wait = limits.qaWaitMillis();
        } catch (RuntimeException unavailable) {
            throw new Unavailable("问答限流暂不可用", unavailable);
        }
        if (wait > 0) {
            if (wait > 3_000) throw new Unavailable("问答请求过于频繁，请稍后重试");
            try {
                Thread.sleep(wait);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new Unavailable("问答模型调用被中断", interrupted);
            }
        }
        try {
            var images = frames == null ? List.<Media>of() : frames.stream()
                    .map(frame -> new Media(MimeTypeUtils.IMAGE_JPEG, new ByteArrayResource(frame.jpeg())))
                    .toList();
            var reply = chat.askOnce(system, user, images);
            if (reply.status() < 200 || reply.status() >= 300)
                throw new Unavailable("问答模型返回 HTTP " + reply.status());
            if (reply.body() == null || reply.body().isBlank())
                throw new Unavailable("问答模型返回空响应");
            return new Reply(reply.status(), reply.body(), reply.promptTokens(), reply.completionTokens());
        } catch (Unavailable rejected) {
            throw rejected;
        } catch (Exception unavailable) {
            throw new Unavailable("问答模型调用失败", unavailable);
        }
    }
}
