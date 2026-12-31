package com.termux.terminal;

import org.junit.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ByteQueueTest {

    private static final long WAIT_TIMEOUT_MS = 5_000;

    @Test
    public void interruptedReadReturnsAndPreservesInterrupt() throws InterruptedException {
        ByteQueue queue = new ByteQueue(1);
        AtomicInteger result = new AtomicInteger(Integer.MIN_VALUE);
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread reader = new Thread(() -> {
            result.set(queue.read(new byte[1], true));
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        reader.setDaemon(true);
        reader.start();
        try {
            awaitWaiting(reader);
            reader.interrupt();
            reader.join(WAIT_TIMEOUT_MS);

            assertFalse("reader did not exit", reader.isAlive());
            assertEquals(-1, result.get());
            assertTrue(interrupted.get());
        } finally {
            queue.close();
            reader.join(WAIT_TIMEOUT_MS);
        }
    }

    @Test
    public void interruptedWriteReturnsAndPreservesQueuedBytes() throws InterruptedException {
        ByteQueue queue = new ByteQueue(1);
        assertTrue(queue.tryWrite(new byte[]{7}, 0, 1));
        AtomicBoolean result = new AtomicBoolean(true);
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread writer = new Thread(() -> {
            result.set(queue.write(new byte[]{9}, 0, 1));
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        writer.setDaemon(true);
        writer.start();
        try {
            awaitWaiting(writer);
            writer.interrupt();
            writer.join(WAIT_TIMEOUT_MS);

            assertFalse("writer did not exit", writer.isAlive());
            assertFalse(result.get());
            assertTrue(interrupted.get());
            byte[] output = new byte[1];
            assertEquals(1, queue.read(output, false));
            assertEquals((byte) 7, output[0]);
            assertEquals(0, queue.read(output, false));
        } finally {
            queue.close();
            writer.join(WAIT_TIMEOUT_MS);
        }
    }

    @Test
    public void interruptedPartialWriteAfterDrainKeepsWrittenPrefixQueued() throws InterruptedException {
        ByteQueue queue = new ByteQueue(2);
        assertTrue(queue.tryWrite(new byte[]{7, 8}, 0, 2));
        AtomicBoolean result = new AtomicBoolean(true);
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread writer = new Thread(() -> {
            result.set(queue.write(new byte[]{9, 11, 13, 15}, 0, 4));
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        writer.setDaemon(true);
        writer.start();
        try {
            awaitWaiting(writer);
            byte[] consumed = new byte[2];
            assertEquals(2, queue.read(consumed, false));
            assertArrayEquals(new byte[]{7, 8}, consumed);
            awaitWaiting(writer);
            writer.interrupt();
            writer.join(WAIT_TIMEOUT_MS);

            assertFalse("writer did not exit", writer.isAlive());
            assertFalse(result.get());
            assertTrue(interrupted.get());
            byte[] output = new byte[2];
            assertEquals(2, queue.read(output, false));
            assertArrayEquals(new byte[]{9, 11}, output);
            assertEquals(0, queue.read(output, false));
        } finally {
            queue.close();
            writer.join(WAIT_TIMEOUT_MS);
        }
    }

    private static void awaitWaiting(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_TIMEOUT_MS);
        while (thread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        assertEquals("thread did not block", Thread.State.WAITING, thread.getState());
    }
}
