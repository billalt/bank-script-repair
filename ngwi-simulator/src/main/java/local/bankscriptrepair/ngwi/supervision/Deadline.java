package local.bankscriptrepair.ngwi.supervision;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

record Deadline(long started, long expires) {
    static Deadline after(Duration duration) {
        return from(System.nanoTime(), duration);
    }

    static Deadline from(long started, Duration duration) {
        return new Deadline(started, started + duration.toNanos());
    }

    long remaining() throws TimeoutException {
        long remaining = expires - System.nanoTime();
        if (remaining <= 0) {
            throw new TimeoutException();
        }
        return remaining;
    }

    Deadline capped(Duration limit) {
        long now = System.nanoTime();
        return expires - now <= limit.toNanos() ? this : new Deadline(started, now + limit.toNanos());
    }

    Deadline cappedBy(Deadline other) {
        return expires - other.expires <= 0 ? this : new Deadline(started, other.expires);
    }

    boolean expired() {
        return expires - System.nanoTime() <= 0;
    }

    Duration elapsed() {
        return Duration.ofNanos(System.nanoTime() - started);
    }
}
