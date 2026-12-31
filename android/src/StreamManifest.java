package io.github.spinor001.xiugou;

import java.io.*;
import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.regex.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;
import org.xml.sax.InputSource;

/** Bounded, clear VOD playlists only. Network access is delegated to AdaptiveMedia. */
final class StreamManifest {
    static final int MAX_PIECES = 20000;
    static final String DRM = "不支持加密或受 DRM 保护的媒体";
    static final String LIVE = "仅支持有明确结束位置的点播清单";
    static final String BAD = "媒体清单格式异常或超出支持范围";
    static final String UNSAFE = "清单含不安全的地址或跳转";

    interface Loader { DocumentText load(URL url) throws IOException; }
    static final class DocumentText {
        final URL url;
        final String text;
        DocumentText(URL url,String text){this.url=url;this.text=text.trim();}
    }
    static final class Piece {
        final URL url;
        final long start,length;
        File file;
        Piece(URL url,long start,long length){this.url=url;this.start=start;this.length=length;}
        long end(){return start+length-1;}
    }
    enum Kind { VIDEO, AUDIO, BOTH }
    static final class Track {
        Kind kind;
        final List<Piece> parts=new ArrayList<>();
        long durationUs;
        boolean completeFile;
        long startUs=Long.MIN_VALUE;
        private int chars;
        Track(Kind kind){this.kind=kind;}
        void add(URL url,long start,long length)throws IOException{
            chars+=url.toString().length();
            require(parts.size()<MAX_PIECES&&chars<=12*1024*1024&&
                ((start==-1&&length==-1)||(start>=0&&length>0&&start<=Long.MAX_VALUE-length)));
            parts.add(new Piece(url,start,length));
        }
        void segment(URL url,String range)throws IOException{
            if(range.isEmpty()){add(url,-1,-1);return;}
            String[] a=range.split("-",-1);require(a.length==2);
            long start=number(a[0]),end=number(a[1]);
            require(end>=start&&end<Long.MAX_VALUE);
            add(url,start,end-start+1);
        }
    }

    static URL resolve(URL base,String name)throws IOException{
        name=name.trim();
        if(name.isEmpty()||name.length()>16384||name.contains("\\")||name.indexOf('#')>=0)
            throw new IOException(UNSAFE);
        try{
            URL url=new URL(base,name);
            URI uri=url.toURI();
            if(!("http".equals(url.getProtocol())||"https".equals(url.getProtocol()))
                ||uri.getHost()==null||uri.getUserInfo()!=null||uri.getPort()==0||uri.getPort()>65535
                ||(base!=null&&"https".equals(base.getProtocol())&&!"https".equals(url.getProtocol())))
                throw new IOException(UNSAFE);
            return url;
        }catch(URISyntaxException|MalformedURLException|IllegalArgumentException e){
            throw new IOException(UNSAFE);
        }
    }
    static List<Track> parse(URL url,Loader loader)throws IOException{
        try{
            DocumentText doc=loader.load(url);
            if(doc.text.startsWith("#EXTM3U"))return hls(doc,loader,0);
            if(doc.text.startsWith("<"))return dash(doc);
            throw new IOException(BAD);
        }catch(IOException e){throw e;}
        catch(Exception e){throw new IOException(BAD,e);}
    }
    private static void require(boolean ok)throws IOException{if(!ok)throw new IOException(BAD);}
    private static long number(String s)throws IOException{
        try{long n=Long.parseLong(s);require(n>=0);return n;}
        catch(NumberFormatException e){throw new IOException(BAD);}
    }
    private static long optional(String s,long fallback)throws IOException{return s.isEmpty()?fallback:number(s);}
    private static int preference(String codecs){
        String value=codecs.toLowerCase(Locale.ROOT);
        if(value.contains("avc1")||value.contains("avc3"))return 4;
        if(value.contains("hvc1")||value.contains("hev1"))return 3;
        if(value.contains("av01")||value.contains("vp09"))return 1;
        return 2;
    }

    // HLS master and media playlists, including external audio and fMP4 init ranges.
    private static final Pattern ATTRIBUTE=Pattern.compile("(?:^|,)\\s*([A-Z0-9-]+)=(?:\"([^\"]*)\"|([^,]*))");
    private static Map<String,String> attrs(String line){
        Map<String,String> values=new HashMap<>();
        Matcher m=ATTRIBUTE.matcher(line.substring(line.indexOf(':')+1));
        while(m.find())values.put(m.group(1),m.group(2)==null?m.group(3).trim():m.group(2));
        return values;
    }
    private static void hlsPiece(Track track,URL url,String range)throws IOException{
        if(range==null){track.add(url,-1,-1);return;}
        String[] pair=range.split("@",-1);
        require(pair.length<=2);
        long start;
        if(pair.length==2)start=number(pair[1]);
        else{
            require(!track.parts.isEmpty());
            Piece previous=track.parts.get(track.parts.size()-1);
            require(previous.start>=0&&previous.url.toString().equals(url.toString()));
            start=previous.end()+1;
        }
        track.add(url,start,number(pair[0]));
    }
    private static List<Track> hls(DocumentText doc,Loader loader,int depth)throws IOException{
        require(depth<=3&&doc.text.startsWith("#EXTM3U"));
        String[] lines=doc.text.split("\\r?\\n");
        Track track=new Track(Kind.BOTH);
        Map<String,String> next=null;
        Map<String,Map<String,String>> audio=new HashMap<>();
        String variant=null,group=null,range=null;
        int best=-1;
        long bitrate=-1;
        boolean end=false,media=false,expect=false;
        for(String raw:lines){
            String line=raw.trim();
            if(line.isEmpty())continue;
            if(line.startsWith("#EXT-X-KEY:")||line.startsWith("#EXT-X-SESSION-KEY:")){
                if(!"NONE".equals(attrs(line).get("METHOD")))throw new IOException(DRM);
            }else if(line.startsWith("#EXT-X-STREAM-INF:")){
                require(next==null);next=attrs(line);
            }else if(line.startsWith("#EXT-X-MEDIA:")){
                Map<String,String> a=attrs(line);
                if("AUDIO".equals(a.get("TYPE"))&&a.containsKey("GROUP-ID")){
                    String id=a.get("GROUP-ID");
                    if(!audio.containsKey(id)||"YES".equals(a.get("DEFAULT")))audio.put(id,a);
                }
            }else if(line.startsWith("#EXT-X-MAP:")){
                Map<String,String> a=attrs(line);
                require(a.containsKey("URI")&&!media&&track.parts.isEmpty());
                hlsPiece(track,resolve(doc.url,a.get("URI")),a.get("BYTERANGE"));
            }else if(line.startsWith("#EXT-X-BYTERANGE:")){
                range=line.substring(line.indexOf(':')+1).trim();
            }else if(line.startsWith("#EXTINF:")){
                require(!expect);
                String seconds=line.substring(8).split(",",2)[0];
                double d=Double.parseDouble(seconds);
                require(d>0&&d<=86400);
                track.durationUs+=Math.round(d*1000000);expect=true;
            }else if(line.equals("#EXT-X-ENDLIST"))end=true;
            else if(line.equals("#EXT-X-GAP")||(media&&line.equals("#EXT-X-DISCONTINUITY")))
                throw new IOException("不支持缺失片段或时间轴中断的清单");
            else if(!line.startsWith("#")){
                require(!end);
                if(next!=null){
                    int priority=preference(next.getOrDefault("CODECS",""));
                    long rate=optional(next.getOrDefault("BANDWIDTH",""),0);
                    if(priority>best||(priority==best&&rate>bitrate)){
                        best=priority;bitrate=rate;variant=line;group=next.get("AUDIO");
                    }
                    next=null;
                }else{
                    require(expect);media=true;expect=false;
                    hlsPiece(track,resolve(doc.url,line),range);range=null;
                }
            }
        }
        require(next==null&&!expect&&range==null);
        if(variant!=null){
            require(!media&&depth<3);
            List<Track> streams=hls(loader.load(resolve(doc.url,variant)),loader,depth+1);
            if(group!=null){
                Map<String,String> selected=audio.get(group);require(selected!=null);
                if(selected.containsKey("URI")){
                    require(streams.size()==1);
                    List<Track> second=hls(loader.load(resolve(doc.url,selected.get("URI"))),loader,depth+1);
                    require(second.size()==1);
                    streams.get(0).kind=Kind.VIDEO;
                    second.get(0).kind=Kind.AUDIO;
                    return Arrays.asList(streams.get(0),second.get(0));
                }
            }
            return streams;
        }
        if(!end)throw new IOException(LIVE);
        require(media);
        return Collections.singletonList(track);
    }

    // DASH inheritance is from MPD / Period / AdaptationSet / Representation.
    private static List<Element> children(Element e,String name){
        List<Element> result=new ArrayList<>();
        for(Node n=e.getFirstChild();n!=null;n=n.getNextSibling())
            if(n instanceof Element&&name.equals(n.getLocalName()))result.add((Element)n);
        return result;
    }
    private static Element first(Element e,String name){
        if(e!=null)for(Node n=e.getFirstChild();n!=null;n=n.getNextSibling())
            if(n instanceof Element&&name.equals(n.getLocalName()))return (Element)n;
        return null;
    }
    private static String attr(List<Element> chain,String name){
        for(int i=chain.size()-1;i>=0;i--)
            if(chain.get(i).hasAttribute(name))return chain.get(i).getAttribute(name);
        return "";
    }
    private static Element nested(List<Element> chain,String name){
        for(int i=chain.size()-1;i>=0;i--){
            Element e=first(chain.get(i),name);
            if(e!=null)return e;
        }
        return null;
    }
    private static final class Choice {
        List<Element> path;
        int priority=-1;
        long bandwidth=-1;
        void offer(List<Element> candidate,int rank)throws IOException{
            long rate=optional(attr(candidate,"bandwidth"),0);
            if(rank>priority||rank==priority&&rate>bandwidth){
                path=candidate;priority=rank;bandwidth=rate;
            }
        }
    }
    private static List<Track> dash(DocumentText doc)throws Exception{
        if(doc.text.contains("<!DOCTYPE")||doc.text.contains("<!ENTITY"))throw new IOException(UNSAFE);
        DocumentBuilderFactory f=DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);f.setExpandEntityReferences(false);
        javax.xml.parsers.DocumentBuilder builder=f.newDocumentBuilder();
        builder.setEntityResolver((publicId,systemId)->{throw new IOException(UNSAFE);});
        Document xml=builder.parse(new InputSource(new StringReader(doc.text)));
        Element root=xml.getDocumentElement();
        require("MPD".equals(root.getLocalName()));
        if(xml.getElementsByTagNameNS("*","ContentProtection").getLength()!=0)throw new IOException(DRM);
        if(!root.getAttribute("type").isEmpty()&&!"static".equals(root.getAttribute("type")))throw new IOException(LIVE);
        List<Element> periods=children(root,"Period");
        if(periods.size()!=1)throw new IOException("仅支持单时间段 DASH 点播");
        Element period=periods.get(0);
        String duration=period.hasAttribute("duration")?period.getAttribute("duration"):root.getAttribute("mediaPresentationDuration");
        long micros=duration.isEmpty()?0:Duration.parse(duration).toNanos()/1000;
        require(micros>=0);
        Choice video=new Choice(),audio=new Choice();
        for(Element group:children(period,"AdaptationSet")){
            for(Element rep:children(group,"Representation")){
                List<Element> p=Arrays.asList(root,period,group,rep);
                String mime=attr(p,"mimeType"),type=attr(p,"contentType"),codecs=attr(p,"codecs");
                if(mime.contains("webm"))continue;
                if("video".equals(type)||mime.startsWith("video/")||codecs.matches("(avc|hev|hvc|av0).*")||rep.hasAttribute("width"))
                    video.offer(p,preference(codecs));
                else if("audio".equals(type)||mime.startsWith("audio/")||codecs.contains("mp4a"))
                    audio.offer(p,codecs.contains("mp4a")?2:1);
            }
        }
        List<Track> tracks=new ArrayList<>();
        if(video.path!=null)tracks.add(build(doc.url,video.path,audio.path==null?Kind.BOTH:Kind.VIDEO,micros));
        if(audio.path!=null)tracks.add(build(doc.url,audio.path,Kind.AUDIO,micros));
        require(!tracks.isEmpty());
        return tracks;
    }
    private static Track build(URL source,List<Element> path,Kind kind,long duration)throws IOException{
        URL base=source;
        Track track=new Track(kind);track.durationUs=duration;
        List<Element> addressing=new ArrayList<>();
        String mode="";
        for(Element level:path){
            Element b=first(level,"BaseURL");
            if(b!=null)base=resolve(base,b.getTextContent());
            for(String name:new String[]{"SegmentTemplate","SegmentList","SegmentBase"}){
                Element e=first(level,name);
                if(e==null)continue;
                if(!name.equals(mode)){addressing.clear();mode=name;}
                addressing.add(e);
            }
        }
        if("SegmentTemplate".equals(mode)){
            template(track,base,path,addressing,duration);
        }else if("SegmentList".equals(mode)){
            timelineOrigin(track,addressing);
            Element init=nested(addressing,"Initialization");
            if(init!=null)listed(track,base,init,"sourceURL","range");
            Element owner=addressing.get(addressing.size()-1);
            for(int i=addressing.size()-2;i>=0&&first(owner,"SegmentURL")==null;i--)owner=addressing.get(i);
            require(first(owner,"SegmentURL")!=null);
            for(Element e:children(owner,"SegmentURL"))listed(track,base,e,"media","mediaRange");
        }else{
            // A SegmentBase file is already the complete representation, including
            // its in-file initialization and index ranges. Fetch it exactly once.
            require(!source.toString().equals(base.toString())&&!base.getPath().endsWith("/"));
            Element init=nested(addressing,"Initialization");
            if(init!=null&&init.hasAttribute("sourceURL")
                &&!resolve(base,init.getAttribute("sourceURL")).toString().equals(base.toString()))
                listed(track,base,init,"sourceURL","range");
            track.add(base,-1,-1);
            track.completeFile=track.parts.size()==1;
        }
        return track;
    }
    private static void listed(Track track,URL base,Element e,String key,String range)throws IOException{
        URL url=e.hasAttribute(key)?resolve(base,e.getAttribute(key)):base;
        track.segment(url,e.getAttribute(range));
    }
    private static final Pattern TOKEN=Pattern.compile("\\$(RepresentationID|Bandwidth|Number|Time)(?:%0([1-9][0-9]?)d)?\\$|\\$\\$");
    private static URL fill(URL base,String template,List<Element> path,long index,long time)throws IOException{
        Matcher m=TOKEN.matcher(template);
        StringBuffer out=new StringBuffer();
        int end=0;
        while(m.find()){
            require(template.substring(end,m.start()).indexOf('$')<0);
            String key=m.group(1),value;
            if(key==null)value="$";
            else if(key.equals("RepresentationID"))value=attr(path,"id");
            else if(key.equals("Bandwidth"))value=attr(path,"bandwidth");
            else value=Long.toString(key.equals("Number")?index:time);
            require(!value.isEmpty()&&value.length()<1024);
            if(m.group(2)!=null)value=String.format(Locale.ROOT,"%0"+m.group(2)+"d",number(value));
            m.appendReplacement(out,Matcher.quoteReplacement(value));
            end=m.end();require(out.length()<16384);
        }
        require(template.substring(end).indexOf('$')<0);
        m.appendTail(out);
        return resolve(base,out.toString());
    }
    private static long ceil(long a,long b)throws IOException{
        require(a>0&&b>0);return 1+(a-1)/b;
    }
    private static void timelineOrigin(Track track,List<Element> address)throws IOException{
        Element firstRun=first(nested(address,"SegmentTimeline"),"S");
        if(firstRun==null)return;
        long scale=optional(attr(address,"timescale"),1);
        long t=optional(firstRun.getAttribute("t"),0);
        long offset=optional(attr(address,"presentationTimeOffset"),0);
        require(scale>0);
        double us=(t-offset)*1000000.0/scale;
        require(Math.abs(us)<1e12);
        track.startUs=Math.round(us);
    }
    private static void template(Track track,URL base,List<Element> path,List<Element> address,long micros)throws IOException{
        String media=attr(address,"media"),init=attr(address,"initialization");
        long index=optional(attr(address,"startNumber"),1),scale=optional(attr(address,"timescale"),1);
        long offset=optional(attr(address,"presentationTimeOffset"),0);
        require(!media.isEmpty()&&scale>0);
        if(!init.isEmpty())track.add(fill(base,init,path,index,0),-1,-1);
        long duration=(long)Math.ceil(micros*(double)scale/1000000.0);
        Element timeline=nested(address,"SegmentTimeline");
        if(timeline==null){
            long step=number(attr(address,"duration"));require(step>0);
            long count=attr(address,"endNumber").isEmpty()?ceil(duration,step):
                Math.addExact(number(attr(address,"endNumber"))-index,1);
            require(count>0&&count<=MAX_PIECES);
            for(long i=0;i<count;i++)
                track.add(fill(base,media,path,Math.addExact(index,i),Math.multiplyExact(i,step)),-1,-1);
            return;
        }
        timelineOrigin(track,address);
        List<Element> runs=children(timeline,"S");
        require(!runs.isEmpty());
        long t=0;
        for(int i=0;i<runs.size();i++){
            Element run=runs.get(i);
            t=optional(run.getAttribute("t"),t);
            long d=number(run.getAttribute("d"));require(d>0);
            String r=run.getAttribute("r");
            long count;
            if("-1".equals(r)){
                long end=i+1<runs.size()?number(runs.get(i+1).getAttribute("t")):Math.addExact(offset,duration);
                count=ceil(end-t,d);
            }else count=Math.addExact(optional(r,0),1);
            require(count<=MAX_PIECES);
            for(long j=0;j<count;j++){
                track.add(fill(base,media,path,index,t),-1,-1);
                t=Math.addExact(t,d);index=Math.addExact(index,1);
            }
        }
    }
}
