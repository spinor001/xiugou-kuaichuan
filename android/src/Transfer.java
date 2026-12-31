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
    volatile boolean cancelled;
    volatile String phase="排队中";
    volatile int activeParts, retries;
    volatile long total, restoredBytes;
    final AtomicLong done=new AtomicLong();
    private final Set<HttpURLConnection> sockets=ConcurrentHashMap.newKeySet();

    void check() throws IOException {
        if(cancelled||Thread.currentThread().isInterrupted())throw new InterruptedIOException("已取消");
    }
    void cancel(){
        cancelled=true;
        new Thread(this::disconnect).start();
    }
    private void disconnect(){for(HttpURLConnection c:sockets)c.disconnect();}
    private HttpURLConnection connect(String url,long start,long end,String validator)throws IOException{
        check();
        HttpURLConnection c=(HttpURLConnection)new URL(url).openConnection();
        c.setConnectTimeout(12000);c.setReadTimeout(20000);
        c.setUseCaches(false);
        c.setRequestProperty("Accept-Encoding","identity");
        if(start>=0)c.setRequestProperty("Range","bytes="+start+"-"+end);
        if(validator!=null)c.setRequestProperty("If-Range",validator);
        sockets.add(c);
        return c;
    }
    private void close(HttpURLConnection c){sockets.remove(c);c.disconnect();}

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
    private static void space(File file,long size,long reusable)throws Fatal{
        // MediaStore publishes a second copy before the private staging file can be deleted.
        if(size<=0)return;
        long free=file.getAbsoluteFile().getParentFile().getUsableSpace();
        if(free<size||free-size<size-reusable)throw new Fatal("空间不足，请为下载文件和保存副本预留空间");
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

    private final class Plan {
        final File file,meta;
        final String url,tag;
        final Block[] blocks;
        final byte[] identity;
        Plan(String url,File file,String tag)throws Exception{
            this.url=url;this.file=file;this.tag=tag;
            meta=new File(file.getPath()+".resume");
            long step=Math.max(MIN_BLOCK,(total+MAX_BLOCKS-1)/MAX_BLOCKS);
            blocks=new Block[(int)((total+step-1)/step)];
            for(int i=0;i<blocks.length;i++)blocks[i]=new Block(i*step,Math.min(total,(i+1)*step));
            identity=MessageDigest.getInstance("SHA-256").digest(
                ("v1\n"+url+"\n"+tag+"\n"+total+"\n"+step).getBytes(StandardCharsets.UTF_8));
        }
        void prepare()throws IOException{
            boolean restored=false;
            long reusable=0;
            if(tag!=null&&file.isFile()&&file.length()<=total&&meta.isFile()&&meta.length()==identity.length+12L*blocks.length){
                phase="校验已有分块";
                try(DataInputStream in=new DataInputStream(new BufferedInputStream(new FileInputStream(meta)));
                    RandomAccessFile data=new RandomAccessFile(file,"r")){
                    byte[] key=new byte[identity.length];in.readFully(key);
                    if(Arrays.equals(identity,key)){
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
                for(Block b:blocks)b.save(out);
                out.flush();
                try(RandomAccessFile data=new RandomAccessFile(file,"rw")){data.getFD().sync();}
                stream.getFD().sync();
            }
            Files.move(tmp.toPath(),meta.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }
        void read(Block b)throws IOException{
            HttpURLConnection c=connect(url,b.next,b.end-1,tag);
            try{
                int code=c.getResponseCode();
                if(code==200||code==416)throw new InvalidRange();
                if(code!=206)throw status(c,code);
                String actual=tag==null?null:c.getHeaderField(tag.startsWith("\"")?"ETag":"Last-Modified");
                if(range(c,b.next,b.end-1)!=total||(actual!=null&&!tag.equals(actual)))throw new InvalidRange();
                copy(c,file,b);
            }finally{close(c);}
        }
    }
    private static void reset(File file,File meta)throws IOException{
        Files.deleteIfExists(meta.toPath());
        try(RandomAccessFile out=new RandomAccessFile(file,"rw")){out.setLength(0);}
    }
    private void copy(HttpURLConnection c,File file,Block b)throws IOException{
        try(InputStream in=c.getInputStream();RandomAccessFile out=new RandomAccessFile(file,"rw")){
            out.seek(b.next);
            byte[] buf=new byte[32768];
            while(true){
                check();
                int n=in.read(buf);
                if(n<0)break;
                // Do not persist the final cursor until the actual length is confirmed.
                if(n>b.end-b.next||(n==b.end-b.next&&in.read()!=-1))throw new InvalidRange();
                if(b.end==Long.MAX_VALUE&&(b.next%(4*1024*1024)<n))space(file,b.next+n,b.next);
                out.write(buf,0,n);b.append(buf,n);done.addAndGet(n);
                if(b.next==b.end)break;
            }
            if(b.end!=Long.MAX_VALUE&&b.next!=b.end)throw new EOFException("传输中断");
        }
    }

    private static final class Attempt {
        final Block block;
        IOException error;
        long elapsed,bytes;
        Attempt(Block b){block=b;}
        Attempt run(Plan plan){
            long started=System.nanoTime();
            long before=block.next;
            try{plan.read(block);}catch(IOException e){error=e;}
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
        try{
            while(activeParts>0||!pending.isEmpty()){
                check();
                // A network outage can affect every worker at once. Share one
                // backoff period instead of sleeping separately for 128 failures.
                if(retryAt==0||System.nanoTime()-retryAt>=0){
                    retryAt=0;
                    if(window.target!=pool.getCorePoolSize())pool.setCorePoolSize(window.target);
                    while(activeParts<window.target&&!pending.isEmpty()){
                        Attempt a=new Attempt(pending.remove());
                        finished.submit(()->a.run(plan));
                        activeParts++;
                    }
                    phase="智能分段下载";
                }
                Future<Attempt> ready=finished.poll(100,TimeUnit.MILLISECONDS);
                if(ready!=null){
                    Attempt a=ready.get();
                    activeParts--;
                    check();
                    if(a.error==null){if(retryAt==0)window.sample(a);}
                    else{
                        Block b=a.block;
                        if(a.error instanceof InvalidRange||a.error instanceof Fatal||++b.failures>RETRIES)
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
            copy(c,file,new Block(0,total<0?Long.MAX_VALUE:total));
            total=done.get();
        }finally{activeParts=0;}
    }
    void download(String url,File file,int count)throws Exception{
        if(count<1||count>MAX_PARTS)throw new IllegalArgumentException("连接上限应在 1 到 128 之间");
        activeParts=retries=0;total=restoredBytes=0;done.set(0);
        boolean probe=true;
        int failures=0;
        while(true){
            check();
            phase=probe?"检测分段支持":"单连接下载";
            HttpURLConnection c=null;
            String tag=null;
            try{
                c=connect(url,probe?0:-1,0,null);
                int code=c.getResponseCode();
                if(!probe||code==200){single(c,file);return;}
                if(code==416||code==400||code==405){probe=false;continue;}
                if(code!=206)throw status(c,code);
                total=range(c,0,0);
                try(InputStream body=c.getInputStream()){
                    if(body.read()<0||body.read()!=-1)throw new InvalidRange();
                }
                tag=validator(c);
            }catch(InvalidRange ex){
                if(!probe)throw new IOException("响应长度异常");
                probe=false;continue;
            }catch(IOException ex){
                check();
                if(ex instanceof Fatal||++failures>RETRIES)throw ex;
                retries++;phase="等待网络恢复";
                if(c!=null){close(c);c=null;}
                sleep(delay(ex,failures));continue;
            }finally{if(c!=null)close(c);}
            Plan plan=new Plan(url,file,tag);
            plan.prepare();
            try{parallel(plan,count);return;}
            catch(InvalidRange e){check();probe=false;}
        }
    }
}
