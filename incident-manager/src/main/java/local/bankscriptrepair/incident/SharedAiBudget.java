package local.bankscriptrepair.incident;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** A single database lock and rolling ceiling shared by both durable reservation ledgers. */
@Component
class SharedAiBudget {
    private final JdbcClient jdbc;
    private final long dailyMicro;

    SharedAiBudget(JdbcClient jdbc,
                   @Value("${incident.ai.global-daily-micro:0}") long dailyMicro) {
        if (dailyMicro < 0) throw new IllegalArgumentException("Invalid shared AI budget");
        this.jdbc = jdbc;
        this.dailyMicro = dailyMicro;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    boolean allows(long costMicro) {
        if (costMicro < 0) throw new IllegalArgumentException("Invalid reservation cost");
        if (costMicro == 0) return true;
        if (dailyMicro == 0) return false;

        String settings = Long.toString(dailyMicro);
        jdbc.sql("INSERT INTO ai_reservation_quota(settings) VALUES (:settings) ON CONFLICT DO NOTHING")
                .param("settings", settings).update();
        String active = jdbc.sql("SELECT settings FROM ai_reservation_quota FOR UPDATE")
                .query(String.class).single();
        if (!settings.equals(active))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Shared AI budget configuration changed");

        long reserved = jdbc.sql("""
                SELECT
                    (SELECT coalesce(sum(cost_micro),0) FROM investigation_turn
                     WHERE sent_at >= clock_timestamp()-interval '24 hours')
                  + (SELECT coalesce(sum(cost_micro),0) FROM repair_send
                     WHERE created_at >= clock_timestamp()-interval '24 hours')
                """).query(Long.class).single();
        return withinLimit(reserved, 0, costMicro, dailyMicro);
    }

    static boolean withinLimit(long investigationReserved, long repairReserved, long nextCost, long dailyLimit) {
        if (investigationReserved < 0 || repairReserved < 0 || nextCost < 0 || dailyLimit < 0) return false;
        long alreadyReserved;
        try {
            alreadyReserved = Math.addExact(investigationReserved, repairReserved);
        } catch (ArithmeticException overflow) {
            return false;
        }
        return nextCost <= dailyLimit && alreadyReserved <= dailyLimit - nextCost;
    }
}
