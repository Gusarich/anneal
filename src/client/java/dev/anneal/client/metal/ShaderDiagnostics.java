package dev.anneal.client.metal;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

/** Optional bounded observer; a read-only/full diagnostics directory cannot break rendering. */
final class ShaderDiagnostics {
    static final LongAdder dropped=new LongAdder(),failures=new LongAdder();
    private static final ThreadPoolExecutor writer=new ThreadPoolExecutor(0,1,10,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8),r->{var t=new Thread(r,"Anneal shader diagnostics");t.setDaemon(true);return t;},
            (r,e)->dropped.increment());
    static void enqueue(String json){
        if(!Boolean.getBoolean("anneal.dumpShaders"))return;
        if(json.length()>2*1024*1024){dropped.increment();return;}
        writer.execute(()->{
            try{
                byte[] bytes=json.getBytes(StandardCharsets.UTF_8);
                String key=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                Path dir=net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve("anneal/shaders");
                Files.createDirectories(dir);
                Files.write(dir.resolve(key+".json"),bytes,StandardOpenOption.CREATE,StandardOpenOption.TRUNCATE_EXISTING);
            }catch(Exception e){failures.increment();}
        });
    }
}
