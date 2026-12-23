package com.poso.qqbind.official;

import java.lang.reflect.*;
import java.sql.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Bounded idle connection reuse and transient connect retry for one access mode.
 *
 * Callers still receive a Connection and close it normally; the proxy returns
 * healthy connections to this small per-session idle set instead of paying a
 * new cross-border TCP/TLS handshake for every mod HTTP request.
 */
final class OfficialConnectionPool implements OfficialJdbcCenter.Connections, AutoCloseable {
    private static final int MAX_IDLE = 4;
    private static final int CONNECT_ATTEMPTS = 4;
    private static final long[] RETRY_DELAYS_MS = {200, 500, 1000};
    private final OfficialJdbcCenter.Connections delegate;
    private final BooleanSupplier active;
    private final Deque<Connection> idle = new ArrayDeque<>();
    private boolean closed;

    OfficialConnectionPool(OfficialJdbcCenter.Connections delegate, BooleanSupplier active) {
        this.delegate = Objects.requireNonNull(delegate);
        this.active = Objects.requireNonNull(active);
    }

    @Override public Connection open() throws SQLException {
        while (true) {
            Connection raw;
            synchronized (this) {
                if (closed) throw new OfficialException("NOT_SUPPORTED");
                raw = idle.pollFirst();
            }
            if (raw == null) break;
            if (usable(raw)) return wrap(raw);
            closeRaw(raw);
        }
        return wrap(connect());
    }

    private Connection connect() throws SQLException {
        for (int attempt = 0; ; attempt++) {
            try {
                return delegate.open();
            } catch (OfficialException error) {
                if (!error.transientFailure() || attempt + 1 >= CONNECT_ATTEMPTS) throw error;
                if (!active.getAsBoolean()) throw new OfficialException("NOT_SUPPORTED");
                try {
                    Thread.sleep(RETRY_DELAYS_MS[Math.min(attempt, RETRY_DELAYS_MS.length - 1)]);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw error;
                }
            }
        }
    }

    private static boolean usable(Connection raw) {
        try {
            if (raw.isClosed() || raw.getAutoCommit()
                    || raw.getTransactionIsolation() != Connection.TRANSACTION_REPEATABLE_READ) return false;
            return raw.isValid(2);
        } catch (Throwable error) {
            return false;
        }
    }

    private void release(Connection raw) {
        boolean keep = false;
        synchronized (this) {
            if (!closed && idle.size() < MAX_IDLE) {
                try {
                    if (active.getAsBoolean()) {
                        idle.push(raw);
                        keep = true;
                    }
                } catch (Exception ignored) { }
            }
        }
        if (!keep) closeRaw(raw);
    }

    private static void closeRaw(Connection raw) {
        if (raw != null) try { raw.close(); } catch (Exception ignored) { }
    }

    private Connection wrap(Connection raw) {
        Handler handler = new Handler(raw);
        return (Connection) Proxy.newProxyInstance(OfficialConnectionPool.class.getClassLoader(),
                new Class<?>[]{Connection.class}, handler);
    }

    private final class Handler implements InvocationHandler {
        private final Connection raw;
        private boolean closed, broken;

        Handler(Connection raw) { this.raw = raw; }

        @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (name.equals("close")) {
                closeProxy();
                return null;
            }
            if (name.equals("isClosed")) return closed || raw.isClosed();
            if (name.equals("equals")) return proxy == args[0];
            if (name.equals("hashCode")) return System.identityHashCode(proxy);
            if (name.equals("toString")) return "OfficialPooledConnection[opaque]";
            if (closed) throw new SQLException("Connection is closed", "08003");
            try {
                return method.invoke(raw, args);
            } catch (InvocationTargetException failure) {
                Throwable cause = failure.getCause();
                if (name.equals("commit") || name.equals("rollback")) broken = true;
                throw cause;
            }
        }

        private void closeProxy() {
            if (closed) return;
            closed = true;
            if (broken) closeRaw(raw);
            else release(raw);
        }
    }

    @Override public void close() {
        List<Connection> pending = new ArrayList<>();
        synchronized (this) {
            closed = true;
            pending.addAll(idle);
            idle.clear();
        }
        for (Connection raw : pending) closeRaw(raw);
    }
}
