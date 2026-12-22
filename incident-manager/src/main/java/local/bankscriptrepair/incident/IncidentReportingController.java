package local.bankscriptrepair.incident;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/internal/v1/reports")
@ConditionalOnProperty(name = "incident.reporting.enabled", havingValue = "true")
class IncidentReportingController {
    private final IncidentReporting reporting;
    private final byte[] operator;

    IncidentReportingController(IncidentReporting reporting,
            @Value("${incident.investigation.operator-token:}") String operator,
            @Value("${incident.investigation.worker-token:}") String worker) {
        if(operator.equals(worker)) throw new IllegalArgumentException("Reporting requires a distinct operator token");
        this.reporting=reporting;
        this.operator=InvestigationController.token(operator);
    }

    @GetMapping("/incidents")
    ResponseEntity<IncidentReporting.Page> incidents(HttpServletRequest request,
            @RequestParam(name="bank",required=false) String bank,
            @RequestParam(name="status",required=false) String status,
            @RequestParam(name="from",required=false) String from,
            @RequestParam(name="to",required=false) String to,
            @RequestParam(name="limit",defaultValue="25") int limit,
            @RequestParam(name="offset",defaultValue="0") int offset,
            @RequestParam(name="q",required=false) String query) {
        authorize(request);
        return noStore(reporting.page(bank,status,date(from),date(to),limit,offset,query));
    }

    @GetMapping("/incidents/{id}")
    ResponseEntity<Map<String,Object>> incident(HttpServletRequest request,@PathVariable("id") String id) {
        authorize(request);
        return noStore(reporting.report(reporting.incidentUuid(id)));
    }

    @GetMapping("/incidents/{id}/timeline")
    ResponseEntity<Map<String,Object>> timeline(HttpServletRequest request,@PathVariable("id") String id) {
        authorize(request);
        return noStore(reporting.timeline(reporting.incidentUuid(id)));
    }

    @GetMapping("/usage")
    ResponseEntity<Map<String,Object>> usage(HttpServletRequest request,
            @RequestParam(name="bank",required=false) String bank,
            @RequestParam(name="from",required=false) String from,
            @RequestParam(name="to",required=false) String to) {
        authorize(request);
        if(bank!=null&&!bank.matches("[a-z0-9][a-z0-9._-]{0,63}")) throw invalid();
        var start=date(from); var end=date(to);
        if(start!=null&&end!=null&&!start.isBefore(end)) throw invalid();
        return noStore(reporting.usage(bank,start,end));
    }

    @GetMapping(value="/incidents/{id}/markdown",produces="text/markdown;charset=UTF-8")
    ResponseEntity<byte[]> markdown(HttpServletRequest request,@PathVariable("id") String id) {
        authorize(request);
        byte[] body=reporting.markdown(reporting.incidentUuid(id)).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok().contentType(new MediaType("text","markdown",StandardCharsets.UTF_8))
                .header("Cache-Control","no-store")
                .header("Content-Disposition","attachment; filename=incident-"+id+".md")
                .body(body);
    }

    private void authorize(HttpServletRequest request) {
        InvestigationController.authorize(request,operator);
    }
    private static OffsetDateTime date(String value) {
        if(value==null)return null;
        try { return OffsetDateTime.parse(value); }
        catch(DateTimeParseException error) { throw invalid(); }
    }
    private static <T> ResponseEntity<T> noStore(T value) { return InvestigationController.noStore(value); }
    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String,String>> error(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).header("Cache-Control","no-store")
                .body(Map.of("code",error.getStatusCode().value()==401?"UNAUTHORIZED":"REPORT_REQUEST_REJECTED"));
    }
    private static ResponseStatusException invalid() { return new ResponseStatusException(HttpStatus.BAD_REQUEST); }
}
