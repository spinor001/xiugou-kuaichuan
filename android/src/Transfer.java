package io.github.spinor001.xiugou;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.*;

final class Transfer {
    volatile boolean cancelled;
    volatile String phase="排队中";
    volatile long total;
    final AtomicLong done=new AtomicLong();
    private final Set<HttpURLConnection> sockets=ConcurrentHashMap.newKeySet();
    private static final Pattern RANGE=Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)",Pattern.CASE_INSENSITIVE);
    void check() throws IOException {
        if(cancelled||Thread.currentThread().isInterrupted())throw new InterruptedIOException("已取消");
    }
    void cancel(){
        cancelled=true;
        new Thread(()->{for(HttpURLConnection c:sockets)c.disconnect();}).start();
    }
    private HttpURLConnection connect(String url,long start,long end,String validator)throws IOException{
        check();
        HttpURLConnection c=(HttpURLConnection)new URL(url).openConnection();
        c.setConnectTimeout(12000);c.setReadTimeout(25000);
        c.setRequestProperty("Accept-Encoding","identity");
        if(start>=0)c.setRequestProperty("Range","bytes="+start+"-"+end);
        if(validator!=null)c.setRequestProperty("If-Range",validator);
        sockets.add(c);
        return c;
    }
    private void close(HttpURLConnection c){sockets.remove(c);c.disconnect();}
    private long range(HttpURLConnection c,long a,long b)throws IOException{
        if(c.getResponseCode()!=206)return -1;
        Matcher m=RANGE.matcher(String.valueOf(c.getHeaderField("Content-Range")));
        if(!m.matches()||Long.parseLong(m.group(1))!=a||Long.parseLong(m.group(2))!=b)return -1;
        return Long.parseLong(m.group(3));
    }
    private void copy(HttpURLConnection c,File file,long pos,long length)throws IOException{
        try(InputStream in=c.getInputStream();RandomAccessFile out=new RandomAccessFile(file,"rw")){
            out.seek(pos);
            byte[] buf=new byte[65536];
            long n=0;
            while(true){
                check();
                int read=in.read(buf);
                if(read<0)break;
                if(length>=0&&n+read>length)throw new IOException("分段长度异常");
                out.write(buf,0,read);n+=read;done.addAndGet(read);
            }
            if(length>=0&&n!=length)throw new EOFException("传输中断");
        }
    }
    private void part(String url,File file,long a,long b,String validator)throws IOException{
        HttpURLConnection c=connect(url,a,b,validator);
        try{
            if(range(c,a,b)!=total)throw new IOException("服务器不支持分段");
            copy(c,file,a,b-a+1);
        }finally{close(c);}
    }
    private void parallel(String url,File file,int count,String validator)throws Exception{
        phase=count+" 路分段下载";
        ExecutorService pool=Executors.newFixedThreadPool(count);
        List<Future<Void>> tasks=new ArrayList<>();
        try{
            long chunk=total/count;
            for(int i=0;i<count;i++){
                long a=i*chunk,b=i==count-1?total-1:a+chunk-1;
                tasks.add(pool.submit(()->{part(url,file,a,b,validator);return null;}));
            }
            for(Future<Void> task:tasks)task.get();
        }finally{
            pool.shutdownNow();
            for(HttpURLConnection c:sockets)c.disconnect();
            while(!pool.awaitTermination(1,TimeUnit.SECONDS)){ /* never reuse a file with active writers */ }
        }
    }
    void download(String url,File file,int count)throws Exception{
        count=Math.max(1,Math.min(count,128));
        phase="检测分段支持";
        String validator=null;
        if(count>1){
            HttpURLConnection probe=connect(url,0,0,null);
            try{
                total=range(probe,0,0);
                validator=probe.getHeaderField("ETag");
                if(validator==null||validator.startsWith("W/"))validator=probe.getHeaderField("Last-Modified");
            }catch(IOException ex){total=0;}finally{close(probe);}
            int n=(int)Math.min(count,total/(512*1024));
            // Avoid creating more workers than the payload can feed (512 KiB minimum per range).
            if(n>1){
                try{parallel(url,file,n,validator);return;}
                catch(ExecutionException ignored){check();}
            }
        }
        check();
        try(RandomAccessFile out=new RandomAccessFile(file,"rw")){out.setLength(0);}
        done.set(0);phase="单连接下载";
        HttpURLConnection c=connect(url,-1,-1,null);
        try{
            if(c.getResponseCode()!=200)throw new IOException("HTTP "+c.getResponseCode());
            total=c.getContentLengthLong();
            copy(c,file,0,total);
            total=done.get();
        }finally{close(c);}
    }
}
