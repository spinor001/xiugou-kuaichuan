package io.github.spinor001.xiugou;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import org.libtorrent4j.*;

/**
 * One scheduler per live torrent. Each player owns a private loopback listener.
 * Swarm quiesces all handle access before libtorrent is stopped, then pins the
 * verified files until their players leave, even after private file cleanup.
 */
final class BtStream {
    private static final Map<String,BtStream> streams=new ConcurrentHashMap<>();
    private static final SecureRandom random=new SecureRandom();

    static final class Entry {
        final int index;
        final String name;
        final long size;
        private final long offset;
        private final File file;
        private final String ext,type;
        private volatile int percent=-1;

        Entry(int index,String name,long size,long offset,File file){
            this.index=index;this.name=name;this.size=size;this.offset=offset;this.file=file;
            ext=name.substring(name.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
            type=mediaType(name);
        }
        static String mediaType(String name){
            if(name==null||name.lastIndexOf('.')<=name.lastIndexOf('/')+1)return null;
            String ext=name.substring(name.lastIndexOf('.')+1).toLowerCase(Locale.ROOT);
            switch(ext){
                case "mp4":case "m4v":return "video/mp4";
                case "mov":return "video/quicktime";
                case "mkv":return "video/x-matroska";
                case "webm":return "video/webm";
                case "avi":return "video/x-msvideo";
                case "ts":case "mts":case "m2ts":return "video/mp2t";
                case "3gp":return "video/3gpp";
                case "vob":case "mpg":case "mpeg":return "video/mpeg";
                case "flv":return "video/x-flv";
                case "mp3":return "audio/mpeg";
                case "aac":return "audio/aac";
                case "m4a":case "m4b":return "audio/mp4";
                case "flac":return "audio/flac";
                case "ogg":case "oga":case "opus":return "audio/ogg";
                case "wav":return "audio/wav";
                case "amr":return "audio/amr";
                case "mka":return "audio/x-matroska";
                case "mxf":return "application/mxf";
                case "wmv":return "video/x-ms-wmv";
                case "asf":return "video/x-ms-asf";
                case "ogv":return "video/ogg";
                case "rm":case "rmvb":return "application/vnd.rn-realmedia";
                case "wma":return "audio/x-ms-wma";
                case "ac3":return "audio/ac3";
                case "dts":return "audio/vnd.dts";
                case "aiff":return "audio/aiff";
                case "ape":return "audio/x-ape";
                case "weba":return "audio/webm";
                default:return null;
            }
        }
    }

    static List<Entry> list(String id){
        BtStream s=streams.get(id);
        return s==null||s.detached?Collections.emptyList():s.entries;
    }
    static Lease open(String id,int index)throws IOException{
        BtStream s=streams.get(id);
        if(s!=null)return s.acquire(index);
        throw new IOException("BT 任务已停止，请打开已保存的文件");
    }
    static void stop(String id){
        BtStream s=streams.get(id);
        if(s!=null)s.abort();
    }

    static String describe(String id,int index){
        BtStream s=streams.get(id);
        Entry e=s==null?null:s.files.get(index);
        if(e==null||s.detached)return "任务已结束";
        String prefix=index==s.playing?"播放优先 · ":index==s.preferred?"优先下载 · ":"";
        BtProgress map=s.progress;
        if(map==null||e.percent<0)return prefix+"等待分片信息";
        return prefix+(e.percent==100?"已校验完成":"已校验 "+e.percent+"%"+
                (map.online==0?" · 暂无连接":" · 已连接 "+map.online));
    }
    static void priority(String id,int index){
        BtStream s=streams.get(id);
        if(s==null||s.detached||index!=-1&&!s.files.containsKey(index))return;
        Transfer job=s.transfer;
        if(job!=null)job.priority=index;
        s.preferred=index;
    }

    interface Pieces {
        boolean have(int piece);
        void boost(int piece,int deadlineMs);
        void reset(int piece);
    }

    static BtStream attach(String id,TorrentHandle handle,TorrentInfo info,File dir,List<Swarm.Choice> files){
        FileStorage storage=info.files();
        List<Entry> entries=new ArrayList<>();
        for(Swarm.Choice c:files)
            entries.add(new Entry(c.index,c.path,c.size,storage.fileOffset(c.index),new File(dir,c.path)));
        return new BtStream(id,info.pieceLength(),entries,new Pieces(){
            final Map<Integer,Priority> before=new HashMap<>();
            public boolean have(int p){return handle.havePiece(p);}
            public void boost(int p,int deadline){
                if(!before.containsKey(p)){
                    before.put(p,handle.piecePriority(p));
                    handle.piecePriority(p,Priority.TOP_PRIORITY);
                }
                handle.setPieceDeadline(p,deadline);
            }
            public void reset(int p){
                Priority old=before.remove(p);
                if(old==null)return;
                handle.resetPieceDeadline(p);
                handle.piecePriority(p,old);
            }
        });
    }

    private final String id;
    private final List<Entry> entries;
    private final Map<Integer,Entry> files=new HashMap<>();
    private volatile Transfer transfer;
    private volatile int preferred=-1,playing=-1;
    private volatile BtProgress progress;
    private int snapshotCount=-1;
    private long snapshotAt;
    private final int pieceLength;
    private final Set<Lease> leases=new HashSet<>();
    private Map<Integer,Integer> window=Collections.emptyMap();
    private Pieces pieces;
    private volatile boolean detached;
    private volatile boolean complete;

    BtStream(String id,int pieceLength,List<Entry> files,Pieces pieces){
        this.id=id;this.pieceLength=pieceLength;this.pieces=pieces;
        List<Entry> playable=new ArrayList<>();
        for(Entry e:files){
            if(e.size<=0||e.offset<0||e.size>Long.MAX_VALUE-e.offset||
                    pieceLength<=0||(e.offset+e.size-1)/pieceLength>=Integer.MAX_VALUE)continue;
            this.files.put(e.index,e);
            if(e.type!=null)playable.add(e);
        }
        entries=Collections.unmodifiableList(playable);
        if(!this.files.isEmpty()){
            BtStream old=streams.put(id,this);
            if(old!=null)old.abort();
        }
    }

    /** Called by the torrent worker, never from the UI or the HTTP readers. */
    void refresh(Transfer job,TorrentHandle handle,TorrentStatus status){
        if(detached)return;
        transfer=job;
        preferred=job.priority;
        long now=System.nanoTime();
        if(progress==null||now-snapshotAt>=TimeUnit.SECONDS.toNanos(1)){
            snapshotAt=now;
            if(snapshotCount!=status.numPieces()||progress==null||progress.online!=status.numPeers()||
                    progress.seeds!=status.numSeeds()){
                PieceIndexBitfield bits=handle.status(TorrentHandle.QUERY_PIECES).pieces();
                int n=bits.size();
                BitSet verified=new BitSet(n);
                if(n>0){
                    for(int i=0;i<n;i++)if(bits.getBit(i))verified.set(i);
                    snapshotCount=verified.cardinality();
                    update(new BtProgress(verified,pieceLength,status.numPeers(),status.numSeeds()));
                }
            }
        }
        synchronized(this){schedule();}
    }

    void update(BtProgress next){
        for(Entry e:files.values())e.percent=next.view(e.offset,e.size).percent;
        progress=next;
    }

    private synchronized Lease acquire(int index)throws IOException{
        if(!detached)for(Entry e:entries)if(e.index==index){
            Lease l=new Lease(this,e);
            leases.add(l);
            playing=index;
            try{
                schedule();
                l.listener.start();
                return l;
            }catch(RuntimeException ex){
                l.close();
                throw new IOException("无法启动 BT 播放",ex);
            }
        }
        throw new IOException("文件当前不可播放");
    }

    /** Stop native access under the same lock as havePiece and deadline changes. */
    synchronized void quiesce(){
        detached=true;
        transfer=null;
        pieces=null;
        window=Collections.emptyMap();
        notifyAll();
    }

    synchronized void completed(){
        quiesce();
        for(Lease l:new ArrayList<>(leases)){
            try{l.pin();}
            catch(IOException e){l.close();}
        }
        complete=true;
        if(leases.isEmpty())streams.remove(id,this);
        notifyAll();
    }

    synchronized void abort(){
        quiesce();
        streams.remove(id,this);
        for(Lease l:new ArrayList<>(leases))l.close();
    }

    private int piece(Entry e,long pos){return (int)((e.offset+pos)/pieceLength);}
    private static void demand(Map<Integer,Integer> next,int p,int deadline){
        next.merge(p,deadline,Math::min);
    }

    // Union across players. The newest read gets lookahead. Older concurrent
    // reads keep just their own piece, so a seek drops the old speculative window.
    private void schedule(){
        if(detached)return;
        Map<Integer,Integer> next=new LinkedHashMap<>();
        for(Lease l:leases){
            int first=piece(l.entry,0),last=piece(l.entry,l.entry.size-1);
            demand(next,first,100);
            demand(next,last,200);
            for(Cursor c:l.readers)demand(next,c.piece,500);
            int start=l.lastPiece;
            // Keep the default 24 deadlines even on very small pieces. Allow
            // a larger user-selected window without flooding the native queue.
            int slots=Math.min(64,l.lookaheadMiB*6);
            int lookahead=Math.max(1,Math.min(slots,l.lookaheadMiB*1024*1024/pieceLength));
            for(int i=0;i<lookahead&&i<=last-start;i++)demand(next,start+i,i*120);
        }
        // A user-pinned episode gets a rolling window even before it is opened.
        // The active player keeps tighter deadlines than this background window.
        Entry pin=files.get(preferred);
        if(pin!=null){
            BtProgress snapshot=progress;
            int p=piece(pin,0),last=piece(pin,pin.size-1);
            for(int i=0;i<16&&p<=last;i++,p++){
                if(snapshot!=null)p=snapshot.nextMissing(p);
                if(p>last)break;
                demand(next,p,3000+i*200);
            }
        }
        for(int p:window.keySet())if(!next.containsKey(p))pieces.reset(p);
        for(Map.Entry<Integer,Integer> e:next.entrySet()){
            int p=e.getKey();
            Integer old=window.get(p);
            int deadline=e.getValue();
            // Preserve absolute deadlines already issued for the next pieces. Reissuing
            // relative deadlines on every read would keep pushing them into the future.
            if((old==null||deadline==0&&old!=0||old>deadline+500)&&!pieces.have(p))
                pieces.boost(p,deadline);
        }
        window=next;
    }

    private static final class Cursor {
        int piece=-1;
        volatile boolean superseded;
    }

    private FileChannel await(Lease l,Cursor cursor,int p,InputStream client)throws IOException{
        long start=System.nanoTime();
        while(true){
            synchronized(this){
                if(l.closed)throw new EOFException("播放已关闭");
                if(cursor.piece!=p){
                    cursor.piece=p;
                    if(l.readers.add(cursor)||l.foreground==null){
                        if(l.foreground!=null)l.foreground.superseded=true;
                        l.foreground=cursor;
                        cursor.superseded=false;
                    }
                    if(cursor==l.foreground)l.lastPiece=p;
                    schedule();
                }
                if(complete||(!detached&&pieces.have(p)))return l.pin();
                if(System.nanoTime()-start>TimeUnit.SECONDS.toNanos(45))
                    throw new SocketTimeoutException("等待已校验的 BT 分片超时");
                try{wait(100);}
                catch(InterruptedException e){
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException();
                }
            }
            // An abandoned seek may never reach the next socket write. Detect a closed
            // old client without blocking the scheduler or dropping concurrent reads.
            if(cursor.superseded){
                try{if(client.read()<0)throw new EOFException();}
                catch(SocketTimeoutException stillReading){/* no more request bytes expected */}
            }
        }
    }
    private synchronized void release(Lease l,Cursor cursor){
        if(l.foreground==cursor)l.foreground=null;
        if(l.readers.remove(cursor))schedule();
    }
    private synchronized void release(Lease l){
        leases.remove(l);
        if(l.entry.index==playing)playing=leases.isEmpty()?-1:leases.iterator().next().entry.index;
        schedule();
        if(detached&&leases.isEmpty())streams.remove(id,this);
        notifyAll();
    }

    private static Thread daemon(Runnable r,String name){
        Thread t=new Thread(r,name);t.setDaemon(true);return t;
    }
    private static void quietly(Closeable c){
        if(c!=null)try{c.close();}catch(IOException ignored){}
    }

    static final class Lease implements Closeable {
        final String url;
        final Entry entry;
        private final BtStream source;
        private final ServerSocket server;
        private final Thread listener;
        private final String path;
        private final Set<Socket> clients=ConcurrentHashMap.newKeySet();
        private final Set<Cursor> readers=new LinkedHashSet<>();
        private final ThreadPoolExecutor workers=new ThreadPoolExecutor(0,6,15,TimeUnit.SECONDS,
                new SynchronousQueue<>(),r->daemon(r,"bt-range"));
        private volatile boolean closed;
        private FileChannel channel;
        private int lastPiece;
        private Cursor foreground;
        private volatile int lookaheadMiB=4;
        private BtProgress lastSnapshot;
        private BtProgress.FileView view;

        private Lease(BtStream source,Entry entry)throws IOException{
            this.source=source;this.entry=entry;
            lastPiece=source.piece(entry,0);
            byte[] secret=new byte[24];
            random.nextBytes(secret);
            path="/"+Base64.getUrlEncoder().withoutPadding().encodeToString(secret)+"/media."+entry.ext;
            server=new ServerSocket(0,8,InetAddress.getByAddress(new byte[]{127,0,0,1}));
            url="http://127.0.0.1:"+server.getLocalPort()+path;
            listener=daemon(this::accept,"bt-local");
        }

        boolean isClosed(){return closed;}
        void lookahead(int mib){lookaheadMiB=Math.min(16,Math.max(1,mib));}
        BtProgress.FileView view(){
            BtProgress now=source.progress;
            if(source.complete)return new BtProgress.FileView(entry.size,entry.size,new float[]{0,1});
            if(now!=null&&now!=lastSnapshot){
                lastSnapshot=now;
                view=now.view(entry.offset,entry.size);
            }
            return view;
        }
        long contiguous(long elapsed,long duration){
            if(duration<=0||elapsed<0||elapsed>=duration)return 0;
            long at=(long)(entry.size*(double)elapsed/duration);
            if(source.complete)return entry.size-at;
            BtProgress now=source.progress;
            return now==null?0:now.contiguous(entry.offset,entry.size,at);
        }
        int online(){BtProgress now=source.progress;return now==null?0:now.online;}
        public void close(){
            synchronized(source){
                if(closed)return;
                closed=true;
                quietly(server);
                for(Socket s:clients)quietly(s);
                workers.shutdownNow();
                quietly(channel);
                source.release(this);
            }
            // Some kernels release the listen queue only after the blocked accept returns.
            if(Thread.currentThread()!=listener){
                try{listener.join(250);}
                catch(InterruptedException e){Thread.currentThread().interrupt();}
            }
        }
        private FileChannel pin()throws IOException{
            if(channel==null)channel=FileChannel.open(entry.file.toPath());
            return channel;
        }
        private void accept(){
            try{
                while(!closed){
                    Socket s=server.accept();
                    clients.add(s);
                    if(closed){clients.remove(s);quietly(s);break;}
                    try{
                        workers.execute(()->{
                            try(Socket socket=s){serve(socket);}
                            catch(IOException ignored){/* players close old ranges on seek */}
                            finally{clients.remove(s);}
                        });
                    }catch(RejectedExecutionException full){
                        clients.remove(s);quietly(s);
                    }
                }
            }catch(IOException stopped){/* lease closed */}
            finally{if(!closed)close();}
        }

        private void serve(Socket s)throws IOException{
            s.setSoTimeout(6000);
            BufferedInputStream in=new BufferedInputStream(s.getInputStream());
            OutputStream out=s.getOutputStream();
            String request=header(in);
            String[] lines=request.split("\r\n");
            String[] first=lines[0].split(" ");
            if(first.length!=3||!first[2].matches("HTTP/1\\.[01]")){error(out,"400 Bad Request");return;}
            if(!first[1].equals(path)){error(out,"404 Not Found");return;}
            boolean head=first[0].equals("HEAD");
            if(!head&&!first[0].equals("GET")){error(out,"405 Method Not Allowed\r\nAllow: GET, HEAD");return;}
            String range=null;
            for(int k=1;k<lines.length;k++){
                String line=lines[k];
                int colon=line.indexOf(':');
                if(colon<=0){error(out,"400 Bad Request");return;}
                String field=line.substring(0,colon).trim(),value=line.substring(colon+1).trim();
                if(field.equalsIgnoreCase("Range")){
                    if(range!=null){error(out,"400 Bad Request");return;}
                    range=value;
                }
            }
            long size=entry.size;
            long[] limits=parseRange(range,size);
            if(limits==null){error(out,"416 Range Not Satisfiable\r\nContent-Range: bytes */"+size);return;}
            long start=limits[0],end=limits[1];
            String status=range==null?"200 OK":"206 Partial Content\r\nContent-Range: bytes "+start+"-"+end+"/"+size;
            send(out,status+"\r\nContent-Type: "+entry.type+"\r\nAccept-Ranges: bytes",end-start+1);
            if(head)return;
            s.setSoTimeout(5);
            Cursor cursor=new Cursor();
            try{
                byte[] data=new byte[65536];
                long pos=start;
                while(pos<=end&&!closed){
                    int p=source.piece(entry,pos);
                    FileChannel file=source.await(this,cursor,p,in);
                    long remaining=source.pieceLength-(entry.offset+pos)%source.pieceLength;
                    long count=Math.min(remaining,end-pos+1);
                    while(count>0){
                        int n=file.read(ByteBuffer.wrap(data,0,(int)Math.min(data.length,count)),pos);
                        if(n<=0)throw new EOFException();
                        out.write(data,0,n);
                        pos+=n;count-=n;
                    }
                }
            }finally{source.release(this,cursor);}
        }
    }

    private static String header(InputStream in)throws IOException{
        byte[] data=new byte[16384];
        for(int i=0;i<data.length;i++){
            int c=in.read();
            if(c<0)throw new EOFException();
            data[i]=(byte)c;
            if(i>=3&&c=='\n'&&data[i-1]=='\r'&&data[i-2]=='\n'&&data[i-3]=='\r')
                return new String(data,0,i-3,StandardCharsets.US_ASCII);
        }
        throw new IOException("HTTP 请求头过长");
    }
    private static void error(OutputStream out,String status)throws IOException{send(out,status,0);}
    private static void send(OutputStream out,String status,long length)throws IOException{
        String header="HTTP/1.1 "+status+"\r\nContent-Length: "+length+
                "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
    }

    private static long[] parseRange(String value,long size){
        if(value==null)return new long[]{0,size-1};
        if(!value.regionMatches(true,0,"bytes=",0,6))return null;
        String range=value.substring(6);
        if(!range.matches("[0-9]*-[0-9]*"))return null;
        int dash=range.indexOf('-');
        try{
            if(dash==0){
                long suffix=Long.parseLong(range.substring(1));
                return suffix==0?null:new long[]{Math.max(0,size-suffix),size-1};
            }
            long start=Long.parseLong(range.substring(0,dash));
            long end=dash==range.length()-1?size-1:Math.min(size-1,Long.parseLong(range.substring(dash+1)));
            return start>end?null:new long[]{start,end};
        }catch(NumberFormatException tooLarge){return null;}
    }
}
