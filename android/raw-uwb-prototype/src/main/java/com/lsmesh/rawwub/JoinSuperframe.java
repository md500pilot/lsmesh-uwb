package com.lsmesh.rawwub;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Random;

/** Application schedule. A radio adapter must supply trusted messages and frame timestamps. */
final class JoinSuperframe {
    static final int RANGING_SLOTS = 4;
    static final int BEACON_MS = 40;
    static final int RANGING_SLOT_MS = 250;
    static final int JOIN_SLOTS = 4;
    static final int JOIN_SLOT_MS = 40;
    static final int JOIN_START_MS = BEACON_MS + RANGING_SLOTS * RANGING_SLOT_MS;
    static final int GRANT_START_MS = JOIN_START_MS + JOIN_SLOTS * JOIN_SLOT_MS;
    static final int FRAME_MS = GRANT_START_MS + 80;

    record Frame(long epoch, long sequence) {}
    record Request(Frame frame, long requestId, int slot) {}
    record Grant(Frame frame, long requestId, int rangingSlot, long activeFromFrame) {}

    private JoinSuperframe() {}

    static int joinSlot(long offsetMs) {
        if (offsetMs < JOIN_START_MS || offsetMs >= GRANT_START_MS) {
            return -1;
        }
        return (int) ((offsetMs - JOIN_START_MS) / JOIN_SLOT_MS);
    }

    static boolean inGrantWindow(long offsetMs) {
        return offsetMs >= GRANT_START_MS && offsetMs < FRAME_MS;
    }

    static final class Newcomer {
        private final long requestId;
        private final Random random;
        private Frame frame;
        private long localStartMs;
        private long retryAt;
        private int slot;
        private boolean transmitted;
        private Grant assignment;

        Newcomer(long requestId, Random random) {
            this.requestId = requestId;
            this.random = random;
        }

        void observeTrustedBeacon(Frame next, long localFrameStartMs) {
            if (frame != null && (next.epoch() < frame.epoch()
                    || (next.epoch() == frame.epoch() && next.sequence() <= frame.sequence()))) {
                return;
            }
            if (frame == null || next.epoch() != frame.epoch()) {
                retryAt = next.sequence();
                assignment = null;
            }
            frame = next;
            localStartMs = localFrameStartMs;
            slot = random.nextInt(JOIN_SLOTS);
            transmitted = false;
        }

        Optional<Request> requestDue(long localNowMs) {
            if (frame == null || assignment != null || transmitted || frame.sequence() < retryAt
                    || joinSlot(localNowMs - localStartMs) != slot) {
                return Optional.empty();
            }
            transmitted = true;
            // Skip at least one complete frame before retrying an unacknowledged request.
            retryAt = frame.sequence() + 2 + random.nextInt(3);
            return Optional.of(new Request(frame, requestId, slot));
        }

        boolean acceptTrustedGrant(Grant grant, long localNowMs) {
            if (!transmitted || assignment != null || !grant.frame().equals(frame)
                    || grant.requestId() != requestId || !inGrantWindow(localNowMs - localStartMs)
                    || grant.rangingSlot() <= 0 || grant.rangingSlot() >= RANGING_SLOTS
                    || grant.activeFromFrame() != frame.sequence() + 1) {
                return false;
            }
            assignment = grant;
            return true;
        }

        boolean mayRange(long localNowMs) {
            if (assignment == null || frame.sequence() < assignment.activeFromFrame()) {
                return false;
            }
            long start = BEACON_MS + assignment.rangingSlot() * RANGING_SLOT_MS;
            long offset = localNowMs - localStartMs;
            return offset >= start && offset < start + RANGING_SLOT_MS;
        }
    }

    /** The timekeeper occupies ranging slot zero. Grants reserve slots across frames. */
    static final class Timekeeper {
        private final Map<Long, Integer> assignments = new HashMap<>();
        private final Map<Integer, Request> decoded = new HashMap<>();
        private Frame frame;

        void beginFrame(Frame next) {
            if (frame != null && (next.epoch() < frame.epoch()
                    || (next.epoch() == frame.epoch() && next.sequence() <= frame.sequence()))) {
                throw new IllegalArgumentException("Frame must advance");
            }
            if (frame != null && next.epoch() != frame.epoch()) {
                assignments.clear();
            }
            frame = next;
            decoded.clear();
        }

        boolean receiveAuthorizedRequest(Request request, long receiveOffsetMs) {
            int slot = joinSlot(receiveOffsetMs);
            if (slot < 0 || request.slot() != slot || !request.frame().equals(frame)) {
                return false;
            }
            return decoded.putIfAbsent(slot, request) == null;
        }

        Optional<Grant> grantForSlot(int slot, long offsetMs) {
            Request request = decoded.get(slot);
            if (request == null || !inGrantWindow(offsetMs)) {
                return Optional.empty();
            }
            Integer assigned = assignments.get(request.requestId());
            if (assigned == null) {
                if (assignments.size() >= RANGING_SLOTS - 1) {
                    return Optional.empty();
                }
                assigned = assignments.size() + 1;
                assignments.put(request.requestId(), assigned);
            }
            return Optional.of(new Grant(frame, request.requestId(), assigned, frame.sequence() + 1));
        }
    }
}
