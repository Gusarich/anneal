package dev.anneal.client.play;

import java.util.Arrays;

/**
 * Rolling-window frame statistics over a ring of frame intervals.
 *
 * <p>A low is the reciprocal mean of the slowest {@code ceil(n / divisor)} intervals, the
 * benchmark contract for 1% ({@code divisor = 100}) and 0.1% ({@code divisor = 1000}) lows.
 * Instances own a scratch array and must be used from one thread.
 */
public final class FrameWindowStats {
    public record Summary(int frames,int lastSecond,double average,double low1,double low01){}

    private final long[] scratch;

    public FrameWindowStats(int capacity){scratch=new long[capacity];}

    /**
     * Summarizes the newest intervals whose end lies within {@code windowNanos} of {@code now}.
     *
     * @param intervals ring of interval lengths, power-of-two length
     * @param ends ring of interval end timestamps, same length
     * @param head number of intervals ever written; slot {@code (head - 1) & mask} is the newest
     * @param maxScan upper bound on entries read, kept below the ring length so a concurrent
     *     writer cannot overwrite an entry while it is being read
     * @return the summary, or {@code null} when fewer than two intervals are in the window
     */
    public Summary summarize(long[] intervals,long[] ends,long head,long now,long windowNanos,int maxScan){
        int mask=intervals.length-1;
        long limit=Math.min(head,Math.min(maxScan,scratch.length));
        int n=0,lastSecond=0;
        long total=0;
        for(long k=0;k<limit;k++){
            int index=(int)((head-1-k)&mask);
            long age=now-ends[index];
            if(age>windowNanos)break;
            long interval=intervals[index];
            scratch[n++]=interval;
            total+=interval;
            if(age<1_000_000_000L)lastSecond++;
        }
        if(n<2||total<=0)return null;
        Arrays.sort(scratch,0,n);
        return new Summary(n,lastSecond,n*1e9/total,low(scratch,n,100),low(scratch,n,1000));
    }

    /** Reciprocal mean, in frames per second, of the slowest {@code ceil(n / divisor)} sorted intervals. */
    public static double low(long[] sortedAscending,int n,int divisor){
        int k=Math.max(1,(n+divisor-1)/divisor);
        long sum=0;
        for(int i=n-k;i<n;i++)sum+=sortedAscending[i];
        return sum<=0?0:k*1e9/sum;
    }
}
