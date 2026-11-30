package com.videotrace.parse;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.apache.rocketmq.client.Validators;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class ParseQueue {
    private static final Logger log = LoggerFactory.getLogger(ParseQueue.class);
    private final TaskStore store;
    private final ParseWorker worker;
    private final String nameserver;
    private final String version;
    private final String topic;
    private final String group;
    private final int workers;
    private final boolean configured;
    private final ScheduledExecutorService dispatch = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("parse-mq-dispatch").factory());
    private volatile DefaultMQProducer producer;
    private DefaultMQPushConsumer consumer;
    private long lastWarning;

    ParseQueue(TaskStore store, ParseWorker worker,
               @Value("${videotrace.parse.nameserver:127.0.0.1:29876}") String nameserver,
               @Value("${videotrace.parse.topic:VideoTraceParse}") String topic,
               @Value("${videotrace.parse.consumer-group:VideoTraceParseWorkers}") String group,
               @Value("${videotrace.parse.workers:2}") int workers,
               DeepSeekSettings settings) throws MQClientException {
        this.store = store;
        this.worker = worker;
        this.nameserver = nameserver;
        this.version = settings.version();
        this.configured = settings.configured();
        this.topic = versionedName(topic, version);
        this.group = versionedName(group, version);
        Validators.checkTopic(this.topic);
        Validators.checkGroup(this.group);
        this.workers = workers;
    }

    static String versionedName(String prefix, String version) {
        return prefix + "_" + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(version.getBytes(StandardCharsets.UTF_8));
    }

    @PostConstruct
    void start() {
        if (!configured) return;
        dispatch.scheduleWithFixedDelay(this::pump, 0, 500, TimeUnit.MILLISECONDS);
    }

    private void pump() {
        try {
            connect();
            for (long id : store.pendingDispatch(version)) {
                if (Thread.currentThread().isInterrupted()) return;
                send(id);
                store.dispatched(id);
            }
        } catch (Exception error) {
            if (System.nanoTime() - lastWarning > TimeUnit.SECONDS.toNanos(15) || lastWarning == 0) {
                log.warn("解析消息队列暂不可用，保留待投递任务", error);
                lastWarning = System.nanoTime();
            }
        }
    }

    private synchronized void connect() throws Exception {
        if (dispatch.isShutdown()) throw new InterruptedException();
        if (producer == null) {
            var candidate = new DefaultMQProducer("VideoTraceParsePublisher");
            candidate.setNamesrvAddr(nameserver);
            candidate.setRetryTimesWhenSendFailed(0);
            try {
                candidate.start();
                producer = candidate;
            } catch (Exception unavailable) {
                candidate.shutdown();
                throw unavailable;
            }
        }
        if (consumer == null) {
            var candidate = new DefaultMQPushConsumer(group);
            candidate.setNamesrvAddr(nameserver);
            candidate.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
            candidate.setConsumeThreadMax(workers);
            candidate.setConsumeThreadMin(workers);
            candidate.setConsumeMessageBatchMaxSize(1);
            candidate.setPullBatchSize(4);
            candidate.setPullThresholdForQueue(16);
            candidate.setMaxReconsumeTimes(12);
            try {
                candidate.subscribe(topic, "*");
                candidate.registerMessageListener((MessageListenerConcurrently) (messages, context) -> {
                    for (MessageExt message : messages) {
                        long id;
                        try {
                            id = Long.parseLong(new String(message.getBody(), StandardCharsets.US_ASCII));
                        } catch (NumberFormatException malformed) {
                            log.error("忽略格式错误的解析任务消息 {}", message.getMsgId());
                            continue;
                        }
                        try {
                            consume(id);
                        } catch (Exception failure) {
                            log.warn("解析任务 {} 等待重新投递: {}", id, failure.toString());
                            return ConsumeConcurrentlyStatus.RECONSUME_LATER;
                        }
                    }
                    return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
                });
                candidate.start();
                consumer = candidate;
            } catch (Exception unavailable) {
                candidate.shutdown();
                throw unavailable;
            }
        }
    }

    void consume(long taskId) throws Exception {
        // A stale or misrouted message must never run a different parser implementation.
        // The owning version can redispatch the task from its durable outbox.
        TaskStore.Work task = store.work(taskId);
        if (task != null && version.equals(task.version())) worker.execute(taskId);
    }

    public void send(long taskId) throws Exception {
        DefaultMQProducer active = producer;
        if (active == null) throw new IllegalStateException("RocketMQ 生产者尚未就绪");
        String key = Long.toString(taskId);
        var result = active.send(new Message(topic, null, key, key.getBytes(StandardCharsets.US_ASCII)));
        if (result.getSendStatus() != SendStatus.SEND_OK) {
            throw new IllegalStateException("RocketMQ 消息未确认: " + result.getSendStatus());
        }
    }

    @PreDestroy
    void stop() {
        dispatch.shutdownNow();
        synchronized (this) {
            if (consumer != null) consumer.shutdown();
            if (producer != null) producer.shutdown();
        }
    }
}
