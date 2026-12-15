package io.github.finkkk.logisticswake;

import java.util.*;
import static io.github.finkkk.logisticswake.Leases.Result.*;

public class LeaseChecks {
    static class FakeTickets implements Leases.Tickets<String> {
        Set<String> held = new HashSet<>();
        boolean ready;
        int readyChecks;
        public boolean acquire(String key) {
            if (!held.isEmpty()) return false;
            check(held.add(key));
            return true;
        }
        public boolean ready(String key) {
            readyChecks++;
            return ready && held.contains(key);
        }
        public void release(String key) { check(held.remove(key)); }
    }
    static void check(boolean value) { if (!value) throw new AssertionError(); }

    public static void main(String[] args) {
        var a = UUID.randomUUID();
        var b = UUID.randomUUID();
        var tickets = new FakeTickets();
        var l = new Leases<>(tickets, () -> 6000, () -> 1200, () -> 600);
        var expired = new HashSet<UUID>();
        check(l.open(a, "A", 0) == LOADING);
        check(l.open(a, "A", 10) == LOADING);
        check(l.open(a, "B", 10) == BUSY);
        check(l.open(b, "B", 10) == LIMIT);
        tickets.ready = true;
        l.tick(20, id -> true, expired::add);
        int checksWhenReady = tickets.readyChecks;
        check(l.open(a, "A", 500) == READY);
        check(l.open(b, "A", 510) == READY);
        check(tickets.readyChecks == checksWhenReady);
        check(l.confirm(a, 20));
        check(!l.confirm(a, 21));
        check(l.count() == 1 && l.players() == 2);
        l.tick(620, id -> true, expired::add);
        check(l.players() == 1 && l.remaining(a, 620) == 1200);
        l.logout(b, 640);
        check(tickets.held.isEmpty());
        check(l.open(a, "B", 1819) == COOLDOWN);
        check(l.open(a, "B", 1820) == READY);
        check(l.confirm(a, 1820));
        l.begin(a, 11, 2);
        var first = new Leases.Part(0, 0);
        var last = new Leases.Part(0, 1);
        l.observe("B"::equals, 11, first, false, false, 1821);
        check(l.onBelt() == 1);
        l.observe("B"::equals, 11, last, true, true, 1822);
        l.observe("B"::equals, 11, last, true, true, 1823);
        l.observe("B"::equals, 11, new Leases.Part(1, 0), true, true, 1824);
        l.observe("A"::equals, 11, first, false, true, 1825);
        l.tick(2500, id -> true, expired::add);
        check(l.pending() == 1 && l.transferred() == 2);
        l.observe("B"::equals, 11, first, false, true, 2501);
        check(l.pending() == 0);
        l.begin(a, 12, 1);
        l.begin(a, 13, 1);
        l.observe("B"::equals, 13, first, true, true, 2600);
        l.tick(3300, id -> true, expired::add);
        check(l.active(a, 3300).equals("B"));
        l.observe("B"::equals, 12, first, true, true, 3301);
        l.tick(3900, id -> true, expired::add);
        check(l.count() == 1);
        l.tick(3901, id -> true, expired::add);
        check(l.count() == 0 && l.remaining(a, 3901) == 1200);
        check(l.open(b, "A", 4000) == READY);
        l.confirm(b, 4000);
        l.begin(b, 14, 1);
        l.logout(b, 4100);
        check(l.active(b, 4100) == null && l.count() == 1);
        l.observe("A"::equals, 14, first, true, true, 4200);
        check(l.count() == 0 && l.remaining(b, 4200) == 1200);
        check(l.open(a, "A", 6000) == READY);
        l.begin(a, 15, 1);
        l.tick(12000, id -> false, expired::add);
        check(l.count() == 0 && l.pending() == 0 && tickets.held.isEmpty());
        check(l.open(a, "A", 12001) == READY);
        l.logout(a, 12001);
        check(l.count() == 0 && l.remaining(a, 12001) == 0 && tickets.held.isEmpty());
        check(expired.isEmpty());

        var hold = new java.util.concurrent.atomic.AtomicLong(6000);
        var cooldown = new java.util.concurrent.atomic.AtomicLong(1200);
        var idle = new java.util.concurrent.atomic.AtomicLong(600);
        var live = new Leases<>(tickets, hold::get, cooldown::get, idle::get);
        check(live.open(a, "A", 0) == READY);
        live.confirm(a, 0);
        live.begin(a, 1, 1);
        hold.set(620);
        check(live.open(a, "A", 620) == MAX_HOLD);
        live.tick(620, id -> true, expired::add);
        check(expired.equals(Set.of(a)) && live.pending() == 0 && tickets.held.isEmpty());
        check(live.remaining(a, 740) == 1080);
        cooldown.set(140);
        check(live.open(a, "A", 759) == COOLDOWN && live.remaining(a, 759) == 1);
        check(live.open(a, "A", 760) == READY);
        live.begin(a, 2, 1);
        idle.set(40);
        live.tick(900, id -> true, expired::add);
        check(live.active(a, 900).equals("A"));
        live.observe("A"::equals, 2, first, true, true, 900);
        live.tick(939, id -> true, expired::add);
        check(live.active(a, 939).equals("A"));
        live.tick(940, id -> true, expired::add);
        check(live.active(a, 940) == null && tickets.held.isEmpty());
        System.out.println("Lease checks passed");
    }
}
