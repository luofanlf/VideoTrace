package com.videotrace.parse;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.ResponseFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@Component
class ReportChat {
    private final DeepSeekCalls calls;
    private final ChatClient client;

    ReportChat(DeepSeekSettings settings, DeepSeekCalls calls) {
        this.calls = calls;
        if (!settings.deepSeek() || !settings.configured()) {
            this.client = null;
            return;
        }
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        var transport = new JdkClientHttpRequestFactory(http);
        transport.setReadTimeout(Duration.ofSeconds(120));
        var api = OpenAiApi.builder().apiKey(settings.apiKey())
                .baseUrl(settings.endpoint("/").resolve(".").toString()).completionsPath("/chat/completions")
                .restClientBuilder(RestClient.builder().requestFactory(transport))
                .responseErrorHandler(new DefaultResponseErrorHandler()).build();
        var options = OpenAiChatOptions.builder().model("deepseek-flash").maxTokens(3500)
                .internalToolExecutionEnabled(false)
                .extraBody(Map.of("thinking", Map.of("type", "disabled")))
                .responseFormat(new ResponseFormat(ResponseFormat.Type.JSON_OBJECT, null)).build();
        // Each real HTTP attempt is charged and retried by DeepSeekCalls, including across MQ redelivery.
        var model = OpenAiChatModel.builder().openAiApi(api).defaultOptions(options)
                .retryTemplate(RetryTemplate.builder().maxAttempts(1).build()).build();
        this.client = ChatClient.create(model);
    }

    JsonNode ask(long taskId, long generation, String step, String system, String text, List<Media> images) throws Exception {
        if (client == null) throw new TranscriptionClient.Rejected("章节报告模型尚未配置");
        return calls.execute(taskId, generation, step, () -> askOnce(system, text, images));
    }

    DeepSeekCalls.Reply askOnce(String system, String text, List<Media> images) throws Exception {
        if (client == null) throw new TranscriptionClient.Rejected("章节报告模型尚未配置");
        var user = UserMessage.builder().text(text).media(images).build();
        var prompt = new Prompt(List.of(new SystemMessage(system), user));
        try {
            var response = client.prompt(prompt).call().chatResponse();
            if (response == null || response.getResult() == null)
                throw new TranscriptionClient.Rejected("章节模型返回空响应");
            var result = response.getResult();
            if (!"stop".equalsIgnoreCase(result.getMetadata().getFinishReason()))
                throw new TranscriptionClient.Rejected("章节模型响应未完整结束");
            String content = result.getOutput().getText();
            if (content == null || content.length() > 32_000)
                throw new TranscriptionClient.Rejected("章节模型响应无效或过长");
            // EmptyUsage reports zeros even when the provider omitted usage entirely.
            var nativeUsage = response.getMetadata().getUsage().getNativeUsage();
            if (nativeUsage instanceof OpenAiApi.Usage usage)
                return new DeepSeekCalls.Reply(200, content, "", usage.promptTokens(), usage.completionTokens());
            return new DeepSeekCalls.Reply(200, content, "");
        } catch (RestClientResponseException e) {
            var headers = e.getResponseHeaders();
            String after = headers == null ? null : headers.getFirst(HttpHeaders.RETRY_AFTER);
            return new DeepSeekCalls.Reply(e.getStatusCode().value(), "", after == null ? "" : after);
        } catch (ResourceAccessException e) {
            throw new IOException("章节模型连接失败", e);
        } catch (RestClientException e) {
            throw new TranscriptionClient.Rejected("无法解析章节模型响应");
        }
    }
}
