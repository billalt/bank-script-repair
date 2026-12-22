package local.bankscriptrepair.incident;

import java.util.Arrays;
import java.util.UUID;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.annotation.EnableScheduling;

import local.bankscriptrepair.incident.ActivationLedger.Artifact;
import local.bankscriptrepair.incident.ActivationLedger.Slot;

@SpringBootApplication
@EnableScheduling
public class IncidentManagerApplication {
    @org.springframework.context.annotation.Bean
    jakarta.servlet.Filter repairTelemetryHttp() {
        return new local.bankscriptrepair.observability.RepairTelemetryHttp();
    }

    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("redrive")) {
            System.exit(IncidentRedrive.run(args));
        }
        if (args.length > 0 && args[0].equals("activation")) {
            System.exit(activate(Arrays.copyOfRange(args, 1, args.length)));
        }
        if (args.length > 0 && args[0].equals("resolve")) {
            System.exit(resolve(args));
        }
        SpringApplication.run(IncidentManagerApplication.class, args);
    }

    private static int activate(String[] args) {
        boolean begin = args.length > 0 && args[0].equals("begin");
        if ((begin && args.length != 7) || (!begin && (args.length != 6
                || !(args[0].equals("confirm") || args[0].equals("abort"))))) {
            System.err.println("Usage: activation begin <bank> <version> <expected-epoch> <change-uuid> <revision> <digest>");
            System.err.println("       activation confirm|abort <bank> <version> <change-uuid> <effective-revision> <effective-digest>");
            return 2;
        }
        try {
            var slot = new Slot(args[1], args[2]);
            var change = UUID.fromString(args[begin ? 4 : 3]);
            String revision = args[begin ? 5 : 4];
            String digest = args[begin ? 6 : 5];
            var artifact = new Artifact(revision.equals("-") ? null : revision, digest.equals("-") ? null : digest);
            long expected = begin ? Long.parseLong(args[3]) : 0;
            try (var context = operatorContext()) {
                var ledger = context.getBean(ActivationLedger.class);
                if (begin) {
                    ledger.begin(slot, expected, change, artifact);
                    System.out.println("Activation staged");
                } else if (args[0].equals("confirm")) {
                    System.out.println("Activation confirmed at epoch " + ledger.confirm(slot, change, artifact));
                } else {
                    ledger.abort(slot, change, artifact);
                    System.out.println("Activation cancelled after restoration");
                }
            }
            return 0;
        } catch (RuntimeException error) {
            System.err.println("Activation failed. Check the authoritative database, expected epoch, and deployment attestation.");
            return 1;
        }
    }

    private static int resolve(String[] args) {
        if (args.length != 2) {
            System.err.println("Usage: resolve <incident-uuid>");
            return 2;
        }
        try (var context = operatorContext()) {
            var resolved = context.getBean(ActivationLedger.class).resolve(UUID.fromString(args[1]));
            System.out.println(resolved ? "Incident resolved" : "Incident was already terminal");
            return 0;
        } catch (RuntimeException error) {
            System.err.println("Resolution failed. Check the incident, active registration, and operator credentials.");
            return 1;
        }
    }

    private static ConfigurableApplicationContext operatorContext() {
        return new SpringApplicationBuilder(IncidentManagerApplication.class).web(WebApplicationType.NONE)
                .run("--incident.kafka.enabled=false", "--incident.diagnosis.enabled=false",
                        "--incident.repair.enabled=false", "--incident.workflow.automatic=false",
                        "--spring.flyway.enabled=false");
    }
}
