package com.poso.qqbind.official;

/** Short-lived per-session cache for a successful center schema preflight.
 *
 * The full preflight is 10 cross-region metadata/EXPLAIN round trips. Reusing
 * a successful result for a short TTL keeps each transaction fast while still
 * failing closed on the business SQL if the schema or privileges change.
 * Failures are never cached.
 */
final class OfficialSchemaCache {
    private static final long TTL_NANOS = 60_000_000_000L;
    private boolean readValid, writeValid;
    private long readUntil, writeUntil;

    synchronized boolean fresh(boolean write) {
        long now = System.nanoTime();
        if (write) return writeValid && now - writeUntil < 0;
        return (writeValid && now - writeUntil < 0) || (readValid && now - readUntil < 0);
    }

    synchronized void mark(boolean write) {
        long until = System.nanoTime() + TTL_NANOS;
        if (write) {
            writeValid = true;
            writeUntil = until;
            readValid = true;
            readUntil = until;
        } else if (!readValid || until - readUntil > 0) {
            readValid = true;
            readUntil = until;
        }
    }

    synchronized void invalidate() {
        readValid = false;
        writeValid = false;
    }
}
