package local.bankscriptrepair.ngwi;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class NgwiSimulatorApplication {
    @org.springframework.context.annotation.Bean
    jakarta.servlet.Filter repairTelemetryHttp() {
        return new local.bankscriptrepair.observability.RepairTelemetryHttp();
    }

    public static void main(String[] args) {
        SpringApplication.run(NgwiSimulatorApplication.class, args);
    }
}
