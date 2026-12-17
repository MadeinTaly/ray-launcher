package dev.raylauncher;

public class LinkProviderTest {
    static int f = 0;
    static void is(String what, boolean got, boolean want) { if (got != want) { f++; System.out.println("FAIL " + what + " got " + got + " want " + want); } }
    public static void main(String[] a) {
        is("newer peer wins", LinkProvider.peerWins(200, 100, false), true);
        is("older peer loses", LinkProvider.peerWins(100, 200, true), false);
        is("equal ts, set: ignored", LinkProvider.peerWins(100, 100, false), false);
        is("equal ts, sync: ignored", LinkProvider.peerWins(100, 100, true), false);
        is("both never changed, set: ignored", LinkProvider.peerWins(0, 0, false), false);
        is("both never changed, first contact: peer wins", LinkProvider.peerWins(0, 0, true), true);
        is("peer never changed, we did", LinkProvider.peerWins(0, 5, true), false);
        System.out.println(f == 0 ? "link: all ok" : f + " failed");
        if (f > 0) System.exit(1);
    }
}
