package local.bankscriptrepair.ngwi.supervision;

import java.util.List;
import java.util.Map;
import java.util.Set;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerRequest;
import local.bankscriptrepair.ngwi.worker.protocol.WorkerResult;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector.Capture;
import local.bankscriptrepair.hintsdk.RunEvidence;

/** Nonblocking handoff. Returns the operations whose reservations changed owners. */
@FunctionalInterface
interface SnapshotDispatch {
    default int protocolVersion() { return WorkerRequest.PROTOCOL_VERSION; }

    default Set<BankOperation> dispatch(List<Capture> captures, Map<BankOperation, SnapshotSampler.Reservation> reservations,
                                        WorkerResult result) {
        return dispatch(captures, reservations);
    }

    default Set<BankOperation> dispatch(List<Capture> captures, Map<BankOperation, SnapshotSampler.Reservation> reservations,
                                        WorkerResult result, RunEvidence.Trace trace) {
        return dispatch(captures, reservations, result);
    }

    Set<BankOperation> dispatch(List<Capture> captures, Map<BankOperation, SnapshotSampler.Reservation> reservations);
}
