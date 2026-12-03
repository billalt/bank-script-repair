package local.bankscriptrepair.ngwi.supervision;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/** Loopback-only test proxy that disconnects after reading a server reply but before forwarding it. */
final class RedisReplyDropper implements AutoCloseable {
    private final InetAddress loopback = InetAddress.getByName("127.0.0.1");
    private final ServerSocket listener = new ServerSocket(0, 8, loopback);
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final AtomicReference<CountDownLatch> dropNext = new AtomicReference<>();
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();

    RedisReplyDropper(int redisPort) throws IOException {
        threads.submit(() -> {
            while (!listener.isClosed()) {
                Socket client = listener.accept();
                sockets.add(client);
                threads.submit(() -> connect(client, redisPort));
            }
            return null;
        });
    }

    int port() {
        return listener.getLocalPort();
    }

    CountDownLatch dropNextReply() {
        var dropped = new CountDownLatch(1);
        if (!dropNext.compareAndSet(null, dropped)) throw new IllegalStateException("Reply drop already armed");
        return dropped;
    }

    private void connect(Socket client, int redisPort) {
        try (client; var upstream = new Socket()) {
            sockets.add(upstream);
            try {
                upstream.connect(new InetSocketAddress(loopback, redisPort), 1000);
                var requests = threads.submit(() -> forwardRequests(client, upstream));
                try {
                    var replies = upstream.getInputStream();
                    var clientOutput = client.getOutputStream();
                    byte[] buffer = new byte[4096];
                    for (int read; (read = replies.read(buffer)) != -1;) {
                        var dropped = dropNext.getAndSet(null);
                        if (dropped != null) {
                            dropped.countDown();
                            return;
                        }
                        clientOutput.write(buffer, 0, read);
                    }
                } finally {
                    requests.cancel(true);
                }
            } finally {
                sockets.remove(upstream);
            }
        } catch (IOException disconnected) {
            // Socket pairs close together on disconnect.
        } finally {
            sockets.remove(client);
        }
    }

    private static void forwardRequests(Socket client, Socket upstream) {
        try {
            client.getInputStream().transferTo(upstream.getOutputStream());
            upstream.shutdownOutput();
        } catch (IOException disconnected) {
            closeSocket(upstream);
        }
    }

    private static void closeSocket(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Closing the remaining test sockets still proceeds.
        }
    }

    @Override public void close() throws IOException {
        listener.close();
        sockets.forEach(RedisReplyDropper::closeSocket);
        threads.shutdownNow();
        threads.close();
    }
}
