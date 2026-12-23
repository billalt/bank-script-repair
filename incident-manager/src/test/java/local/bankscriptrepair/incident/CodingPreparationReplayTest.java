package local.bankscriptrepair.incident;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import static local.bankscriptrepair.incident.InvestigationContract.*;
import static org.junit.jupiter.api.Assertions.*;

/** Read-only reconstruction from a persisted investigation and its verified HTTP evidence. */
class CodingPreparationReplayTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "CODING_REPLAY_INPUT", matches = ".+")
    void reconstructApplicationPackage() throws Exception {
        var input = FailureEvent.JSON.readTree(Files.readString(Path.of(env("CODING_REPLAY_INPUT"))));
        var pin = FailureEvent.JSON.treeToValue(input.path("pin"), Pin.class);
        var investigation = UUID.fromString(input.path("investigation").asText());
        var findings = FailureEvent.JSON.treeToValue(findingsWithDefaults(input.path("findings")), Findings.class);
        var packet = FailureEvent.JSON.treeToValue(input.path("packet"), InvestigationEvidence.Packet.class);
        assertEquals(packet.digest(), InvestigationEvidence.packetDigest(packet));
        try (var snapshots = new SnapshotEvidenceClient(URI.create(env("INCIDENT_DIAGNOSIS_SNAPSHOT_URL")),
                env("INCIDENT_DIAGNOSIS_READ_TOKEN"), env("DOM_NORMALIZATION_POLICY_FILE"))) {
            var evidence = new InvestigationEvidence(env("INCIDENT_INVESTIGATION_SYNTHETIC_SCOPE"),
                    env("INCIDENT_INVESTIGATION_BLOBS"), env("FAILURE_RELEASE_CATALOG"),
                    env("FAILURE_SOURCE_MANIFESTS"), env("INCIDENT_INVESTIGATION_REPOSITORY"),
                    snapshots, 32, 4, 262144, 3600);
            set(evidence, "behavioralTemplateRoot", env("INCIDENT_BEHAVIORAL_TEMPLATE_ROOT"));
            set(evidence, "behavioralProfile", env("INCIDENT_BEHAVIORAL_PROFILE"));
            evidence.accountsCatalog(env("INCIDENT_INVESTIGATION_ACCOUNTS_CATALOG"));
            set(evidence, "accountsEditableFile", env("INCIDENT_INVESTIGATION_ACCOUNTS_EDITABLE_FILE"));
            set(evidence, "parserFixtureProof", env("INCIDENT_INVESTIGATION_PARSER_FIXTURE_PROOF"));
            evidence.transactionsCatalog(env("INCIDENT_INVESTIGATION_TRANSACTIONS_CATALOG"));
            set(evidence, "transactionsEditableFile", env("INCIDENT_INVESTIGATION_TRANSACTIONS_EDITABLE_FILE"));
            set(evidence, "transactionsFixtureProof", env("INCIDENT_INVESTIGATION_TRANSACTIONS_FIXTURE_PROOF"));
            var receipts = InvestigationQueue.projectCollectorEvidence(investigation, packet);
            var task = CodingTaskPackage.prepare(investigation, pin, findings, packet, receipts, evidence);
            assertEquals("READY", task.readinessStatus(), task.missingEvidence().toString());
            assertTrue(task.verifies(investigation, pin, findings, packet));
            assertNotNull(task.validationProfileDigest());
            assertFalse(task.editScope().isEmpty());
            var output = new RepairContext(investigation, findings, receipts, packet, task.sourceFiles(), task);
            Files.writeString(Path.of(env("CODING_REPLAY_OUTPUT")), FailureEvent.JSON.writeValueAsString(output));
        }
    }

    private static void set(InvestigationEvidence evidence, String name, String value) throws Exception {
        var field = InvestigationEvidence.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(evidence, value);
    }

    private static String env(String name) {
        return System.getenv().getOrDefault(name, "");
    }
}
