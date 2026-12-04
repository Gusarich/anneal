package dev.anneal.client;

import dev.anneal.client.play.FrameWindowStats;
import dev.anneal.client.play.PlayRecorder;
import dev.anneal.client.bench.FrameCapture;
import dev.anneal.client.metal.MetalMetrics;
import dev.anneal.client.support.AnnealMode;
import dev.anneal.client.support.Notices;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * Frame-rate overlay with a ten-second rolling window.
 *
 * <p>"Game" uses {@code Minecraft.renderFrame} start-to-start intervals, the benchmark harness
 * definition. "Screen" uses intervals between successive frames that the display reported as
 * presented ({@code MTLDrawable.presentedTime}, drained once per second), so it
 * shows repeated or dropped frames that the game-side cadence can hide, or vice versa. Each line
 * shows the frames in the last second, the average, and the 1% and 0.1% lows; the Screen line also shows held frames per
 * minute and the 0.1% low over the last 60 s (see {@link #heldPerMinute}). The render thread
 * only stores timestamps and draws cached text; sorting and formatting run twice per second on a
 * background thread.
 */
public final class FrameStatsOverlay {
    private static final long WINDOW_NANOS=10_000_000_000L,STALE_NANOS=3_000_000_000L;
    private static final int CAPACITY=1<<15,MASK=CAPACITY-1,MAX_SCAN=CAPACITY-4096,STRIDE=14;
    private static final long[] intervals=new long[CAPACITY],ends=new long[CAPACITY];
    private static final long[] shownIntervals=new long[CAPACITY],shownEnds=new long[CAPACITY];
    private static final FrameWindowStats stats=new FrameWindowStats(CAPACITY),shownStats=new FrameWindowStats(CAPACITY),
        shownStats60=new FrameWindowStats(CAPACITY);
    private static final long MINUTE_NANOS=60_000_000_000L;
    private static final long[] scratch=new long[CAPACITY];
    private static volatile long head,shownHead;
    private static volatile boolean enabled=false;
    private static volatile boolean launchAllowed=false;
    /** Anneal settings' HUD: off | fps (one line) | full (game and screen lines, held frames, Anneal's notices). */
    private static volatile String mode="full";
    /** top_left | top_right | bottom_left | bottom_right */
    private static volatile String corner="top_left";
    private static volatile String[] lines=new String[0];
    private static long previousStart,lastShown;
    private static long lastPresentationGeneration=Long.MIN_VALUE;
    private static volatile long lastPresentedArrival;
    private static long presentationDrain;
    private static boolean ownPresentationFeed;
    private static String presentationFailure;
    private static ScheduledExecutorService refresher;
    private static String[] measuredLines=new String[0];
    private static int[] measuredWidths=new int[0];

    private FrameStatsOverlay(){}

    /** Render thread, at the start of every rendered frame. */
    public static void frameStart(long now){
        updatePresentationFeed(now);
        if(previousStart!=0){
            long h=head;
            int i=(int)(h&MASK);
            intervals[i]=now-previousStart;
            ends[i]=now;
            head=h+1;
        }
        previousStart=now;
        if(refresher==null&&enabled&&!"off".equals(mode))startRefresher();
    }

    /** Render thread: presentation rows ({@value #STRIDE} longs each) from the recorder or the HUD observer. */
    public static void presented(long[] rows){
        presented(rows,MetalMetrics.presentationGeneration());
    }

    static void presented(long[] rows,long generation){
        presentationBoundary(generation);
        if(rows==null||rows.length<STRIDE)return;
        int n=rows.length/STRIDE,k=0;
        long[] times=new long[n];
        for(int i=0;i<n;i++){
            long presentedTime=rows[i*STRIDE+3];
            if(rows[i*STRIDE+5]!=0&&presentedTime>0)times[k++]=presentedTime;
        }
        Arrays.sort(times,0,k);
        long h=shownHead,previousShown=lastShown;
        for(int i=0;i<k;i++){
            long t=times[i];
            if(t<=lastShown)continue;
            if(lastShown!=0){
                int slot=(int)(h&MASK);
                shownIntervals[slot]=t-lastShown;
                shownEnds[slot]=t;
                h++;
            }
            lastShown=t;
        }
        shownHead=h;
        if(lastShown>previousShown)lastPresentedArrival=System.nanoTime();
    }

    private static void presentationBoundary(long generation){
        if(generation==lastPresentationGeneration)return;
        lastPresentationGeneration=generation;
        lastShown=0;
        lastPresentedArrival=0;
    }

    private static void updatePresentationFeed(long now) {
        boolean wanted = enabled && "full".equals(mode) && AnnealMode.active();
        try {
            if (wanted) presentationBoundary(MetalMetrics.presentationGeneration());
            // Full captures own their samples, even when their overlay is hidden.
            if (dev.anneal.BuildProfile.DEVELOPMENT && wanted) wanted = !FrameCapture.isActive() && !PlayRecorder.drainsNative();
            if (!wanted || presentationFailure != null) {
                if (ownPresentationFeed) {
                    MetalMetrics.stopPresentationFeed();
                    ownPresentationFeed = false;
                    presentationBoundary(MetalMetrics.presentationGeneration());
                }
                return;
            }
            if (!ownPresentationFeed) {
                if (!MetalMetrics.startPresentationFeed()) return;
                ownPresentationFeed = true;
                presentationBoundary(MetalMetrics.presentationGeneration());
                presentationDrain = now;
            }
            MetalMetrics.presentationFrame(now);
            if (now - presentationDrain >= 1_000_000_000L) {
                presentationDrain = now;
                presented(MetalMetrics.drainPresentationFeed());
            }
        } catch (RuntimeException | LinkageError e) {
            presentationFailure = e.toString();
            try { MetalMetrics.stopPresentationFeed(); } catch (RuntimeException | LinkageError ignored) {}
            ownPresentationFeed = false;
            Notices.warn("hud-presentations", "Screen frame statistics are unavailable", presentationFailure);
        }
    }

    public static com.google.gson.JsonObject presentationDiagnostics() {
        var out = new com.google.gson.JsonObject();
        out.addProperty("enabled", ownPresentationFeed);
        out.addProperty("disabled_reason", presentationFailure);
        return out;
    }

    /** Launch constraints also apply to later HUD controls and keybind toggles. */
    public static void configure(boolean allowed){
        launchAllowed=allowed;
        setEnabled(allowed);
    }

    public static void setEnabled(boolean on){
        enabled=on&&launchAllowed;
        if(!enabled)lines=new String[0];
        updateDisplayGuard();
    }

    public static boolean toggle(){
        setEnabled(!enabled);
        return enabled;
    }

    public static void setMode(String m){
        mode=m;
        if("off".equals(m))lines=new String[0];
        updateDisplayGuard();
    }

    public static String mode(){return mode;}

    public static void setCorner(String c){corner=c;}

    private static void updateDisplayGuard(){
        dev.anneal.client.play.DisplayPathGuard.setEnabled(launchAllowed&&enabled&&!"off".equals(mode));
    }

    public static void extract(GuiGraphicsExtractor graphics,DeltaTracker delta){
        String[] shown=lines;
        if(!enabled||"off".equals(mode)||shown.length==0)return;
        var minecraft=Minecraft.getInstance();
        if(minecraft.gui.hud.isHidden()||minecraft.getDebugOverlay().showDebugScreen())return;
        var font=minecraft.font;
        if(shown!=measuredLines){
            int[] widths=new int[shown.length];
            for(int i=0;i<shown.length;i++)widths[i]=font.width(shown[i]);
            measuredWidths=widths;
            measuredLines=shown;
        }
        int step=font.lineHeight+3;
        boolean right=corner.endsWith("right"),bottom=corner.startsWith("bottom");
        int gw=graphics.guiWidth(),gh=graphics.guiHeight();
        for(int i=0;i<shown.length;i++){
            int w=measuredWidths[i]+4;
            int x=right?gw-1-w:1;
            int y=bottom?gh-1-(shown.length-i)*step:1+i*step;
            graphics.fill(x,y,x+w,y+font.lineHeight+2,0x90505050);
            int color=shown[i].startsWith("Anneal:")?0xFFFFE080:0xFFE0E0E0;
            graphics.text(font,shown[i],x+2,y+2,color,false);
        }
    }

    private static void startRefresher(){
        refresher=Executors.newSingleThreadScheduledExecutor(task->{
            Thread thread=new Thread(task,"Anneal FPS overlay");
            thread.setDaemon(true);
            return thread;
        });
        refresher.scheduleAtFixedRate(FrameStatsOverlay::refresh,500,500,TimeUnit.MILLISECONDS);
    }

    private static void refresh(){
        try{
            if(!enabled||"off".equals(mode)){lines=new String[0];return;}
            long now=System.nanoTime();
            var game=stats.summarize(intervals,ends,head,now,WINDOW_NANOS,MAX_SCAN);
            FrameWindowStats.Summary screen=null;
            long sh=shownHead;
            if(sh>1){
                // Native presentation times define the interval window. Arrival time uses the Java clock.
                long newest=shownEnds[(int)((sh-1)&MASK)];
                if(lastPresentedArrival!=0&&now-lastPresentedArrival<STALE_NANOS)screen=shownStats.summarize(shownIntervals,shownEnds,sh,newest,WINDOW_NANOS,MAX_SCAN);
            }
            if(game==null){lines=new String[0];return;}
            String held=screen==null?"":heldPerMinute(sh);
            String guard=dev.anneal.client.play.DisplayPathGuard.warning();
            if("fps".equals(mode)){lines=new String[]{game.lastSecond()+" FPS"};return;}
            String[] base=screen==null?new String[]{line("",game)}:new String[]{line("Game ",game),line("Screen ",screen)+held};
            if(guard!=null){base=Arrays.copyOf(base,base.length+1);base[base.length-1]=guard;}
            int problems=dev.anneal.client.support.Notices.problems();
            if(problems>0){base=Arrays.copyOf(base,base.length+1);base[base.length-1]="Anneal: "+problems+(problems==1?" notice":" notices")+" to read";}
            lines=base;
        }catch(Throwable t){
            lines=new String[0];
        }
    }

    /**
     * Over the last 60 s of presented frames: held frames per minute (intervals over 1.5 display periods, the period
     * being the median interval) and the 60 s 0.1% low. The VSync 0.1% low counts held refreshes: at 240 Hz it stays near
     * 120 while more than 1 in 1,000 frames is held, so held/min is the number to watch (goal: under about 0.6/min).
     */
    private static String heldPerMinute(long sh){
        long newest=shownEnds[(int)((sh-1)&MASK)];
        int n=0;
        for(long h=sh-1;h>=0&&h>=sh-MAX_SCAN;h--){
            int i=(int)(h&MASK);
            if(newest-shownEnds[i]>=MINUTE_NANOS)break;
            scratch[n++]=shownIntervals[i];
        }
        if(n<60)return "";
        long total=0;
        for(int i=0;i<n;i++)total+=scratch[i];
        Arrays.sort(scratch,0,n);
        long period=scratch[n/2];
        int held=0;
        for(int i=0;i<n;i++)if(scratch[i]*2>period*3)held++;
        double minutes=total/6e10;
        var minute=shownStats60.summarize(shownIntervals,shownEnds,sh,newest,MINUTE_NANOS,MAX_SCAN);
        return String.format(Locale.ROOT,"  held %.1f/min",minutes>0?held/minutes:0)
            +(minute!=null&&total>=MINUTE_NANOS*9/10?String.format(Locale.ROOT,"  60s 0.1%% %.0f",minute.low01()):"");
    }

    private static String line(String label,FrameWindowStats.Summary s){
        return String.format(Locale.ROOT,"%s%d FPS  avg %.0f  1%% %.0f  0.1%% %.0f",label,s.lastSecond(),s.average(),s.low1(),s.low01());
    }
}
