package io.github.spinor001.xiugou;

import java.io.*;
import java.net.*;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.libtorrent4j.*;
import org.libtorrent4j.swig.settings_pack;
import org.libtorrent4j.swig.torrent_flags_t;

/** Pure JVM loopback checks. Add --native with Linux libtorrent4j in java.library.path
 * for a real transfer between two isolated loopback sessions using a generated torrent. */
public final class BtStreamTest {
    private static final int P=16384,PREFIX=5337,SIZE=160*P+333;
    private static int checks;
    private static void check(boolean ok,String message){
        if(!ok)throw new AssertionError(message);
        checks++;
    }
    private static void eventually(BooleanSupplier condition,String message)throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(12);
        while(!condition.getAsBoolean()&&System.nanoTime()<end)Thread.sleep(25);
        check(condition.getAsBoolean(),message);
    }
    private static final class Reply implements Closeable {
        final Socket socket;
        final int status;
        final DataInputStream body;
        final Map<String,String> headers=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Reply(String url,String method,String range)throws IOException{
            URL target=new URL(url);
            socket=new Socket("127.0.0.1",target.getPort());
            socket.setSoTimeout(12000);
            String request=method+" "+target.getPath()+" HTTP/1.1\r\nHost: "+target.getAuthority()+
                    (range==null?"":"\r\nRange: "+range)+"\r\n\r\n";
            socket.getOutputStream().write(request.getBytes("US-ASCII"));
            body=new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            status=Integer.parseInt(line().split(" ")[1]);
            String header;
            while(!(header=line()).isEmpty()){
                int colon=header.indexOf(':');
                headers.put(header.substring(0,colon),header.substring(colon+1).trim());
            }
        }
        private String line()throws IOException{
            StringBuilder line=new StringBuilder();
            while(true){
                int c=body.read();
                if(c<0)throw new EOFException();
                if(c=='\n')return line.toString();
                if(c!='\r')line.append((char)c);
            }
        }
        void blocked()throws IOException{
            socket.setSoTimeout(160);
            try{body.read();throw new AssertionError("unverified bytes or premature EOF");}
            catch(SocketTimeoutException ok){checks++;}
            finally{socket.setSoTimeout(12000);}
        }
        void expect(byte[] data,int from,int length)throws IOException{
            byte[] actual=new byte[length];
            body.readFully(actual);
            check(Arrays.equals(Arrays.copyOfRange(data,from,from+length),actual),"wrong bytes at "+from);
        }
        public void close()throws IOException{socket.close();}
    }
    private static void range(String url,String range,byte[] expected,int from,int length)throws IOException{
        try(Reply r=new Reply(url,"GET",range)){
            check(r.status==(range==null?200:206),"GET "+range);
            check("bytes".equals(r.headers.get("Accept-Ranges")),"no ranges");
            check(Integer.toString(length).equals(r.headers.get("Content-Length")),"wrong length");
            if(range!=null)check(("bytes "+from+"-"+(from+length-1)+"/"+expected.length).equals(
                    r.headers.get("Content-Range")),"wrong Content-Range");
            r.expect(expected,from,length);
            check(r.body.read()==-1,"extra data");
        }
    }
    private static class Fake implements BtStream.Pieces {
        final Set<Integer> verified=ConcurrentHashMap.newKeySet();
        final Map<Integer,Integer> deadlines=new ConcurrentHashMap<>();
        volatile boolean detached;
        public boolean have(int p){
            if(detached)throw new AssertionError("native use after quiesce");
            return verified.contains(p);
        }
        public void boost(int p,int deadline){
            if(detached)throw new AssertionError("late deadline");
            deadlines.put(p,deadline);
        }
        public void reset(int p){
            if(detached)throw new AssertionError("late reset");
            deadlines.remove(p);
        }
    }

    private static void loopback(File root,byte[] media)throws Exception{
        File file=new File(root,"preview.mp4");
        Files.write(file.toPath(),media); // A preallocated file is not evidence that a piece is safe.
        Fake fake=new Fake();
        BtStream source=new BtStream("task",P,Arrays.asList(
                new BtStream.Entry(0,"skip.txt",PREFIX,0,file),
                new BtStream.Entry(1,"movie/clip.MP4",SIZE,PREFIX,file)),fake);
        check(BtStream.list("task").size()==1,"media filter");
        try{BtStream.open("task",0);throw new AssertionError("unselected file opened");}
        catch(IOException ok){checks++;}
        try(BtStream.Lease player=BtStream.open("task",1)){
            String url=player.url;
            check(url.startsWith("http://127.0.0.1:")&&new URL(url).getPath().split("/")[1].length()>=32,"endpoint");
            check(fake.deadlines.containsKey(0)&&fake.deadlines.containsKey(160),"no header/tail demand");
            try(Reply r=new Reply(url,"HEAD",null)){
                check(r.status==200&&"video/mp4".equals(r.headers.get("Content-Type")),"HEAD");
                check(r.body.read()==-1,"unexpected HEAD body");
            }
            try(Reply r=new Reply(url,"HEAD","bytes=8-12")){
                check(r.status==206&&"5".equals(r.headers.get("Content-Length"))&&r.body.read()==-1,"range HEAD");
            }
            try(Reply r=new Reply(url.replaceFirst("/[a-zA-Z0-9_-]{32}/","/wrong/"),"GET",null)){
                check(r.status==404,"bad token");
            }
            try(Reply r=new Reply(url,"POST",null)){check(r.status==405,"bad method");}
            for(String bad:new String[]{"bytes=4-2","bytes=-0","bytes=-","bytes=0-2,8-9","bytes="+SIZE+"-",
                    "bytes=99999999999999999999999999-","bad=0-2"}){
                try(Reply r=new Reply(url,"GET",bad)){
                    check(r.status==416&&("bytes */"+SIZE).equals(r.headers.get("Content-Range")),"bad range "+bad);
                }
            }

            fake.verified.add(0);
            int boundary=P-PREFIX;
            try(Reply r=new Reply(url,"GET","bytes="+(boundary-4)+"-"+(boundary+3))){
                r.expect(media,boundary-4,4);
                r.blocked();
                fake.verified.add(1);
                r.expect(media,boundary,4);
            }
            int first=47*P-PREFIX+23,second=111*P-PREFIX+456;
            try(Reply old=new Reply(url,"GET","bytes="+first+"-"+(first+512))){
                eventually(()->fake.deadlines.containsKey(48),"first demand");
                try(Reply seek=new Reply(url,"GET","bytes="+second+"-"+(second+1023))){
                    eventually(()->Integer.valueOf(0).equals(fake.deadlines.get(111))&&
                            !fake.deadlines.containsKey(48),"seek did not replace priority window");
                    seek.blocked();
                    fake.verified.add(111);
                    seek.expect(media,second,1024);
                    old.blocked();
                    fake.verified.add(47);
                    old.expect(media,first,513);
                }
            }

            try(BtStream.Lease other=BtStream.open("task",1)){
                check(!new URL(other.url).getPath().equals(new URL(url).getPath()),"reused lease token");
                other.close();
                check(other.isClosed()&&!player.isClosed(),"lease independence");
            }
            // A player may abandon a request before even one byte is available.
            // More seeks than worker slots must not leave old sockets occupying them.
            for(int n=0;n<8;n++){
                int piece=n%2==0?32:78,previous=n%2==0?78:32;
                int pos=piece*P-PREFIX+9;
                try(Reply abandoned=new Reply(url,"GET","bytes="+pos+"-")){
                    check(abandoned.status==206,"abandoned range");
                    eventually(()->Integer.valueOf(0).equals(fake.deadlines.get(piece))&&
                            !fake.deadlines.containsKey(previous),"abandoned piece priority leaked");
                }
            }
            try(Reply r=new Reply(url,"GET","bytes=-12")){
                r.blocked();
                source.quiesce();
                fake.detached=true;
                check(BtStream.list("task").isEmpty(),"stale task");
                r.blocked();
                source.completed();
                Files.delete(file.toPath());
                r.expect(media,SIZE-12,12);
            }
            range(url,"bytes=-13",media,SIZE-13,13);
            range(url,"bytes=11-",media,11,SIZE-11);
            range(url,"bytes="+(SIZE-37)+"-"+(SIZE+999),media,SIZE-37,37);
            range(url,null,media,0,SIZE);
            player.close();
            try(Socket ignored=new Socket("127.0.0.1",new URL(url).getPort())){
                throw new AssertionError("server still listening");
            }catch(ConnectException ok){checks++;}
        }finally{source.abort();}

        Fake shared=new Fake();
        new BtStream("shared",P,Collections.singletonList(new BtStream.Entry(1,"shared.mp4",SIZE,PREFIX,file)),shared);
        try(BtStream.Lease one=BtStream.open("shared",1);BtStream.Lease two=BtStream.open("shared",1)){
            one.close();
            check(shared.deadlines.containsKey(0),"one player cleared another's priorities");
            two.close();
            check(shared.deadlines.isEmpty(),"deadlines not restored after closing last player");
        }finally{BtStream.stop("shared");}

        long offset=(1L<<32)+17;
        try(RandomAccessFile out=new RandomAccessFile(file,"rw")){
            out.seek(offset);out.write(media,0,32);
        }
        Fake large=new Fake();
        long previous=(1L<<33)+123;
        large.verified.add((int)((previous+offset)/P));
        new BtStream("big",P,Collections.singletonList(new BtStream.Entry(7,"large.mkv",offset+32,previous,file)),large);
        try(BtStream.Lease player=BtStream.open("big",7)){
            try(Reply r=new Reply(player.url,"GET","bytes="+offset+"-")){
                r.expect(media,0,32);
                check(r.status==206&&"32".equals(r.headers.get("Content-Length")),"64-bit offset");
            }
            try(Reply waiting=new Reply(player.url,"GET","bytes=1-4")){
                waiting.blocked();
                BtStream.stop("big");
                check(player.isClosed()&&BtStream.list("big").isEmpty(),"stop");
                check(waiting.body.read()==-1,"pending socket did not stop");
            }
        }finally{BtStream.stop("big");}
    }

    private static SessionManager session(){
        SettingsPack pack=new SettingsPack().listenInterfaces("127.0.0.1:0");
        pack.setEnableDht(false);
        pack.setDhtBootstrapNodes("");
        pack.setEnableLsd(false);
        pack.setString(settings_pack.string_types.webtorrent_stun_server.swigValue(),"");
        pack.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(),false);
        pack.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(),false);
        SessionManager s=new SessionManager();
        s.start(new SessionParams(pack));
        return s;
    }

    private static void playback(File root)throws Exception{
        PlaybackState saved=new PlaybackState();
        saved.position=15000;saved.length=30000;saved.audio=2;saved.subtitle=-1;
        saved.audioMs=300;saved.subtitleMs=-120;saved.secondMs=790;
        PlaybackState restored=PlaybackState.read(saved.encode());
        check(restored.resume(30000)==15000,"bookmark");
        check(restored.audio==2&&restored.subtitle==-1,"tracks");
        check(restored.audioMs==300&&restored.subtitleMs==-120&&restored.secondMs==790,"track delays");
        check(restored.resume(50000)==0,"recycled URI");
        restored.position=29500;
        check(restored.resume(30000)==0&&PlaybackState.read("bad").resume(30000)==0,"stale bookmark");
        JSONArray files=new JSONArray()
            .put(new JSONArray().put("one.mp4").put("content://local/1"))
            .put(new JSONArray().put("notes.txt").put("content://local/2"))
            .put(new JSONArray().put("remote.mp4").put("https://example.invalid/hidden"))
            .put(new JSONArray().put("two.mkv").put("content://local/3"));
        PlaybackQueue queue=PlaybackQueue.local(files,3);
        check(queue.position==1&&queue.items.size()==2&&queue.items.get(0).name.equals("one.mp4"),"ordered playlist");
        String token=PlaybackQueue.retain(queue);
        check(PlaybackQueue.find(token)==queue&&token.length()<64,"Binder token");
        PlaybackQueue.forget(token);
        check(PlaybackQueue.find(token)==null,"released playlist");
        BitSet pieces=new BitSet();pieces.set(0,2);pieces.set(3);
        BtProgress snapshot=new BtProgress(pieces,100,3,1);
        BtProgress.FileView view=snapshot.view(51,300);
        check(view.verified==200&&view.percent==66,"clip partial first and last pieces");
        check(view.ranges.length==4&&view.ranges[0]==0&&view.ranges[3]==1,"verified ranges");
        check(snapshot.contiguous(51,300,100)==49&&snapshot.contiguous(51,300,210)==0,"gap");
        check(snapshot.contiguous(51,300,280)==20&&snapshot.contiguous(51,300,300)==0,"tail");
        Fake fake=new Fake();
        BtStream stream=new BtStream("episodes",P,Arrays.asList(
            new BtStream.Entry(1,"folder/a.mp4",P*50,0,new File(root,"A")),
            new BtStream.Entry(3,"folder/b.mp4",P*50,P*50,new File(root,"B"))),fake);
        PlaybackQueue shows=PlaybackQueue.torrent("episodes",3);
        PlaybackQueue.retain(shows);
        try{
            check(shows.position==1&&shows.items.get(0).index==1,"file indices and order");
            try(BtStream.Lease a=BtStream.open("episodes",1)){
                check(fake.deadlines.containsKey(0)&&!fake.deadlines.containsKey(50),"episode 1 window");
                check(BtStream.describe("episodes",1).contains("播放优先"),"active episode");
            }
            try(BtStream.Lease b=BtStream.open("episodes",3)){
                check(!fake.deadlines.containsKey(0)&&fake.deadlines.containsKey(50),"episode switch");
                BitSet verified=new BitSet();verified.set(50,55);
                stream.update(new BtProgress(verified,P,2,0));
                check(b.view().percent==10&&b.contiguous(0,1000)==P*5&&b.online()==2,"episode buffer");
                PlaybackQueue.published(null,"episodes","folder/b.mp4","content://local/3");
                check(shows.items.get(1).key().equals(queue.items.get(1).key()),"published identity");
            }
        }finally{stream.abort();PlaybackQueue.forget(shows.token);}
    }

    private static void nativeTransfer(File root,byte[] media)throws Exception{
        File seedDir=new File(root,"seed"),dest=new File(root,"dest");
        File base=new File(seedDir,"demo");
        Files.createDirectories(base.toPath());
        Files.createDirectories(new File(dest,"demo").toPath());
        byte[] data=new byte[PREFIX+SIZE];
        System.arraycopy(media,0,data,PREFIX,SIZE);
        Files.write(new File(base,"prefix.txt").toPath(),new byte[PREFIX]);
        Files.write(new File(base,"clip.mp4").toPath(),media);
        // Full-length but invalid content. No payload must be returned until the hashes pass.
        Files.write(new File(dest,"demo/clip.mp4").toPath(),new byte[SIZE]);
        File meta=new File(root,"stream.torrent");
        int count=(data.length+P-1)/P;
        try(DataOutputStream out=new DataOutputStream(new FileOutputStream(meta))){
            out.writeBytes("d4:infod5:filesld6:lengthi"+PREFIX+"e4:pathl10:prefix.txteed6:lengthi"+SIZE+
                    "e4:pathl8:clip.mp4eee4:name4:demo12:piece lengthi"+P+"e6:pieces"+(count*20)+":");
            MessageDigest sha=MessageDigest.getInstance("SHA-1");
            for(int p=0;p<count;p++){
                sha.update(data,p*P,Math.min(P,data.length-p*P));
                out.write(sha.digest());
            }
            out.writeBytes("ee");
        }
        TorrentInfo info=new TorrentInfo(meta);
        Sha1Hash hash=info.infoHashes().getBest();
        SessionManager seed=session(),client=session();
        BtStream stream=null;
        try{
            seed.download(info,seedDir);
            client.download(info,dest,null,new Priority[]{Priority.IGNORE,Priority.DEFAULT},null,new torrent_flags_t());
            eventually(()->seed.find(hash)!=null&&seed.find(hash).status(true).isSeeding(),"seed check");
            eventually(()->client.find(hash)!=null&&client.find(hash).status(true).state()==TorrentStatus.State.DOWNLOADING,
                    "client ready");
            TorrentHandle h=client.find(hash);
            h.setDownloadLimit(1024*1024);
            stream=BtStream.attach("native",h,info,dest,Collections.singletonList(Swarm.choices(info).get(1)));
            Transfer settings=new Transfer();settings.priority=1;
            stream.refresh(settings,h,h.status(true));
            eventually(()->h.piecePriority(2)==Priority.TOP_PRIORITY,"user priority");
            BtStream.priority("native",-1);
            stream.refresh(settings,h,h.status(true));
            eventually(()->h.piecePriority(2)==Priority.DEFAULT,"restore auto priority");
            int position=90*P-PREFIX+211;
            try(BtStream.Lease player=BtStream.open("native",1)){
                eventually(()->h.piecePriority(2)==Priority.TOP_PRIORITY&&h.piecePriority(count-1)==Priority.TOP_PRIORITY,
                        "native head/tail priorities");
                try(Reply r=new Reply(player.url,"GET","bytes="+position+"-"+(position+P))){
                    eventually(()->h.piecePriority(90)==Priority.TOP_PRIORITY&&h.piecePriority(2)==Priority.DEFAULT,
                            "native seek priority");
                    check(!h.havePiece(90),"damaged piece accepted");
                    r.blocked();
                    int port=seed.swig().listen_port();
                    check(port>0,"seed port");
                    h.swig().connect_peer(new TcpEndpoint("127.0.0.1",port).swig());
                    r.expect(media,position,P+1);
                    check(h.havePiece(90)&&h.havePiece(91),"native verified pieces");
                    Thread.sleep(1050);
                    stream.refresh(settings,h,h.status(true));
                    check(player.view()!=null&&player.view().verified>=P*2,"native range snapshot");
                    System.out.println("Native seek served "+(P+1)+" bytes with "+h.status(true).totalWantedDone()+
                            "/"+SIZE+" media bytes verified");
                }
                range(player.url,"bytes=-512",media,SIZE-512,512);
                eventually(()->h.status(true).isFinished(),"complete transfer");
                h.pause();stream.quiesce();client.stop();
                stream.completed();
                Files.delete(new File(dest,"demo/clip.mp4").toPath());
                range(player.url,null,media,0,SIZE);
            }
        }finally{
            if(stream!=null)stream.abort();
            client.stop();seed.stop();
        }
    }

    public static void main(String[] args)throws Exception{
        File root=Files.createTempDirectory("bt-stream-").toFile();
        try{
            byte[] media=new byte[SIZE];new Random(713).nextBytes(media);
            playback(root);
            loopback(root,media);
            if(Arrays.asList(args).contains("--native"))nativeTransfer(root,media);
            System.out.println(checks+" BT stream checks passed");
        }finally{
            try(java.util.stream.Stream<java.nio.file.Path> paths=Files.walk(root.toPath())){
                paths.sorted(Comparator.reverseOrder()).forEach(p->p.toFile().delete());
            }
        }
    }
}
