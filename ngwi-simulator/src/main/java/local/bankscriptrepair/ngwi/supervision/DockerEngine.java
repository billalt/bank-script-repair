package local.bankscriptrepair.ngwi.supervision;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.TimeoutException;

interface DockerEngine {
    String identity(Deadline deadline) throws IOException, InterruptedException, TimeoutException;

    void verifyImage(String image, Deadline deadline) throws IOException, InterruptedException, TimeoutException;

    String create(RunJournal.Entry entry, Path bundle, Deadline deadline)
            throws IOException, InterruptedException, TimeoutException;

    Optional<Container> find(RunJournal.Entry entry, Deadline deadline)
            throws IOException, InterruptedException, TimeoutException;

    byte[] exchange(String id, byte[] frame, Deadline deadline) throws IOException, InterruptedException, TimeoutException;

    void stop(String id, Deadline deadline) throws IOException, InterruptedException, TimeoutException;

    void kill(String id, Deadline deadline) throws IOException, InterruptedException, TimeoutException;

    void remove(String id, Deadline deadline) throws IOException, InterruptedException, TimeoutException;

    record Container(String id, String state, boolean oomKilled) {
        boolean stopped() {
            return "created".equals(state) || "exited".equals(state);
        }

        boolean exited() {
            return "exited".equals(state);
        }
    }
}
