package dev.anneal.client.play;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;

/** Bounded collection of a direct owned process's OpenJDK macOS pipe, with no blocking reader thread. */
final class OwnedProcessOutput {
    interface Starter { Process start() throws IOException; }
    private static final long POLL_NANOS=10_000_000, CLEANUP_NANOS=1_000_000_000;

    static byte[] read(Starter starter,long timeoutMillis,int limit) throws IOException,InterruptedException {
        if(timeoutMillis<=0||timeoutMillis>60_000||limit<=0||limit>1_048_576)
            throw new IllegalArgumentException("process capture bounds");
        if(Thread.currentThread().isInterrupted())throw new InterruptedException("Process collection was already interrupted");
        byte[] buffer=new byte[Math.min(limit,8192)];
        var output=new ByteArrayOutputStream(buffer.length);
        Process process=starter.start();
        Throwable failure=null;
        try {
            long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
            InputStream pipe=process.getInputStream();
            boolean exited=false;
            while(true) {
                if(Thread.interrupted())throw new InterruptedException("Process output collection interrupted");
                long remaining=deadline-System.nanoTime();
                if(remaining<=0)throw new IOException("Process output collection timed out");
                int available=pipe.available();
                if(available>0) {
                    int budget=limit-output.size();
                    if(budget==0)throw new IOException("Process output exceeded the byte limit");
                    int count=pipe.read(buffer,0,Math.min(Math.min(available,buffer.length),budget));
                    if(count<=0)throw new IOException("Process pipe availability did not yield readable output");
                    output.write(buffer,0,count);
                    continue;
                }
                if(exited) {
                    if(process.exitValue()!=0)throw new IOException("Process query exited unsuccessfully");
                    // This is the direct ps process's pipe, not an arbitrary InputStream: its writes
                    // precede exit. OpenJDK's synchronized pipe/reaper preserves buffered stragglers.
                    // With no producer descendants, zero buffered/kernel bytes after exit is complete.
                    return output.toByteArray();
                }
                if(!process.isAlive()){exited=true;continue;}
                process.waitFor(Math.min(remaining,POLL_NANOS),TimeUnit.NANOSECONDS);
            }
        } catch(IOException|InterruptedException|RuntimeException|Error error) {
            failure=error;throw error;
        } finally {
            try {
                try{release(process);}catch(IOException|InterruptedException|RuntimeException|Error cleanup){
                    if(failure==null)throw cleanup;
                    if(cleanup!=failure)failure.addSuppressed(cleanup);
                }
            } finally {
                if(failure instanceof InterruptedException)Thread.currentThread().interrupt();
            }
        }
    }

    private static final class Failures {
        Throwable first;
        boolean interrupted;
        void add(Throwable error){
            if(error instanceof InterruptedException) {
                if(interrupted)return;
                interrupted=true;
            }
            if(first==null)first=error;else if(first!=error)first.addSuppressed(error);
        }
        void rethrow() throws IOException,InterruptedException {
            if(first instanceof IOException error)throw error;
            if(first instanceof InterruptedException error)throw error;
            if(first instanceof RuntimeException error)throw error;
            if(first instanceof Error error)throw error;
        }
    }

    private static boolean await(Process process,long deadline,Failures failures) {
        while(true) {
            long remaining=deadline-System.nanoTime();
            if(remaining<=0)return false;
            try{return process.waitFor(remaining,TimeUnit.NANOSECONDS);}
            catch(InterruptedException error){failures.add(error);}
            catch(RuntimeException|Error error){failures.add(error);return false;}
        }
    }

    private static void release(Process process) throws IOException,InterruptedException {
        var failures=new Failures();
        if(Thread.interrupted())failures.add(new InterruptedException("Process cleanup interrupted"));
        long deadline=System.nanoTime()+CLEANUP_NANOS;
        try {
            boolean exited=false;
            try{exited=!process.isAlive();}catch(RuntimeException|Error error){failures.add(error);}
            if(!exited) {
                try{process.destroy();}catch(RuntimeException|Error error){failures.add(error);}
                exited=await(process,Math.min(deadline,System.nanoTime()+100_000_000),failures);
            }
            if(!exited) {
                try{process.destroyForcibly();}catch(RuntimeException|Error error){failures.add(error);}
                exited=await(process,deadline,failures);
            }
            if(!exited)failures.add(new IOException("Owned process did not exit within the cleanup deadline"));
            try{process.getOutputStream().close();}catch(IOException|RuntimeException|Error error){failures.add(error);}
            try{process.getInputStream().close();}catch(IOException|RuntimeException|Error error){failures.add(error);}
            try{process.getErrorStream().close();}catch(IOException|RuntimeException|Error error){failures.add(error);}
            failures.rethrow();
        } finally {
            if(failures.interrupted)Thread.currentThread().interrupt();
        }
    }
}
