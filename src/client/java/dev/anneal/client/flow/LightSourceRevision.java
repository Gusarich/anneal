package dev.anneal.client.flow;

/** A short revision witness. Its monitor is never held while game data is read or changed. */
public final class LightSourceRevision {
    public interface Tracked { LightSourceRevision anneal$sourceRevision(); }

    private static final java.util.concurrent.atomic.AtomicLong readRetries=new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong writerWaits=new java.util.concurrent.atomic.AtomicLong();
    private long revision;
    private int writers;

    public synchronized void begin() {
        writers++;
        revision++;
    }

    public synchronized void end() {
        if (writers == 0) throw new IllegalStateException("Light-source revision has no active writer");
        revision++;
        if(--writers==0)notifyAll();
    }

    /** Read outside the monitor, retrying if a client mutation crossed the read.
     * Writers never wait for a light read. Only the worker waits for a mutation. */
    public <T> T readStable(java.util.function.Supplier<T> read) {
        for(;;){
            long before;
            synchronized(this){
                while(writers!=0){
                    writerWaits.incrementAndGet();
                    try{wait();}
                    catch(InterruptedException interrupted){
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("Interrupted during a light palette read",interrupted);
                    }
                }
                before=revision;
            }
            try{
                T value=read.get();
                if(unchanged(before))return value;
            }catch(RuntimeException failure){
                // A stable failure is real; never turn it into air or hide it.
                if(unchanged(before))throw failure;
            }
            readRetries.incrementAndGet();
        }
    }

    static long readRetries(){return readRetries.get();}
    static long writerWaits(){return writerWaits.get();}

    public synchronized long snapshot() { return writers == 0 ? revision : -1L; }

    public synchronized boolean unchanged(long before) {
        return before >= 0 && writers == 0 && before == revision;
    }
}
