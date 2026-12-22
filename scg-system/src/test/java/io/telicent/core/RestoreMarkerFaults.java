package io.telicent.core;

import java.io.IOException;

/** Lets tests outside this package make the restore marker's disk writes fail */
public final class RestoreMarkerFaults {

    private RestoreMarkerFaults() {
    }

    /** Makes every later marker write fail as if the disk were unavailable */
    public static void failWrites(String message) {
        RestoreMarkerStore.atomicReplace = (source, destination) -> {
            throw new IOException(message);
        };
    }

    /** Restores normal marker writes */
    public static void reset() {
        RestoreMarkerStore.atomicReplace = RestoreMarkerStore.ATOMIC_REPLACE;
    }
}
