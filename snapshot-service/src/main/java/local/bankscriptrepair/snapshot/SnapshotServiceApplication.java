package local.bankscriptrepair.snapshot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import software.amazon.awssdk.services.s3.S3Client;

@SpringBootApplication
@EnableConfigurationProperties(SnapshotSettings.class)
public class SnapshotServiceApplication {
    public static void main(String[] args) {
        SpringApplication.run(SnapshotServiceApplication.class, args);
    }

    @Bean(destroyMethod = "close")
    S3Client snapshotObjectClient(SnapshotSettings settings) {
        return SnapshotObjects.client(settings.s3());
    }
}
