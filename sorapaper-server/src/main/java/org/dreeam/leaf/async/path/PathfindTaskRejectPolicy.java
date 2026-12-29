package org.dreeam.leaf.async.path;

import java.util.Locale;

public enum PathfindTaskRejectPolicy {
    CALLER_RUNS;

    public static PathfindTaskRejectPolicy fromString(String policy) {
        if (policy != null && !"CALLER_RUNS".equalsIgnoreCase(policy.trim())) {
            AsyncPathProcessor.LOGGER.warn("Pathfind reject policy '{}' is disallowed in SoraPaper; enforcing CALLER_RUNS.", policy.toUpperCase(Locale.ROOT));
        }
        return CALLER_RUNS;
    }
}
