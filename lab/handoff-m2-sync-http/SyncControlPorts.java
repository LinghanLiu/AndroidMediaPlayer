package amp.http;

import java.util.Objects;

/** Browser-facing, non-networking projection of the locally provisioned sync controller. */
public interface SyncControlPorts {
    enum Action { START, STOP }
    enum Outcome { ACCEPTED, DISABLED, UNPAIRED, NOT_READY, BUSY, UNAVAILABLE,
                   ROLE_DENIED, NO_SELECTED_MEDIA, UNSUPPORTED_MEDIA }
    enum Phase { DISABLED, UNAVAILABLE, UNPAIRED, LINKING, CLOCKING, PREPARING,
                 READY, SCHEDULED, PLAYING, ERROR }
    enum Role { NONE, LEADER, FOLLOWER }

    final class Snapshot {
        public final Phase phase;
        public final Role role;
        public final boolean peerConfigured, peerConnected, clockReady, prepared, sessionActive;
        public Snapshot(Phase phase, Role role, boolean peerConfigured, boolean peerConnected,
                        boolean clockReady, boolean prepared, boolean sessionActive) {
            this.phase = Objects.requireNonNull(phase);
            this.role = Objects.requireNonNull(role);
            this.peerConfigured = peerConfigured;
            this.peerConnected = peerConnected;
            this.clockReady = clockReady;
            this.prepared = prepared;
            this.sessionActive = sessionActive;
        }
    }

    /** Return one coherent cached snapshot immediately. Do not initiate network work. */
    Snapshot snapshot();

    /**
     * Validate local provisioning, role, explicit selected media, and readiness atomically
     * with enqueue (or STOP cancellation); never dial or wait for the peer on an HTTP worker.
     * START never selects media. ACCEPTED does not mean both boxes started/stopped.
     */
    Outcome submit(Action action);

    SyncControlPorts DISABLED = new SyncControlPorts() {
        @Override public Snapshot snapshot() {
            return new Snapshot(Phase.DISABLED,Role.NONE,false,false,false,false,false);
        }
        @Override public Outcome submit(Action action) { return Outcome.DISABLED; }
    };
}
