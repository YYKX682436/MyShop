package com.myshop.backup;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** Drain admitted requests and queued work before touching either live store. */
@Aspect
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RestoreTraffic {
    private static int active;
    private static boolean closed;

    static synchronized boolean enter() {
        if (closed) return false;
        active++;
        return true;
    }
    static synchronized void leave() {
        if (--active == 0) RestoreTraffic.class.notifyAll();
    }
    static synchronized void drain() throws InterruptedException, java.io.IOException {
        closed = true;
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(2);
        while (active != 0) {
            long left = deadline - System.nanoTime();
            if (left <= 0) throw new java.io.IOException("等待在途请求和后台任务结束超时");
            java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(RestoreTraffic.class, left);
        }
    }
    static synchronized void reopen() { closed = false; }

    @Around("@annotation(org.springframework.scheduling.annotation.Scheduled) || @annotation(org.springframework.scheduling.annotation.Async)")
    public Object scheduled(ProceedingJoinPoint call) throws Throwable {
        if (!enter()) return null;
        try { return call.proceed(); }
        finally { leave(); }
    }

    // Reserve on submission, including time spent waiting in a worker queue.
    public static Executor tracked(Executor executor) {
        return task -> {
            synchronized (RestoreTraffic.class) {
                if (closed && active == 0) throw new RejectedExecutionException("还原维护中");
                active++;
            }
            try {
                executor.execute(() -> {
                    try { task.run(); }
                    finally { leave(); }
                });
            } catch (RuntimeException failure) { leave(); throw failure; }
        };
    }
}
