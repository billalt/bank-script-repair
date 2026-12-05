package local.bankscriptrepair.ngwi.supervision;

import java.util.List;
import java.util.Map;
import java.util.Set;

import local.bankscriptrepair.bankscript.api.BankOperation;
import local.bankscriptrepair.hintsdk.HtmlSnapshotCollector.Capture;

/** Nonblocking handoff. Returns the operations whose reservations changed owners. */
@FunctionalInterface
interface SnapshotDispatch {
    Set<BankOperation> dispatch(List<Capture> captures, Map<BankOperation, SnapshotSampler.Reservation> reservations);
}
