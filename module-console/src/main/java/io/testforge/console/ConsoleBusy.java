package io.testforge.console;

import java.util.concurrent.atomic.AtomicReference;

/**
 * What the console is running right now — a job, or {@code testforge-quality baseline}
 * for a preview — so the two never overlap: a baseline computed while a job writes
 * new results would describe neither run.
 */
public final class ConsoleBusy {

    private final AtomicReference<String> holder = new AtomicReference<>();

    /** Takes the console for {@code what}; false while something else holds it. */
    public boolean acquire(String what) {
        return holder.compareAndSet(null, what);
    }

    /** Gives it back, if {@code what} still holds it. */
    public void release(String what) {
        // by value: compareAndSet would compare references, and holders are built strings
        holder.updateAndGet(current -> what.equals(current) ? null : current);
    }

    /** What holds it, or null. */
    public String holder() {
        return holder.get();
    }
}
