package io.github.spinor001.xiugou;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.regex.*;

/** JDK loopback tests for manifest selection, HTTP retries, cache and ordered reconstruction. */
public final class AdaptiveMediaTest {
    private static final String HEADER="#EXTM3U\n";
    private static final String END="#EXT-X-ENDLIST\n";
    private static final String MEDIA="#EXTINF:1,\n";
    private static final String BASE="https://example.org/a/";
    private static int tests;
    private static void check(boolean ok,String description){
        if(!ok)throw new AssertionError(description);
        tests++;
    }
    private static List<StreamManifest.Track> parse(String value)throws IOException{
        return StreamManifest.parse(new URL(BASE+"test"),url->new StreamManifest.DocumentText(url,value));
    }
    private static void rejected(String input)throws Exception{
        try{parse(input);throw new AssertionError("accepted "+input);}
        catch(IOException expected){tests++;}
    }
    private static void playlists()throws Exception{
        check(AdaptiveMedia.supports(BASE+"index.m3u8?sig=123"),"HLS query");
        check(AdaptiveMedia.supports(BASE+"X.MPD"),"DASH suffix");
        check(!AdaptiveMedia.supports("file:///tmp/film.m3u8"),"local");
        check(!AdaptiveMedia.supports("https://user:password@example.org/test.mpd"),"credentials");
        check(!AdaptiveMedia.supports(BASE+"video.mp4?name=test.mpd"),"not a manifest");

        String master=HEADER+"#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",URI=\"first.m3u8\"\n"
            +"#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"a\",URI=\"chosen.m3u8\",DEFAULT=YES\n"
            +"#EXT-X-STREAM-INF:BANDWIDTH=100,CODECS=\"avc1.42001e,mp4a.40.2\"\nlow.m3u8\n"
            +"#EXT-X-STREAM-INF:BANDWIDTH=200,CODECS=\"avc1.42001e,mp4a.40.2\",AUDIO=\"a\"\nhigh.m3u8\n";
        List<StreamManifest.Track> streams=StreamManifest.parse(new URL(BASE+"master.m3u8"),url->{
            String path=url.getPath();
            if(path.endsWith("/master.m3u8"))return new StreamManifest.DocumentText(url,master);
            if(path.endsWith("/high.m3u8"))return new StreamManifest.DocumentText(url,HEADER+MEDIA+"v.ts\n"+END);
            if(path.endsWith("/chosen.m3u8"))return new StreamManifest.DocumentText(url,HEADER+MEDIA+"a.aac\n"+END);
            throw new AssertionError(path);
        });
        check(streams.size()==2&&streams.get(0).kind==StreamManifest.Kind.VIDEO
            &&streams.get(1).kind==StreamManifest.Kind.AUDIO,"external audio");
        check(streams.get(1).parts.get(0).url.toString().equals(BASE+"a.aac"),"relative URLs");
        rejected(HEADER+MEDIA+"live.ts\n");
        rejected(HEADER+"#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n"+MEDIA+"a.ts\n"+END);
        rejected(HEADER+"#EXT-X-SESSION-KEY:METHOD=SAMPLE-AES\n"+MEDIA+"a.ts\n"+END);
        for(String bad:new String[]{"file:///private/a","http://example.org/downgrade","data:text/plain,hi",
                "https://user@example.com/asset","https://server:77777/secret","ftp://example.org/file"})
            rejected(HEADER+MEDIA+bad+"\n"+END);
        rejected(HEADER+MEDIA+"#EXT-X-BYTERANGE:10\na.ts\n"+END);
        rejected(HEADER+MEDIA+"file.ts\n#EXT-X-DISCONTINUITY\n"+MEDIA+"more.ts\n"+END);

        String start="<MPD type='static' mediaPresentationDuration='PT6S'><Period><AdaptationSet contentType='video'>";
        String rep="<Representation id='q' bandwidth='99'>";
        String end="</Representation></AdaptationSet></Period></MPD>";
        String init="<SegmentTemplate timescale='2' initialization='init-$RepresentationID$.mp4' "+
            "media='s-$Bandwidth$-$Number%03d$-$Time$.m4s' startNumber='4' ";
        List<StreamManifest.Piece> parts=parse(start+init+"duration='4'/>"+rep+"<BaseURL>v/</BaseURL>"+end).get(0).parts;
        check(parts.size()==4&&parts.get(0).url.toString().equals(BASE+"v/init-q.mp4"),"template init");
        check(parts.get(3).url.toString().equals(BASE+"v/s-99-006-8.m4s"),"template time and number");
        String timeline="<SegmentTimeline><S t='0' d='2' r='-1'/><S t='4' d='4' r='-1'/></SegmentTimeline>";
        parts=parse(start+rep+init+">"+timeline+"</SegmentTemplate>"+end).get(0).parts;
        check(parts.size()==5&&parts.get(4).url.toString().equals(BASE+"s-99-007-8.m4s"),"negative repeats");
        String shifted=init+"presentationTimeOffset='6'><SegmentTimeline><S t='7' d='4'/></SegmentTimeline></SegmentTemplate>";
        check(parse(start+rep+shifted+end).get(0).startUs==500000,"presentation time offset");
        parts=parse(start+rep+"<BaseURL>a.mp4</BaseURL><SegmentList><Initialization range='0-9'/>"+
            "<SegmentURL mediaRange='10-19'/><SegmentURL media='tail.m4s'/></SegmentList>"+end).get(0).parts;
        check(parts.size()==3&&parts.get(1).start==10&&parts.get(1).length==10&&parts.get(2).start==-1,"list");
        StreamManifest.Track whole=parse(start+rep+"<BaseURL>one.mp4</BaseURL><SegmentBase indexRange='100-150'>"+
            "<Initialization range='0-99'/></SegmentBase>"+end).get(0);
        check(whole.completeFile&&whole.parts.size()==1&&whole.parts.get(0).url.toString().equals(BASE+"one.mp4"),"base");
        check(!parse(start+rep+"<BaseURL>v.mp4</BaseURL><SegmentBase><Initialization sourceURL='init.mp4'/>"+
            "</SegmentBase>"+end).get(0).completeFile,"separate init needs merging");
        check(!parse(start+rep+"<SegmentList><SegmentURL media='video.m4s'/></SegmentList>"+end).get(0).completeFile,
            "one fragment can still need remuxing");
        rejected(start+rep+"<ContentProtection/>"+end);
        rejected(start.replace("static","dynamic")+rep+"<BaseURL>a.mp4</BaseURL>"+end);
        rejected(start+rep+"<BaseURL>file:///a.mp4</BaseURL>"+end);
        rejected("<!DOCTYPE MPD><MPD/>");
        rejected(start+rep+init+"><SegmentTimeline><S d='1' r='9999999'/></SegmentTimeline></SegmentTemplate>"+end);
    }

    private static final class Server implements AutoCloseable {
        final HttpServer server;
        final ExecutorService pool=Executors.newCachedThreadPool();
        final AtomicInteger requests=new AtomicInteger();
        final AtomicBoolean failOnce=new AtomicBoolean(true);
        volatile boolean badRange;
        volatile Transfer cancelOnSecond;
        final String url;
        final Path samples;
        Server(Path samples)throws IOException{
            this.samples=samples;
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            url="http://127.0.0.1:"+server.getAddress().getPort()+"/";
            server.setExecutor(pool);
            server.createContext("/",this::serve);
            server.start();
        }
        void serve(HttpExchange x)throws IOException{
            try{
                String name=x.getRequestURI().getPath().substring(1);
                byte[] data;
                if(name.equals("test.m3u8")){
                    String list=HEADER+"#EXT-X-MAP:URI=\"data\",BYTERANGE=\"3@0\"\n"+
                        MEDIA+"#EXT-X-BYTERANGE:4@3\ndata\n"+MEDIA+"#EXT-X-BYTERANGE:3\ndata\n"+END;
                    data=list.getBytes(StandardCharsets.UTF_8);
                }else if(name.equals("private.mpd")){
                    x.getResponseHeaders().set("Location","file:///not-a-remote-playlist");
                    x.sendResponseHeaders(302,-1);return;
                }else if(name.equals("data")){
                    requests.incrementAndGet();
                    if(failOnce.compareAndSet(true,false)){x.sendResponseHeaders(500,-1);return;}
                    data="0123456789".getBytes(StandardCharsets.UTF_8);
                }else if(samples!=null&&samples.resolve(name).normalize().startsWith(samples)){
                    data=Files.readAllBytes(samples.resolve(name));
                }else{x.sendResponseHeaders(404,-1);return;}
                String range=x.getRequestHeaders().getFirst("Range");
                int lo=0,hi=data.length-1;
                if(range!=null){
                    Matcher m=Pattern.compile("bytes=(\\d+)-(\\d+)").matcher(range);
                    if(!m.matches()){x.sendResponseHeaders(416,-1);return;}
                    lo=Integer.parseInt(m.group(1));hi=Integer.parseInt(m.group(2));
                    if(lo==3&&cancelOnSecond!=null){
                        cancelOnSecond.cancel();cancelOnSecond=null;
                        try{Thread.sleep(250);}catch(InterruptedException e){Thread.currentThread().interrupt();}
                    }
                    x.getResponseHeaders().set("Content-Range","bytes "+(badRange?lo+1:lo)+"-"+hi+"/"+data.length);
                }
                x.sendResponseHeaders(range==null?200:206,hi-lo+1);
                x.getResponseBody().write(data,lo,hi-lo+1);
            }finally{x.close();}
        }
        public void close(){server.stop(0);pool.shutdownNow();}
    }

    private static void requests(File dir)throws Exception{
        try(Server server=new Server(null)){
            String url=server.url+"test.m3u8";
            Transfer first=new Transfer();
            List<StreamManifest.Piece> pieces=AdaptiveMedia.prepare(first,url,dir,4).get(0).parts;
            check(server.requests.get()==4&&first.retries==1&&first.done.get()==10,"retry a single segment");
            StringBuilder buf=new StringBuilder();
            for(StreamManifest.Piece p:pieces)buf.append(new String(Files.readAllBytes(p.file.toPath()),StandardCharsets.UTF_8));
            check(buf.toString().equals("0123456789"),"ordered byte ranges");
            Transfer next=new Transfer();
            AdaptiveMedia.prepare(next,url,dir,1);
            check(next.restoredBytes==10&&server.requests.get()==4,"persistent segment reuse");
            Files.write(pieces.get(1).file.toPath(),new byte[4]);
            AdaptiveMedia.prepare(next,url,dir,1);
            check(next.restoredBytes==6&&server.requests.get()==5,"damaged cache repair");
            server.badRange=true;
            Files.delete(pieces.get(0).file.toPath());
            try{AdaptiveMedia.prepare(next,url,dir,1);throw new AssertionError("range");}
            catch(IOException e){check(e.getMessage().contains("范围"),"invalid Content-Range");}
            try{AdaptiveMedia.prepare(next,server.url+"private.mpd",dir,1);throw new AssertionError("redirect");}
            catch(IOException e){check(StreamManifest.UNSAFE.equals(e.getMessage()),"unsafe redirect");}
            next.cancel();
            try{AdaptiveMedia.prepare(next,url,dir,1);throw new AssertionError("cancel");}
            catch(InterruptedIOException expected){tests++;}
        }
        try(Server s=new Server(null)){
            Transfer paused=new Transfer();
            s.failOnce.set(false);s.cancelOnSecond=paused;
            try{AdaptiveMedia.prepare(paused,s.url+"test.m3u8",dir,1);throw new AssertionError("pause");}
            catch(InterruptedIOException expected){check(paused.done.get()==3,"one segment persisted at pause");}
            Transfer resumed=new Transfer();
            AdaptiveMedia.prepare(resumed,s.url+"test.m3u8",dir,2);
            check(resumed.restoredBytes==3&&resumed.done.get()==10,"restart after pause");
        }
    }
    private static String hashes(List<String> command)throws Exception{
        command.addAll(Arrays.asList("-f","streamhash","-hash","sha256","-"));
        Process proc=new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        StringBuilder result=new StringBuilder();
        try(BufferedReader lines=new BufferedReader(new InputStreamReader(proc.getInputStream(),StandardCharsets.UTF_8))){
            String s;
            while((s=lines.readLine())!=null)result.append(s).append('\n');
        }
        check(proc.waitFor()==0&&result.toString().contains(",v,SHA256=")&&result.toString().contains(",a,SHA256="),
            "decode both streams");
        return result.toString();
    }
    private static void adb(String... args)throws Exception{
        List<String> cmd=new ArrayList<>();cmd.add("adb");Collections.addAll(cmd,args);
        Process p=new ProcessBuilder(cmd).inheritIO().start();
        if(!p.waitFor(60,TimeUnit.SECONDS)){p.destroyForcibly();throw new IOException("emulator timeout");}
        check(p.exitValue()==0,"emulator command");
    }
    // Without an emulator only the TS muxer is available in the JDK.
    private static void decode(Path fixtures,File dir,String device)throws Exception{
        try(Server s=new Server(fixtures)){
            for(String name:new String[]{"master.m3u8","frag.m3u8","range.m3u8","split.m3u8","base.mpd",
                    "dash/index.mpd","list/index.mpd","bframes/b.m3u8","bframes/dash/bdash.mpd"}){
                List<StreamManifest.Track> tracks=AdaptiveMedia.prepare(new Transfer(),s.url+name,dir,4);
                check(tracks.size()==(name.endsWith(".mpd")&&!name.equals("base.mpd")||name.equals("split.m3u8")?2:1),name);
                if(name.endsWith("bdash.mpd"))
                    check(Math.abs(tracks.get(1).startUs-tracks.get(0).startUs-328000)<3000,"DASH audio offset");
                List<String> command=new ArrayList<>(Arrays.asList("ffmpeg","-nostdin","-v","error","-xerror"));
                for(int i=0;i<tracks.size();i++){
                    File file=new File(dir,"track"+i);
                    try(OutputStream out=new FileOutputStream(file)){
                        for(StreamManifest.Piece p:tracks.get(i).parts)Files.copy(p.file.toPath(),out);
                    }
                    command.add("-i");command.add(file.getPath());
                }
                command.addAll(Arrays.asList("-map","0:v:0","-map",(tracks.size()-1)+":a:0"));
                String original=hashes(command);
                if(!device.isEmpty()||TsMp4.matches(tracks)){
                    File mp4=new File(dir,"output.mp4");
                    if(device.isEmpty())AdaptiveMedia.download(new Transfer(),s.url+name,dir,mp4,4);
                    else{
                        if(!device.matches("/data/local/tmp/xg-mux-[A-Za-z0-9]+"))throw new IOException("test directory");
                        adb("shell","CLASSPATH="+device+"/runner.jar:"+device+"/test.apk","app_process","/system/bin",
                            "io.github.spinor001.xiugou.DeviceMuxTest",s.url.replace("127.0.0.1","10.0.2.2")+name,device);
                        adb("pull",device+"/result.mp4",mp4.getPath());
                        if(name.equals("base.mpd"))
                            check(Arrays.equals(Files.readAllBytes(fixtures.resolve("source.mp4")),Files.readAllBytes(mp4.toPath())),
                                  "preserve complete MP4");
                    }
                    String merged=hashes(new ArrayList<>(Arrays.asList("ffmpeg","-nostdin","-v","error","-xerror",
                        "-i",mp4.getPath(),"-map","0:v:0","-map","0:a:0")));
                    check(original.equals(merged),"every decoded frame and audio sample after remux: "+name);
                }
                System.out.println("Decoded audio and video from "+name);
            }
        }
    }
    private static void clean(File dir)throws IOException{
        File[] children=dir.listFiles();
        if(children!=null)for(File f:children)clean(f);
        Files.deleteIfExists(dir.toPath());
    }
    public static void main(String[] args)throws Exception{
        File dir=Files.createTempDirectory("xiugou-playlist-").toFile();
        try{
            playlists();requests(dir);
            if(args.length>0)decode(Paths.get(args[0]).toAbsolutePath().normalize(),dir,args.length>1?args[1]:"");
            System.out.println(tests+" adaptive media checks passed");
        }finally{clean(dir);}
    }
}
