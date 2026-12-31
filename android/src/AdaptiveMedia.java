package io.github.spinor001.xiugou;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.*;
import java.util.zip.CRC32;

/** Clear HLS and static DASH, using the same foreground task and cancellation as a direct download. */
final class AdaptiveMedia {
    private static final int MAX_MANIFEST=2*1024*1024, MAX_WORKERS=16;
    private static final Pattern RANGE=Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)",Pattern.CASE_INSENSITIVE);
    private final Transfer tx;
    private final URL origin;
    private final File cache;
    private final MessageDigest revision;
    private final Set<HttpURLConnection> sockets=ConcurrentHashMap.newKeySet();
    private final AtomicLong cooldown=new AtomicLong();
    private final AtomicInteger retries=new AtomicInteger();
    private final AtomicBoolean stopping=new AtomicBoolean();

    static boolean supports(String url){
        if(url==null)return false;
        try{
            String path=StreamManifest.resolve(null,url).getPath().toLowerCase(Locale.ROOT);
            return path.endsWith(".m3u8")||path.endsWith(".mpd");
        }catch(IOException ex){return false;}
    }
    static void download(Transfer tx,String url,File dir,File output,int cap)throws Exception{
        List<StreamManifest.Track> tracks=prepare(tx,url,dir,cap);
        tx.check();
        tx.phase="合并音视频";
        if(dir.getUsableSpace()/(tx.externalTree?1:2)<tx.done.get())throw new IOException("请为合并和保存 MP4 预留空间");
        File tmp=new File(dir,"adaptive-mux.tmp");
        Files.deleteIfExists(tmp.toPath());
        try{
            StreamMuxer.write(tx,tracks,tmp);
            tx.check();
            if(tmp.length()==0)throw new IOException("未能生成有效 MP4");
            Files.move(tmp.toPath(),output.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(tmp.toPath());}
    }
    private AdaptiveMedia(Transfer tx,String url,File dir)throws Exception{
        this.tx=tx;
        origin=StreamManifest.resolve(null,url);
        cache=new File(dir,"adaptive-parts");
        revision=MessageDigest.getInstance("SHA-256");
    }
    static List<StreamManifest.Track> prepare(Transfer tx,String url,File dir,int cap)throws Exception{
        if(cap<1||cap>128)throw new IOException("分片连接上限无效");
        AdaptiveMedia job=new AdaptiveMedia(tx,url,dir);
        tx.phase="解析点播清单";tx.total=tx.restoredBytes=tx.activeParts=tx.retries=0;tx.done.set(0);
        List<StreamManifest.Track> tracks=StreamManifest.parse(job.origin,job::manifest);
        job.downloadAll(tracks,Math.min(cap,MAX_WORKERS));
        return tracks;
    }

    private static final class Stop extends IOException{Stop(String s){super(s);}}
    private void check()throws IOException{
        tx.check();
        if(stopping.get())throw new InterruptedIOException("已停止");
    }
    // Local servers explicitly entered by the user are valid sources. A manifest
    // cannot silently redirect its fragments to unrelated private endpoints.
    private void checkDestination(URL url)throws IOException{
        if(origin.getHost().equalsIgnoreCase(url.getHost())&&effectivePort(origin)==effectivePort(url))return;
        for(InetAddress ip:InetAddress.getAllByName(url.getHost())){
            if(ip.isAnyLocalAddress()||ip.isLoopbackAddress()||ip.isLinkLocalAddress()||
                ip.isMulticastAddress()||ip.isSiteLocalAddress()||
                (ip instanceof Inet6Address&&(ip.getAddress()[0]&0xfe)==0xfc))
                throw new Stop(StreamManifest.UNSAFE);
        }
    }
    private static int effectivePort(URL u){return u.getPort()<0?u.getDefaultPort():u.getPort();}
    private void close(HttpURLConnection c){sockets.remove(c);tx.close(c);}
    private void await(long until)throws IOException{
        while(true){
            check();
            long ms=TimeUnit.NANOSECONDS.toMillis(Math.max(cooldown.get(),until)-System.nanoTime());
            if(ms<=0)return;
            try{Thread.sleep(Math.min(100,ms));}
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new InterruptedIOException();}
        }
    }
    private HttpURLConnection open(URL url,StreamManifest.Piece piece)throws IOException{
        for(int i=0;i<=5;i++){
            check();checkDestination(url);
            HttpURLConnection c=(HttpURLConnection)url.openConnection();
            c.setConnectTimeout(10000);c.setReadTimeout(15000);
            c.setInstanceFollowRedirects(false);c.setUseCaches(false);
            c.setRequestProperty("Accept-Encoding","identity");
            if(piece!=null&&piece.start>=0)c.setRequestProperty("Range","bytes="+piece.start+"-"+piece.end());
            tx.track(c);sockets.add(c);
            boolean keep=false;
            try{
                int code=c.getResponseCode();
                if(code==301||code==302||code==303||code==307||code==308){
                    String location=c.getHeaderField("Location");
                    if(location==null)throw new Stop("重定向缺少地址");
                    try{url=StreamManifest.resolve(url,location);}
                    catch(IOException error){throw new Stop(StreamManifest.UNSAFE);}
                    continue;
                }
                if(code==429||code==503){
                    long wait=1;
                    try{wait=Math.max(1,Long.parseLong(c.getHeaderField("Retry-After")));}
                    catch(NumberFormatException ignored){}
                    if(wait>60)throw new Stop("服务器要求稍后重试");
                    cooldown.accumulateAndGet(System.nanoTime()+TimeUnit.SECONDS.toNanos(wait),Math::max);
                }
                if(code==408||code==429||code>=500)throw new IOException("HTTP "+code);
                if(code!=200&&code!=206)throw new Stop("媒体服务器返回 HTTP "+code);
                if(c.getContentEncoding()!=null&&!"identity".equalsIgnoreCase(c.getContentEncoding()))
                    throw new Stop("不支持压缩的点播响应");
                keep=true;return c;
            }finally{if(!keep)close(c);}
        }
        throw new Stop("重定向次数过多");
    }
    private interface Request<T>{T receive(HttpURLConnection c)throws IOException;}
    private <T> T request(URL url,StreamManifest.Piece piece,Request<T> task)throws IOException{
        for(int attempt=0;;attempt++){
            await(attempt==0?0:System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(250L<<(attempt-1)));
            try{
                HttpURLConnection c=open(url,piece);
                try{return task.receive(c);}finally{close(c);}
            }catch(Stop|Transfer.BudgetExceeded ex){throw ex;}
            catch(IOException ex){
                check();
                if(attempt>=4)throw new IOException("点播请求重试失败，可稍后继续",ex);
                tx.retries=retries.incrementAndGet();
            }
        }
    }
    private StreamManifest.DocumentText manifest(URL url)throws IOException{
        return request(url,null,c->{
            long length=c.getContentLengthLong();
            if(c.getResponseCode()!=200||length>MAX_MANIFEST)throw new Stop("清单不完整或过大");
            try(InputStream in=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
                byte[] buf=new byte[16384];int n;
                while(length<0||out.size()<length){
                    n=tx.readNetwork(in,buf,length<0?buf.length:(int)Math.min(buf.length,length-out.size()));
                    if(n<0)break;
                    check();
                    if(out.size()+n>MAX_MANIFEST)throw new Stop("清单过大");
                    out.write(buf,0,n);
                }
                if(length>=0&&length!=out.size())throw new EOFException();
                byte[] bytes=out.toByteArray();
                revision.update(c.getURL().toString().getBytes(StandardCharsets.UTF_8));revision.update((byte)0);
                revision.update(bytes);revision.update((byte)0);
                String text=new String(bytes,StandardCharsets.UTF_8);
                if(text.startsWith("\uFEFF"))text=text.substring(1);
                return new StreamManifest.DocumentText(c.getURL(),text);
            }
        });
    }

    private static void move(File from,File to)throws IOException{
        Files.move(from.toPath(),to.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
    }
    private void checkCache()throws IOException{
        Files.createDirectories(cache.toPath());
        byte[] current=revision.digest();
        File fingerprint=new File(cache,"manifest");
        if(fingerprint.isFile()&&fingerprint.length()==current.length&&
            Arrays.equals(Files.readAllBytes(fingerprint.toPath()),current))return;
        File[] old=cache.listFiles();
        if(old==null)throw new IOException("无法打开分片目录");
        for(File file:old)if(file.isFile())Files.delete(file.toPath());
        File tmp=new File(cache,"manifest.new");
        Files.write(tmp.toPath(),current);move(tmp,fingerprint);
    }
    private static File marker(File file){return new File(file.getPath()+".ok");}
    private boolean reusable(File file)throws IOException{
        File mark=marker(file);
        if(!file.isFile()||!mark.isFile()||mark.length()!=12)return false;
        try(DataInputStream meta=new DataInputStream(new FileInputStream(mark))){
            if(meta.readLong()!=file.length())return false;
            CRC32 crc=new CRC32();
            try(InputStream in=new FileInputStream(file)){
                byte[] buf=new byte[65536];int n;
                while((n=in.read(buf))!=-1){check();crc.update(buf,0,n);}
            }
            return meta.readInt()==(int)crc.getValue();
        }
    }
    // For small single-file playlists only, allow an origin that ignores Range.
    private long validate(HttpURLConnection c,StreamManifest.Piece p)throws IOException{
        int code=c.getResponseCode();
        long length=c.getContentLengthLong();
        if(p.start<0){
            if(code!=200)throw new Stop("分片响应不完整");
            return length;
        }
        if(code==200){
            if(length<=p.end()||length>16*1024*1024)throw new Stop("服务器不支持清单需要的字节范围");
        }else{
            Matcher m=RANGE.matcher(String.valueOf(c.getHeaderField("Content-Range")));
            try{
                if(!m.matches()||Long.parseLong(m.group(1))!=p.start||Long.parseLong(m.group(2))!=p.end()
                    ||Long.parseLong(m.group(3))<=p.end()||length>=0&&length!=p.length)
                    throw new Stop("清单分片范围错误");
            }catch(NumberFormatException e){throw new Stop("清单分片范围错误");}
        }
        return p.length;
    }
    private void downloadPiece(StreamManifest.Piece p)throws IOException{
        File tmp=new File(p.file.getPath()+".new"),ok=marker(p.file);
        Files.deleteIfExists(ok.toPath());
        request(p.url,p,c->{
            long expected=validate(c,p);
            boolean slice=p.start>=0&&c.getResponseCode()==200,complete=false;
            if(expected>0&&expected>cache.getUsableSpace())throw new Stop("分片存储空间不足");
            long count=0;
            CRC32 crc=new CRC32();
            try{
                try(InputStream in=c.getInputStream();FileOutputStream out=new FileOutputStream(tmp)){
                    byte[] buf=new byte[32768];
                    for(long skip=slice?p.start:0;skip>0;){
                        check();
                        int n=tx.readNetwork(in,buf,(int)Math.min(skip,buf.length));if(n<0)throw new EOFException();
                        skip-=n;
                    }
                    while(expected<0||count<expected){
                        check();
                        int n=tx.readNetwork(in,buf,expected<0?buf.length:(int)Math.min(buf.length,expected-count));
                        if(n<0)break;
                        out.write(buf,0,n);crc.update(buf,0,n);count+=n;tx.done.addAndGet(n);
                    }
                    if(count==0||expected>=0&&count!=expected)throw new EOFException();
                    if(!slice&&in.read()!=-1)throw new Stop("分片长度超出请求范围");
                }
                move(tmp,p.file);
                try(DataOutputStream meta=new DataOutputStream(new FileOutputStream(ok))){
                    meta.writeLong(count);meta.writeInt((int)crc.getValue());
                }
                complete=true;return null;
            }finally{
                if(!complete){tx.done.addAndGet(-count);Files.deleteIfExists(tmp.toPath());}
            }
        });
    }
    private void downloadAll(List<StreamManifest.Track> tracks,int limit)throws Exception{
        tx.phase="校验点播缓存";
        checkCache();
        ArrayDeque<StreamManifest.Piece> queue=new ArrayDeque<>();
        int count=0;
        long restored=0;
        for(StreamManifest.Track t:tracks)for(StreamManifest.Piece p:t.parts){
            check();
            p.file=new File(cache,count++ + ".seg");
            if(reusable(p.file))restored=Math.addExact(restored,p.file.length());
            else queue.add(p);
        }
        tx.restoredBytes=restored;tx.done.set(restored);
        ExecutorService pool=Executors.newFixedThreadPool(Math.min(limit,Math.max(1,queue.size())));
        CompletionService<Void> completions=new ExecutorCompletionService<>(pool);
        int finished=count-queue.size();
        try{
            while(finished<count){
                check();
                while(tx.activeParts<limit&&!queue.isEmpty()){
                    StreamManifest.Piece p=queue.remove();
                    completions.submit(()->{downloadPiece(p);return null;});
                    tx.activeParts++;
                }
                tx.phase="下载点播分片 · "+finished+"/"+count;
                Future<Void> task=completions.poll(150,TimeUnit.MILLISECONDS);
                if(task!=null){
                    task.get();tx.activeParts--;finished++;
                }
            }
        }catch(ExecutionException ex){
            if(ex.getCause() instanceof IOException)throw (IOException)ex.getCause();
            throw new IOException("分片下载异常",ex);
        }finally{
            stopping.set(true);pool.shutdownNow();
            for(HttpURLConnection c:sockets)c.disconnect();
            boolean interrupted=Thread.interrupted();
            while(!pool.isTerminated()){
                try{pool.awaitTermination(250,TimeUnit.MILLISECONDS);}
                catch(InterruptedException e){interrupted=true;}
            }
            tx.activeParts=0;
            if(interrupted)Thread.currentThread().interrupt();
        }
        tx.total=tx.done.get();
    }
}
