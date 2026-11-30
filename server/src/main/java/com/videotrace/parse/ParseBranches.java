package com.videotrace.parse;

import jakarta.annotation.PreDestroy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
final class ParseBranches {
    private final ThreadPoolExecutor executor;
    private final Semaphore videos;

    ParseBranches(@Value("${videotrace.parse.workers:2}") int workers) {
        int threads = Math.multiplyExact(workers, 2);
        this.executor = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(threads), Thread.ofPlatform().daemon().name("parse-branch-", 0).factory());
        this.videos = new Semaphore(workers, true);
    }

    <A, V, R> R combine(Callable<A> audio, Callable<V> vision, BiFunction<A, V, R> merge) throws Exception {
        // Admit pairs together so concurrent jobs leave room for both branches of every active video.
        videos.acquire();
        try {
            var speech = submit(audio);
            var frames = submit(vision);
            // thenCombine waits for both branches even if one fails. Only then may the caller delete scratch files.
            return speech.thenCombine(frames, merge).join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof Exception cause) throw cause;
            if (failure.getCause() instanceof Error cause) throw cause;
            throw failure;
        } finally {
            videos.release();
        }
    }

    private <T> CompletableFuture<T> submit(Callable<T> action) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return action.call();
                } catch (Exception failure) {
                    throw new CompletionException(failure);
                }
            }, executor);
        } catch (RejectedExecutionException stopping) {
            // Shutdown can race the second submission; still join any admitted sibling.
            return CompletableFuture.failedFuture(stopping);
        }
    }

    @PreDestroy
    void shutdown() { executor.shutdown(); }
}
