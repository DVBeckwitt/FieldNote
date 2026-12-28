package com.fieldnote.app;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertTrue;

final class PausedEdits implements AutoCloseable {
    private final CountDownLatch resume = new CountDownLatch(1);
    private final FutureTask<Boolean> barrier = new FutureTask<>(() -> resume.await(25, TimeUnit.SECONDS));

    PausedEdits() { ProjectStore.EDITS.execute(barrier); }

    <T> FutureTask<T> afterSubmission(Callable<T> read) {
        FutureTask<T> result = new FutureTask<>(read);
        ProjectStore.EDITS.execute(result);
        return result;
    }

    @Override public void close() throws Exception {
        resume.countDown();
        assertTrue("Edit barrier did not time out", barrier.get(5, TimeUnit.SECONDS));
        awaitCompletion();
    }

    static void awaitCompletion() throws Exception {
        FutureTask<Void> done = new FutureTask<>(() -> null);
        ProjectStore.EDITS.execute(done);
        done.get(15, TimeUnit.SECONDS);
    }
}
