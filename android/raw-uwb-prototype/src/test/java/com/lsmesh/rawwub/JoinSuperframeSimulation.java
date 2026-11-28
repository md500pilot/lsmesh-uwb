package com.lsmesh.rawwub;

import static com.lsmesh.rawwub.JoinSuperframe.*;

import java.util.Random;

/** Run on a desktop JDK with JoinSuperframe.java. No Android or radio required. */
public final class JoinSuperframeSimulation {
    private static final class Choices extends Random {
        private final int[] choices;
        private int position;

        Choices(int... choices) {
            this.choices = choices;
        }

        @Override
        public int nextInt(int bound) {
            int choice = choices[position++];
            require(choice < bound, "invalid test choice");
            return choice;
        }
    }

    public static void main(String[] args) {
        Timekeeper keeper = new Timekeeper();
        Newcomer a = new Newcomer(101, new Choices(0, 0, 0, 0, 0, 0, 0));
        Newcomer b = new Newcomer(102, new Choices(0, 1, 1, 1, 0, 1, 0));
        long aClock = 10_000;
        long bClock = 70_000;
        Frame first = new Frame(5, 1);
        keeper.beginFrame(first);
        require(a.requestDue(aClock + JOIN_START_MS).isEmpty(), "no transmission without a beacon");
        a.observeTrustedBeacon(first, aClock);
        b.observeTrustedBeacon(first, bClock);
        require(a.requestDue(aClock + JOIN_START_MS - 1).isEmpty(), "ranging slots protected");
        Request earliest = a.requestDue(aClock + JOIN_START_MS).orElseThrow();
        Request other = b.requestDue(bClock + JOIN_START_MS).orElseThrow();
        require(earliest.slot() == other.slot(), "simulated over-the-air collision");
        require(a.requestDue(aClock + JOIN_START_MS + 1).isEmpty(), "one request per frame");
        require(keeper.grantForSlot(0, GRANT_START_MS).isEmpty(), "collision delivered no packet");

        for (int sequence = 2; sequence <= 4; sequence++) {
            long frameOffset = (sequence - 1L) * FRAME_MS;
            Frame frame = new Frame(5, sequence);
            keeper.beginFrame(frame);
            a.observeTrustedBeacon(frame, aClock + frameOffset);
            b.observeTrustedBeacon(frame, bClock + frameOffset);
            require(!keeper.receiveAuthorizedRequest(earliest, JOIN_START_MS), "old frame rejected");
            if (sequence == 2) {
                require(a.requestDue(aClock + frameOffset + JOIN_START_MS).isEmpty(), "A backed off");
                require(b.requestDue(bClock + frameOffset + JOIN_START_MS + JOIN_SLOT_MS).isEmpty(),
                        "B backed off");
            } else if (sequence == 3) {
                Request retry = a.requestDue(aClock + frameOffset + JOIN_START_MS).orElseThrow();
                Grant grant = grant(keeper, retry);
                require(!a.acceptTrustedGrant(grant, aClock + frameOffset + GRANT_START_MS - 1),
                        "early grant ignored");
                require(a.acceptTrustedGrant(grant, aClock + frameOffset + GRANT_START_MS),
                        "A joined on retry");
                require(!a.mayRange(aClock + frameOffset + GRANT_START_MS), "no ranging in grant frame");
            } else {
                long aSlot = aClock + frameOffset + BEACON_MS + RANGING_SLOT_MS;
                require(a.mayRange(aSlot), "A ranges in its assigned slot in the next frame");
                require(!a.mayRange(aSlot + FRAME_MS), "old timing never permits ranging");
                Request retry = b.requestDue(bClock + frameOffset + JOIN_START_MS).orElseThrow();
                Grant grant = grant(keeper, retry);
                require(grant.rangingSlot() == 2, "ranging assignments are unique");
                require(b.acceptTrustedGrant(grant, bClock + frameOffset + GRANT_START_MS),
                        "B joined after a different backoff");
            }
        }
        Frame fifth = new Frame(5, 5);
        keeper.beginFrame(fifth);
        require(grant(keeper, new Request(fifth, 101, 0)).rangingSlot() == 1,
                "repeated request retains existing assignment");
        require(grant(keeper, new Request(fifth, 103, 1)).rangingSlot() == 3, "final slot is assigned");
        require(keeper.receiveAuthorizedRequest(new Request(fifth, 104, 2),
                JOIN_START_MS + 2 * JOIN_SLOT_MS), "fourth request decoded");
        require(keeper.grantForSlot(2, GRANT_START_MS).isEmpty(), "full roster refuses new grant");
        long nextStart = aClock + 5L * FRAME_MS;
        a.observeTrustedBeacon(new Frame(6, 1), nextStart);
        require(!a.mayRange(nextStart + BEACON_MS + RANGING_SLOT_MS), "new epoch invalidates old slot");
        System.out.println("PASS: beacon, protected slots, collision, backoff, grants, capacity, and epoch.");
    }

    private static Grant grant(Timekeeper keeper, Request request) {
        require(keeper.receiveAuthorizedRequest(request, JOIN_START_MS + request.slot() * JOIN_SLOT_MS),
                "request accepted in its mini-slot");
        require(keeper.grantForSlot(request.slot(), GRANT_START_MS - 1).isEmpty(), "no early grant");
        return keeper.grantForSlot(request.slot(), GRANT_START_MS).orElseThrow();
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
