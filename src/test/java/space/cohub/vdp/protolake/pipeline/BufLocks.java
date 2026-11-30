package space.cohub.vdp.protolake.pipeline;

import space.cohub.vdp.protolake.initializer.CohubApiModule;
import space.cohub.vdp.protolake.util.buf.BufCommand;

/** A BufLock wired by hand, for tests outside this package that run its real check. */
public final class BufLocks {

    private BufLocks() {}

    /** A BufLock that runs buf through bufCommand and finds the provided protos under providedRoot. */
    public static BufLock with(BufCommand bufCommand, String providedRoot) {
        BufLock bufLock = new BufLock();
        bufLock.bufCommand = bufCommand;
        bufLock.cohubApiModule = new CohubApiModule(providedRoot);
        return bufLock;
    }
}
