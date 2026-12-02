package local.bankscriptrepair.ngwi.worker.transport;

import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.INTERRUPTED;
import static local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code.IO_ERROR;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.time.Duration;

import local.bankscriptrepair.ngwi.worker.transport.WorkerTransportException.Code;

/** Deadline-aware streams for the codec. One thread owns the channel and selector. */
final class SocketIo {
    private final SocketChannel channel;
    private final Selector selector;
    private WorkerTransportException failure;

    SocketIo(SocketChannel channel, Selector selector) {
        this.channel = channel;
        this.selector = selector;
    }

    WorkerTransportException failure() {
        return failure;
    }

    InputStream input(Deadline deadline) {
        return new InputStream() {
            private final byte[] single = new byte[1];

            @Override
            public int read() throws IOException {
                return read(single, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(single[0]);
            }

            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException {
                ByteBuffer buffer = ByteBuffer.wrap(bytes, offset, length);
                if (!buffer.hasRemaining()) {
                    return 0;
                }
                try {
                    for (;;) {
                        deadline.remainingNanos();
                        int count = channel.read(buffer);
                        if (count != 0) {
                            return count;
                        }
                        deadline.await(channel, selector, SelectionKey.OP_READ);
                    }
                } catch (IOException error) {
                    throw remember(error);
                }
            }
        };
    }

    OutputStream output(Deadline deadline) {
        return new OutputStream() {
            private final byte[] single = new byte[1];

            @Override
            public void write(int value) throws IOException {
                single[0] = (byte) value;
                write(single, 0, 1);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                ByteBuffer buffer = ByteBuffer.wrap(bytes, offset, length);
                try {
                    while (buffer.hasRemaining()) {
                        deadline.remainingNanos();
                        if (channel.write(buffer) == 0) {
                            deadline.await(channel, selector, SelectionKey.OP_WRITE);
                        }
                    }
                } catch (IOException error) {
                    throw remember(error);
                }
            }
        };
    }

    // WorkerProtocol sanitizes stream exceptions. Retain only the safe transport code for that read or write.
    private WorkerTransportException remember(IOException error) {
        failure = error instanceof WorkerTransportException transportError
                ? transportError : new WorkerTransportException(IO_ERROR);
        return failure;
    }

    static final class Deadline {
        private final long endNanos;
        private final Code timeoutCode;

        Deadline(Duration timeout, Code timeoutCode) {
            endNanos = System.nanoTime() + timeout.toNanos();
            this.timeoutCode = timeoutCode;
        }

        long remainingNanos() throws WorkerTransportException {
            if (Thread.currentThread().isInterrupted()) {
                throw new WorkerTransportException(INTERRUPTED);
            }
            long remaining = endNanos - System.nanoTime();
            if (remaining <= 0) {
                throw new WorkerTransportException(timeoutCode);
            }
            return remaining;
        }

        void await(SelectableChannel channel, Selector selector, int operation) throws IOException {
            channel.register(selector, operation);
            while (selector.select(Math.ceilDiv(remainingNanos(), 1_000_000)) == 0) {
                // Recheck the same deadline after a wakeup without readiness.
            }
            selector.selectedKeys().clear();
        }
    }
}
