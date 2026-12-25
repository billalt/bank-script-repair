package local.bankscriptrepair.bcr;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class BankConnectivityRuntimeApplication {
    @org.springframework.context.annotation.Bean
    jakarta.servlet.Filter repairTelemetryHttp() {
        return new local.bankscriptrepair.observability.RepairTelemetryHttp();
    }

    public static void main(String[] args) {
        SpringApplication.run(BankConnectivityRuntimeApplication.class, args);
    }
}
