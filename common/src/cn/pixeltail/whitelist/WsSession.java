package cn.pixeltail.whitelist;

import cn.pixeltail.whitelist.WsFrames.Frame;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Exactly one writer per active socket. Enqueuing an event never waits on network I/O. */
final class WsSession {
    static final long DRAIN_MILLIS = 750;
    private static final int MAX_PENDING = 128;
    private static final int MAX_PENDING_BYTES = 2 * 1024 * 1024;
    private static final long PING_INTERVAL = TimeUnit.SECONDS.toNanos(15);
    private static final long PONG_TIMEOUT = TimeUnit.SECONDS.toNanos(15);
    private final Socket socket;
    private final OutputStream output;
    private final Executor writers;
    private final long eventCursor;
    private final ArrayDeque<Frame> pending = new ArrayDeque<>();
    private final CompletableFuture<Void> sentClose = new CompletableFuture<>();
    final CompletableFuture<Void> disconnected = new CompletableFuture<>();
    private int pendingBytes;
    private boolean upgraded;
    private boolean greeted;
    private boolean sending;
    private boolean ending;
    private boolean abort;
    private byte[] challenge;
    private long pingAt = System.nanoTime();

    WsSession(Socket socket, OutputStream output, Executor writers, long cursor) {
        this.socket = socket;
        this.output = output;
        this.writers = writers;
        eventCursor = cursor;
    }

    synchronized void upgraded() {
        upgraded = true;
        schedule();
    }

    synchronized void welcome(JsonObject hello) {
        if (greeted) {
            return;
        }
        if (eventCursor >= 0) {
            // The roster may already include subsequent queued events. This cursor
            // lets the receiver record those events without reapplying their deltas.
            hello.addProperty("event_cursor", eventCursor);
        }
        byte[] bytes = hello.toString().getBytes(StandardCharsets.UTF_8);
        greeted = true;
        pending.addFirst(Frame.text(bytes));
        pendingBytes += bytes.length;
        schedule();
    }

    synchronized void push(Frame frame) {
        if (ending) {
            return;
        }
        if (pending.size() >= MAX_PENDING || frame.payload().length > MAX_PENDING_BYTES - pendingBytes) {
            // Reconnect for an authoritative snapshot. The independent maintenance
            // thread closes slow sockets even if their writer is blocked.
            ending = abort = true;
            return;
        }
        ending = frame.opcode() == WsFrames.CLOSE;
        pending.addLast(frame);
        pendingBytes += frame.payload().length;
        schedule();
    }

    private void schedule() {
        if (!upgraded || !greeted || sending || pending.isEmpty() || abort) {
            return;
        }
        sending = true;
        try {
            writers.execute(this::drain);
        } catch (RejectedExecutionException shuttingDown) {
            ending = abort = true;
        }
    }

    private void drain() {
        try {
            while (true) {
                Frame next;
                synchronized (this) {
                    next = pending.pollFirst();
                    if (next == null || abort) {
                        sending = false;
                        return;
                    }
                    pendingBytes -= next.payload().length;
                }
                next.write(output);
                if (next.opcode() == WsFrames.CLOSE) {
                    socket.shutdownOutput();
                    sentClose.complete(null);
                    return;
                }
            }
        } catch (IOException broken) {
            close();
        }
    }

    synchronized boolean canReceive() {
        return !ending && !socket.isClosed();
    }

    synchronized void pong(byte[] data) {
        if (Arrays.equals(challenge, data)) {
            challenge = null;
        }
    }

    /** Run off the game thread. Only the pong to our current challenge counts. */
    void maintain(long now) {
        synchronized (this) {
            if (!abort) {
                if (!greeted || ending) {
                    return;
                }
                if (challenge == null) {
                    if (now - pingAt >= PING_INTERVAL) {
                        pingAt = now;
                        challenge = ByteBuffer.allocate(Long.BYTES).putLong(now).array();
                        push(new Frame(WsFrames.PING, challenge));
                    }
                    return;
                }
                if (now - pingAt < PONG_TIMEOUT) {
                    return;
                }
            }
        }
        close();
    }

    /** Respond to a peer close or a protocol error before releasing the reader's socket. */
    void replyClose(Frame frame) {
        push(frame);
        try {
            sentClose.get(DRAIN_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException unavailable) {
            // Reader cleanup owns the socket after this deadline.
        }
    }

    void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // The transport may have been reset by the peer.
        } finally {
            sentClose.complete(null);
            disconnected.complete(null);
        }
    }
}
