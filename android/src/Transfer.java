package io.github.spinor001.xiugou;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.*;
import java.util.zip.CRC32;

final class Transfer {
    private static final int MAX_PARTS=128, RETRIES=5, MIN_BLOCK=512*1024, MAX_BLOCKS=65536;
    private static final Pattern RANGE=Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)",Pattern.CASE_INSENSITIVE);
    private static final Pattern AUTH_PARAM=Pattern.compile(
        "token|access_token|auth|auth_key|auth_token|ticket|sig|sign|signature|expires|expiry|"+
        "timestamp|nonce|policy|key-pair-id|awsaccesskeyid|x-(?:amz|goog)-[a-zA-Z0-9_-]+",
        Pattern.CASE_INSENSITIVE);
    volatile boolean cancelled;
    volatile String phase="排队中";
    volatile int activeParts, retries;
    volatile long total, restoredBytes;
    final AtomicLong done=new AtomicLong();
    final AtomicLong used=new AtomicLong();
    volatile long limitBps,budget;
    volatile int priority=-1;
    boolean allowReplacement,externalTree;
    private long reserved,rate,lastRefill,btRead;
    private double credit;
    private final Set<HttpURLConnection> sockets=ConcurrentHashMap.newKeySet();

    static final class BudgetExceeded extends IOException {
        BudgetExceeded(){super("已达任务流量预算，请提高预算后继续");}
    }
    // One shared token bucket per task, including concurrent ranges, retries and VOD pieces.
    // Reserve before reading, so N workers cannot all consume the last N copies of a quota.
    private synchronized int reserve(int requested)throws IOException{
        while(true){
            check();
            long ceiling=budget;
            long remaining=ceiling>0?ceiling-used.get()-reserved:Long.MAX_VALUE;
            if(remaining<=0&&reserved==0)throw new BudgetExceeded();
            long now=System.nanoTime(),bps=limitBps;
            if(rate!=bps){rate=bps;credit=0;lastRefill=now;}
            int n=(int)Math.max(0,Math.min(remaining,requested));
            if(rate>0){
                credit=Math.min(Math.max(1,rate/10.0),credit+Math.max(0,now-lastRefill)*1e-9*rate);
                lastRefill=now;
                n=(int)Math.min(n,Math.max(1,rate/20));
            }
            if(n>0&&(rate==0||credit>=n)){
                if(rate>0)credit-=n;
                reserved+=n;
                return n;
            }
            long ms=n==0?20:Math.max(1,(long)Math.ceil((n-credit)*1000/rate));
            try{wait(Math.min(100,ms));}catch(InterruptedException e){
                Thread.currentThread().interrupt();throw new InterruptedIOException("已取消");
            }
        }
    }
    int readNetwork(InputStream in,byte[] buffer,int requested)throws IOException{
        check();
        if(requested==0)return 0;
        if(limitBps==0&&budget==0){
            int n=in.read(buffer,0,requested);
            if(n>0)used.addAndGet(n);
            return n;
        }
        int allowed=reserve(requested),n=0;
        try{n=in.read(buffer,0,allowed);return n;}
        finally{
            synchronized(this){
                reserved-=allowed;
                if(n>0)used.addAndGet(n);
                if(rate>0)credit+=allowed-Math.max(0,n);
                if(n<allowed)notifyAll();
            }
        }
    }
    void accountBt(long cumulative)throws IOException{
        if(cumulative<0)return;
        long delta=cumulative>=btRead?cumulative-btRead:cumulative;
        btRead=cumulative;
        long charged=used.addAndGet(delta);
        if(budget>0&&charged>budget)throw new BudgetExceeded();
    }
    String verify(File file,String expected)throws Exception{
        if(expected==null||expected.isEmpty())return "";
        if(!expected.matches("(?i)[0-9a-f]{64}"))throw new IOException("SHA-256 应为 64 位十六进制字符");
        phase="校验 SHA-256";
        MessageDigest hash=MessageDigest.getInstance("SHA-256");
        try(InputStream in=new FileInputStream(file)){
            byte[] buf=new byte[131072];int n;
            while((n=in.read(buf))!=-1){check();hash.update(buf,0,n);}
        }
        StringBuilder text=new StringBuilder();
        for(byte b:hash.digest())text.append(String.format(Locale.ROOT,"%02x",b&255));
        if(!expected.equalsIgnoreCase(text.toString()))throw new IOException("SHA-256 校验不一致，未发布文件，请检查校验值或替换链接");
        return text.toString();
    }
    void check() throws IOException {
        if(cancelled||Thread.currentThread().isInterrupted())throw new InterruptedIOException("已取消");
    }
    void cancel(){
        cancelled=true;
        new Thread(this::disconnect).start();
    }
    private void disconnect(){for(HttpURLConnection c:sockets)c.disconnect();}
    void track(HttpURLConnection c)throws IOException{
        sockets.add(c);
        // A network-loss callback may have run between openConnection and registration.
        if(cancelled){
            close(c);
            throw new InterruptedIOException("已取消");
        }
    }
    private HttpURLConnection connect(String url,long start,long end,String validator)throws IOException{
        check();
        HttpURLConnection c=(HttpURLConnection)new URL(url).openConnection();
        c.setConnectTimeout(12000);c.setReadTimeout(20000);
        c.setUseCaches(false);
        c.setRequestProperty("Accept-Encoding","identity");
        if(start>=0)c.setRequestProperty("Range","bytes="+start+"-"+end);
        if(validator!=null)c.setRequestProperty("If-Range",validator);
        track(c);
        return c;
    }
    void close(HttpURLConnection c){sockets.remove(c);c.disconnect();}

    // A changed object, ignored range or invalid response must never be spliced into a file.
    private static final class InvalidRange extends IOException {}
    private static final class Fatal extends IOException {Fatal(String message){super(message);}}
    private static final class RetryLater extends IOException {
        final long delay;
        RetryLater(String message,long delay){super(message);this.delay=delay;}
    }
    private static IOException status(HttpURLConnection c,int code){
        String message="HTTP "+code;
        if(code!=408&&code!=425&&code!=429&&code!=500&&code!=502&&code!=503&&code!=504)
            return new Fatal(message);
        String after=c.getHeaderField("Retry-After");
        long delay=0;
        if(after!=null){
            try{delay=TimeUnit.SECONDS.toMillis(Long.parseLong(after.trim()));}
            catch(NumberFormatException e){delay=c.getHeaderFieldDate("Retry-After",0)-System.currentTimeMillis();}
        }
        if(delay>60000)return new Fatal(message+"，服务器要求稍后重试");
        return new RetryLater(message,delay);
    }
    private static long delay(IOException ex,int attempts){
        return Math.max(250L<<(attempts-1),ex instanceof RetryLater?((RetryLater)ex).delay:0);
    }
    private static String validator(HttpURLConnection c){
        String tag=c.getHeaderField("ETag");
        if(tag!=null&&tag.matches("\"[^\"\\s]*\""))return tag;
        return c.getLastModified()>0?c.getHeaderField("Last-Modified"):null;
    }
    private static long range(HttpURLConnection c,long a,long b)throws InvalidRange {
        Matcher m=RANGE.matcher(String.valueOf(c.getHeaderField("Content-Range")));
        String encoding=c.getContentEncoding();
        try{
            if(!m.matches()||Long.parseLong(m.group(1))!=a||Long.parseLong(m.group(2))!=b||
                (encoding!=null&&!"identity".equalsIgnoreCase(encoding))||
                (c.getContentLengthLong()>=0&&c.getContentLengthLong()!=b-a+1))throw new InvalidRange();
            long size=Long.parseLong(m.group(3));
            if(size<=b||size>Long.MAX_VALUE/2)throw new InvalidRange();
            return size;
        }catch(NumberFormatException e){throw new InvalidRange();}
    }
    private void space(File file,long size,long reusable)throws Fatal{
        // MediaStore publishes a second copy before the private staging file can be deleted.
        if(size<=0)return;
        long free=file.getAbsoluteFile().getParentFile().getUsableSpace();
        long publish=externalTree?0:size;
        if(free<publish||free-publish<size-reusable)throw new Fatal("空间不足，请为下载文件和保存副本预留空间");
    }
    private void sleep(long ms)throws IOException{
        while(ms>0){
            check();
            long step=Math.min(100,ms);
            try{Thread.sleep(step);}catch(InterruptedException e){
                Thread.currentThread().interrupt();throw new InterruptedIOException("已取消");
            }
            ms-=step;
        }
    }

    // One writer per block. A checkpoint may also snapshot a verified partial prefix.
    private static final class Block {
        final long start,end;
        final CRC32 crc=new CRC32();
        long next;
        int failures;
        Block(long start,long end){this.start=this.next=start;this.end=end;}
        synchronized void append(byte[] buf,int n){crc.update(buf,0,n);next+=n;}
        synchronized void save(DataOutputStream out)throws IOException{
            out.writeLong(next);out.writeInt((int)crc.getValue());
        }
        void restore(RandomAccessFile in,DataInputStream meta,byte[] buf)throws IOException{
            long pos=meta.readLong();
            int expected=meta.readInt();
            if(pos<=start||pos>end||pos>in.length())return;
            in.seek(start);
            while(next<pos){
                int n=(int)Math.min(buf.length,pos-next);
                in.readFully(buf,0,n);append(buf,n);
            }
            if((int)crc.getValue()!=expected){crc.reset();next=start;}
        }
    }

    // An ETag does not identify a resource across arbitrary URLs. Match the Linux
    // renewal policy, retaining non-credential parameters byte-for-byte in order.
    static String resource(String url){
        int hash=url.indexOf('#');
        if(hash>=0)url=url.substring(0,hash);
        int q=url.indexOf('?');
        if(q<0)return url;
        StringBuilder result=new StringBuilder(url.substring(0,q));
        char join='?';
        for(String part:url.substring(q+1).split("&")){
            if(part.isEmpty())continue;
            int equal=part.indexOf('=');
            String key=equal<0?part:part.substring(0,equal);
            if(AUTH_PARAM.matcher(key).matches())continue;
            result.append(join).append(part);
            join='&';
        }
        return result.toString();
    }
    private final class Plan {
        final File file,meta;
        final String url,tag,target;
        final Block[] blocks;
        final byte[] identity,renewal;
        volatile DownloadName firstBlock;
        Plan(String url,File file,String tag,URL resolved)throws Exception{
            this.url=url;this.file=file;this.tag=tag;
            meta=new File(file.getPath()+".resume");
            long step=Math.max(MIN_BLOCK,(total+MAX_BLOCKS-1)/MAX_BLOCKS);
            blocks=new Block[(int)((total+step-1)/step)];
            for(int i=0;i<blocks.length;i++)blocks[i]=new Block(i*step,Math.min(total,(i+1)*step));
            identity=MessageDigest.getInstance("SHA-256").digest(
                ("v1\n"+url+"\n"+tag+"\n"+total+"\n"+step).getBytes(StandardCharsets.UTF_8));
            target=resource(resolved.toExternalForm());
            String key=resource(url)+"\n"+target;
            renewal=tag!=null&&tag.startsWith("\"")?MessageDigest.getInstance("SHA-256").digest(
                ("renew\n"+key+"\n"+tag+"\n"+total+"\n"+step).getBytes(StandardCharsets.UTF_8)):null;
        }
        void prepare()throws IOException{
            boolean restored=false;
            long reusable=0;
            long original=identity.length+12L*blocks.length;
            boolean extended=meta.length()==original+identity.length;
            if(tag!=null&&file.isFile()&&file.length()<=total&&meta.isFile()&&(extended||meta.length()==original)){
                phase="校验已有分块";
                try(DataInputStream in=new DataInputStream(new BufferedInputStream(new FileInputStream(meta)));
                    RandomAccessFile data=new RandomAccessFile(file,"r")){
                    byte[] key=new byte[identity.length];in.readFully(key);
                    byte[] second=extended?new byte[identity.length]:null;
                    if(extended)in.readFully(second);
                    boolean sameResource=renewal!=null&&Arrays.equals(renewal,second);
                    if(Arrays.equals(identity,key)&&(!extended||sameResource)||allowReplacement&&sameResource){
                        byte[] buf=new byte[65536];
                        for(Block b:blocks){
                            check();
                            b.restore(data,in,buf);
                            reusable+=b.next-b.start;
                        }
                        restored=true;
                    }
                }
            }
            if(!restored){
                check();
                reset(file,meta);
            }
            space(file,total,reusable);
            restoredBytes=reusable;
            done.set(reusable);
        }
        // Sync staged bytes before publishing an atomic snapshot. Unvalidated URLs
        // can use ranges in one session, but their data is never resumed across runs.
        void save()throws IOException{
            if(tag==null)return;
            File tmp=new File(meta.getPath()+".new");
            try(FileOutputStream stream=new FileOutputStream(tmp);
                DataOutputStream out=new DataOutputStream(new BufferedOutputStream(stream))){
                out.write(identity);
                if(renewal!=null)out.write(renewal);
                for(Block b:blocks)b.save(out);
                out.flush();
                try(RandomAccessFile data=new RandomAccessFile(file,"rw")){data.getFD().sync();}
                stream.getFD().sync();
            }
            Files.move(tmp.toPath(),meta.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }
        void read(Block b,long end)throws IOException{
            HttpURLConnection c=connect(url,b.next,end-1,tag);
            try{
                int code=c.getResponseCode();
                if(code==200||code==416)throw new InvalidRange();
                if(code!=206)throw status(c,code);
                if(renewal!=null&&!target.equals(resource(c.getURL().toExternalForm())))throw new InvalidRange();
                String actual=tag==null?null:c.getHeaderField(tag.startsWith("\"")?"ETag":"Last-Modified");
                if(range(c,b.next,end-1)!=total||(actual!=null&&!tag.equals(actual)))throw new InvalidRange();
                if(b.start==0)firstBlock=DownloadName.from(c);
                copy(c,file,b,end);
            }finally{close(c);}
        }
    }
    private static void reset(File file,File meta)throws IOException{
        Files.deleteIfExists(meta.toPath());
        try(RandomAccessFile out=new RandomAccessFile(file,"rw")){out.setLength(0);}
    }
    private void copy(HttpURLConnection c,File file,Block b,long end)throws IOException{
        try(InputStream in=c.getInputStream();RandomAccessFile out=new RandomAccessFile(file,"rw")){
            out.seek(b.next);
            byte[] buf=new byte[32768];
            while(true){
                check();
                if(b.next==end)break;
                int n=readNetwork(in,buf,(int)Math.min(buf.length,end-b.next));
                if(n<0)break;
                // Do not persist the final cursor until the actual length is confirmed.
                if(n>end-b.next||(n==end-b.next&&in.read()!=-1))throw new InvalidRange();
                if(end==Long.MAX_VALUE&&(b.next%(4*1024*1024)<n))space(file,b.next+n,b.next);
                out.write(buf,0,n);b.append(buf,n);done.addAndGet(n);
                if(b.next==end)break;
            }
            if(end!=Long.MAX_VALUE&&b.next!=end)throw new EOFException("传输中断");
        }
    }

    private static final class Attempt {
        final Block block;
        final long requested;
        IOException error;
        long elapsed,bytes;
        Attempt(Block b,long requested){block=b;this.requested=requested;}
        Attempt run(Plan plan){
            long started=System.nanoTime();
            long before=block.next;
            try{plan.read(block,before+requested);}catch(IOException e){error=e;}
            elapsed=Math.max(1,System.nanoTime()-started);
            bytes=block.next-before;
            return this;
        }
    }
    // Estimate aggregate throughput over a group of completed requests. Back off
    // on overload or falling throughput. In-flight ranges finish without being discarded.
    private static final class Window {
        final int cap;
        int target,count,steady;
        long duration,bytes;
        double previous;
        Window(int cap){this.cap=cap;target=Math.min(8,cap);}
        void failed(){
            target=Math.max(1,target/2);count=steady=0;duration=bytes=0;previous=0;
        }
        void sample(Attempt a){
            duration+=a.elapsed;bytes+=a.bytes;
            if(++count<Math.max(2,target/2))return;
            double rate=target*(double)bytes/duration;
            if(previous==0||rate>previous*1.08){
                target=Math.min(cap,target*2);steady=0;
            }else if(rate<previous*0.80){
                target=Math.max(1, target*3/4);steady=0;
            }else if(++steady>=3){
                target=Math.min(cap,target+Math.max(1,target/4));steady=0;
            }
            previous=rate;count=0;duration=bytes=0;
        }
    }
    private void parallel(Plan plan,int cap)throws Exception{
        ArrayDeque<Block> pending=new ArrayDeque<>();
        for(Block b:plan.blocks)if(b.next<b.end)pending.add(b);
        if(pending.isEmpty())return;
        Window window=new Window(Math.min(cap,pending.size()));
        // Allocate threads for the current window, not for the selected maximum.
        ThreadPoolExecutor pool=new ThreadPoolExecutor(window.target,window.cap,5,TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>());
        pool.allowCoreThreadTimeOut(true);
        CompletionService<Attempt> finished=new ExecutorCompletionService<>(pool);
        long checkpoint=System.nanoTime();
        long retryAt=0;
        // Reserve whole ranges before opening sockets. Cancelling reads alone would
        // still allow many TCP buffers to fill beyond the user's payload budget.
        long scheduled=used.get();
        try{
            while(activeParts>0||!pending.isEmpty()){
                check();
                // A network outage can affect every worker at once. Share one
                // backoff period instead of sleeping separately for 128 failures.
                if(retryAt==0||System.nanoTime()-retryAt>=0){
                    retryAt=0;
                    if(window.target!=pool.getCorePoolSize())pool.setCorePoolSize(window.target);
                    while(activeParts<window.target&&!pending.isEmpty()){
                        long ceiling=budget;
                        if(ceiling>0&&scheduled>=ceiling){
                            if(activeParts==0)throw new BudgetExceeded();
                            break;
                        }
                        Block block=pending.remove();
                        long remaining=ceiling>0?ceiling-scheduled:Long.MAX_VALUE;
                        Attempt a=new Attempt(block,Math.min(remaining,block.end-block.next));
                        scheduled+=a.requested;
                        finished.submit(()->a.run(plan));
                        activeParts++;
                    }
                    phase="智能分段下载";
                }
                Future<Attempt> ready=finished.poll(100,TimeUnit.MILLISECONDS);
                if(ready!=null){
                    Attempt a=ready.get();
                    activeParts--;
                    scheduled-=a.requested-a.bytes;
                    check();
                    if(a.error==null){
                        if(a.block.next<a.block.end)pending.addFirst(a.block);
                        if(retryAt==0)window.sample(a);
                    }
                    else{
                        Block b=a.block;
                        if(a.error instanceof InvalidRange||a.error instanceof Fatal||a.error instanceof BudgetExceeded||++b.failures>RETRIES)
                            throw a.error;
                        if(b.next<b.end){
                            window.failed();retries++;pending.addFirst(b);
                            phase="等待重试分块 · 第 "+b.failures+" 次";
                            long when=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(delay(a.error,b.failures));
                            if(retryAt==0||when-retryAt>0)retryAt=when;
                        }
                    }
                }
                if(System.nanoTime()-checkpoint>TimeUnit.SECONDS.toNanos(1)){
                    plan.save();checkpoint=System.nanoTime();
                }
            }
        }finally{
            pool.shutdownNow();
            disconnect();
            boolean interrupted=Thread.interrupted();
            while(!pool.isTerminated()){
                try{pool.awaitTermination(250,TimeUnit.MILLISECONDS);}
                catch(InterruptedException ex){interrupted=true;}
            }
            activeParts=0;
            try{plan.save();}finally{if(interrupted)Thread.currentThread().interrupt();}
        }
        if(done.get()!=total||plan.file.length()!=total)throw new EOFException("分段长度异常");
    }

    // Reuse an HTTP 200 probe as the single stream when the server ignores Range.
    private void single(HttpURLConnection c,File file)throws IOException{
        int code=c.getResponseCode();
        if(code!=200)throw status(c,code);
        if(c.getContentEncoding()!=null&&!"identity".equalsIgnoreCase(c.getContentEncoding()))
            throw new Fatal("服务器返回压缩内容，无法安全保存原文件");
        check();
        reset(file,new File(file.getPath()+".resume"));
        total=c.getContentLengthLong();restoredBytes=0;done.set(0);
        space(file,total,0);
        activeParts=1;phase="单连接下载";
        try{
            long end=total<0?Long.MAX_VALUE:total;
            copy(c,file,new Block(0,end),end);
            total=done.get();
        }finally{activeParts=0;}
    }
    DownloadName download(String url,File file,int count)throws Exception{
        if(count<1||count>MAX_PARTS)throw new IllegalArgumentException("连接上限应在 1 到 128 之间");
        activeParts=retries=0;total=restoredBytes=0;done.set(0);
        boolean probe=true;
        int failures=0;
        while(true){
            check();
            phase=probe?"检测分段支持":"单连接下载";
            HttpURLConnection c=null;
            String tag=null;
            URL resolved;
            DownloadName name;
            try{
                c=connect(url,probe?0:-1,0,null);
                int code=c.getResponseCode();
                if(!probe||code==200){
                    name=DownloadName.from(c);
                    single(c,file);
                    return name;
                }
                if(code==416||code==400||code==405){probe=false;continue;}
                if(code!=206)throw status(c,code);
                total=range(c,0,0);
                try(InputStream body=c.getInputStream()){
                    if(body.read()<0||body.read()!=-1)throw new InvalidRange();
                }
                tag=validator(c);
                name=DownloadName.from(c);
                resolved=c.getURL();
            }catch(InvalidRange ex){
                if(!probe)throw new IOException("响应长度异常");
                probe=false;continue;
            }catch(IOException ex){
                check();
                if(ex instanceof Fatal||ex instanceof BudgetExceeded||++failures>RETRIES)throw ex;
                retries++;phase="等待网络恢复";
                if(c!=null){close(c);c=null;}
                sleep(delay(ex,failures));continue;
            }finally{if(c!=null)close(c);}
            Plan plan=new Plan(url,file,tag,resolved);
            plan.prepare();
            try{parallel(plan,count);return name.withBlock(plan.firstBlock);}
            catch(InvalidRange e){check();probe=false;}
        }
    }
}
