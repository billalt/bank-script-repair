package local.bankscriptrepair.snapshot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import software.amazon.awssdk.services.s3.S3Client;

@SpringBootApplication
@EnableConfigurationProperties(SnapshotSettings.class)
public class SnapshotServiceApplication {
    @org.springframework.context.annotation.Bean
    jakarta.servlet.Filter repairTelemetryHttp() {
        return new local.bankscriptrepair.observability.RepairTelemetryHttp();
    }

    public static void main(String[] args) {
        if (args.length > 0 && "redrive".equals(args[0])) {
            int status = SnapshotDlqRedrive.run(args, System.getenv(), System.out, System.err);
            if (status != 0) System.exit(status);
            return;
        }
        SpringApplication.run(SnapshotServiceApplication.class, args);
    }

    @Bean(destroyMethod = "close")
    S3Client snapshotObjectClient(SnapshotSettings settings) {
        return SnapshotObjects.client(settings.s3());
    }
}
