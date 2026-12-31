package io.github.spinor001.xiugou;

import java.io.*;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

/** Optional second (text) subtitle line. The primary track still uses the native decoder. */
final class CaptionTrack {
    private static final String TIME="(?:(\\d{1,3}):)?([0-5]\\d):([0-5]\\d)[.,](\\d{1,3})";
    private static final Pattern RANGE=Pattern.compile("^"+TIME+"\\s*-->\\s*"+TIME+"(?:\\s+.*)?$");
    private static final Pattern MARKUP=Pattern.compile("<[^<>\\r\\n]{1,200}>|\\{\\\\[^{}]{1,200}\\}");
    private static final int MAX_BYTES=4*1024*1024, MAX_CUES=50000;

    private static final class Cue {
        final long start,end;
        final String text;
        Cue(long start,long end,String text){this.start=start;this.end=end;this.text=text;}
    }
    private final List<Cue> cues;
    private CaptionTrack(List<Cue> list){cues=list;}

    private static long ms(Matcher match,int field){
        long hours=match.group(field)==null?0:Long.parseLong(match.group(field));
        long minutes=Long.parseLong(match.group(field+1)),seconds=Long.parseLong(match.group(field+2));
        String fraction=match.group(field+3)+"00";
        return ((hours*60+minutes)*60+seconds)*1000+Integer.parseInt(fraction.substring(0,3));
    }
    private static String plain(String value){
        return MARKUP.matcher(value).replaceAll("").replace("&lt;","<").replace("&gt;",">")
            .replace("&nbsp;"," ").replace("&amp;","&").trim();
    }
    static CaptionTrack read(InputStream source)throws IOException{
        ByteArrayOutputStream data=new ByteArrayOutputStream();
        byte[] buf=new byte[16384];
        for(int n;(n=source.read(buf))!=-1;){
            if(data.size()+n>MAX_BYTES)throw new IOException("第二字幕最大 4 MiB");
            data.write(buf,0,n);
        }
        byte[] bytes=data.toByteArray();
        Charset charset=StandardCharsets.UTF_8;
        if(bytes.length>=2&&((bytes[0]==-1&&bytes[1]==-2)||(bytes[0]==-2&&bytes[1]==-1)))
            charset=StandardCharsets.UTF_16;
        String text=new String(bytes,charset);
        if(text.startsWith("\uFEFF"))text=text.substring(1);
        if(text.indexOf('\uFFFD')>=0)throw new IOException("请先把第二字幕另存为 UTF-8 编码");
        BufferedReader lines=new BufferedReader(new StringReader(text));
        ArrayList<Cue> items=new ArrayList<>();
        for(String line;(line=lines.readLine())!=null;){
            if(line.length()>512)continue;
            Matcher m=RANGE.matcher(line.trim());
            if(!m.matches())continue;
            long start=ms(m,1),end=ms(m,5);
            StringBuilder title=new StringBuilder();
            while((line=lines.readLine())!=null&&!line.trim().isEmpty()){
                if(line.length()+title.length()>8192)throw new IOException("单条字幕过长");
                if(title.length()>0)title.append('\n');
                title.append(line);
            }
            String value=plain(title.toString());
            if(end>start&&!value.isEmpty())items.add(new Cue(start,end,value));
            if(items.size()>MAX_CUES)throw new IOException("第二字幕条目过多");
        }
        if(items.isEmpty())throw new IOException("无法识别第二字幕，请选择 SRT 或 WebVTT 文件");
        items.sort(Comparator.comparingLong(c->c.start));
        return new CaptionTrack(items);
    }
    // Binary search on each update lets the same path handle backward and forward seeks.
    String at(long time){
        int left=0,right=cues.size();
        while(left<right){
            int mid=(left+right)>>>1;
            if(cues.get(mid).start<=time)left=mid+1;
            else right=mid;
        }
        if(left==0)return "";
        Cue cue=cues.get(left-1);
        return time<cue.end?cue.text:"";
    }
}
