import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Several threads that do the same again and again. The tests of shared debug sessions find a line by the comment at its end.
 *
 * <p>Arguments: the number of threads, and the exit code. System properties make the threads do something special.</p>
 */
public class Workers {
    private static final CountDownLatch GATE = new CountDownLatch(1);
    private static volatile boolean broken;
    private static volatile boolean done;

    public static void main(String[] args) throws Exception {
        System.out.println("Workers start");
        Thread[] threads = new Thread[Integer.parseInt(args[0])];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = Boolean.getBoolean("virtual") ? Thread.ofVirtual().unstarted(Workers::work) : new Thread(Workers::work, "worker-" + i);
            threads[i].start();
        }
        for (Thread thread : threads) {
            thread.join();
        }
        System.out.println("Workers end"); // end
        System.exit(Integer.parseInt(args[1]));
    }

    private static void work() {
        // Nobody has to stop the program if a test fails.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        for (int round = 1; !done && System.nanoTime() < deadline; round++) {
            Order order = new Order("order " + round, round);
            int total = order.getTotal(); // total
            finish(total); // finish
        }
    }

    private static void finish(int total) { // declaration
        if (broken) { // check
            throw new IllegalStateException("broken at " + total); // throw
        }
        if (Boolean.getBoolean("throwing")) {
            try {
                throw new IllegalArgumentException("Nobody cares");
            } catch (IllegalArgumentException e) {
                // It is caught.
            }
        }
        if (Boolean.getBoolean("callback")) {
            Library.run();
        }
        try {
            Thread.sleep(Integer.getInteger("pause", 2)); // sleep
            Thread.yield(); // awake
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void listen() {
        int i = 0;
        do { Library.after(); } while (++i < 3); // listen
        Thread.yield(); // listened
    }

    // This looks like code to the tests, but the class has none here; // comment

    // The tests call the following methods while a thread is stopped.

    static int waitForGate() throws InterruptedException {
        GATE.await();
        return 42;
    }

    static void openGate() {
        GATE.countDown();
    }

    static boolean isAlways() {
        return true;
    }

    static boolean isNever() throws InterruptedException {
        Thread.sleep(5);
        return false;
    }

    static void breakDown() {
        broken = true;
    }

    static void finishAll() {
        done = true;
    }

    /** The tests don't want to step into this class. It calls back. */
    private static class Library {
        static void run() {
            listen();
            after();
        }

        static void after() {
            Thread.yield(); // after
        }
    }

    private static class Order {
        private final String name;
        private final int count;

        private Order(String name, int count) { // constructor
            this.name = name;
            this.count = count;
        }

        private int getTotal() {
            return count * 2; // count
        }

        @Override
        public String toString() {
            return name;
        }
    }
}
