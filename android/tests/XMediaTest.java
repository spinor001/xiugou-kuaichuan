package io.github.spinor001.xiugou;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;
import org.json.*;

public final class XMediaTest {
    static int tests;
    static void check(boolean b){if(!b)throw new AssertionError("check "+(tests+1));tests++;}
    static Matcher post(String raw){
        Matcher m=XMedia.POST.matcher(raw);
        if(!m.matches())throw new AssertionError(raw);
        return m;
    }
    public static void main(String[] args)throws Exception{
        String raw="https://x.com/Example/status/1234";
        String image="https://pbs.twimg.com/media/test.png";
        String gif="https://video.twimg.com/tweet_video/animation.mp4";
        String mp4="https://video.twimg.com/ext_tw_video/HD.mp4?s=42";
        JSONArray all=new JSONArray()
            .put(new JSONObject().put("type","photo").put("url",image))
            .put(new JSONObject().put("type","gif").put("url",gif).put("thumbnail_url",image))
            .put(new JSONObject().put("type","video").put("url","https://video.twimg.com/low.mp4")
                .put("variants",new JSONArray().put(new JSONObject().put("url",mp4).put("bitrate",1000))));
        JSONObject root=new JSONObject().put("tweet",new JSONObject().put("id","1234").put("media",new JSONObject().put("all",all)));
        List<XMedia.Item> items=XMedia.parse(post(raw),root);
        check(items.size()==3);
        check(items.get(0).urls.get(0).equals("https://pbs.twimg.com/media/test?format=png&name=orig"));
        check(items.get(1).animated&&items.get(1).urls.equals(Collections.singletonList(gif)));
        check(items.get(2).urls.get(0).equals(mp4));
        for(String who:new String[]{"x.com/i","x.com/i/web","mobile.twitter.com/test","www.x.com/test"}){
            XMedia.Item item=XMedia.parse(post("https://"+who+"/status/1234/photo/2?s=20#test"),root).get(0);
            check(item.animated&&item.stem.equals("X-1234-2"));
        }
        check(XMedia.parse(post(raw+"/video/3"),root).get(0).urls.get(0).equals(mp4));
        for(String bad:new String[]{"/photo/0","/photo/4","/video/4"}){
            try{XMedia.parse(post(raw+bad),root);throw new AssertionError();}
            catch(IOException expected){check(true);}
        }
        check(!XMedia.POST.matcher("https://x.com.example.org/user/status/1").matches());
        check(XMedia.direct("https://pbs.twimg.com.example.org/media/example.jpg")==null);
        check(XMedia.direct("https://video.twimg.com@localhost/a.mp4")==null);
        check(XMedia.direct(gif).animated);
        check(XMedia.direct(image+"?name=orig")!=null);
        String hls="https://video.twimg.com/ext_tw_video/clip.m3u8?token=sample";
        all.getJSONObject(2).getJSONArray("variants").put(new JSONObject().put("url",hls));
        List<String> fallbacks=XMedia.parse(post(raw+"/video/3"),root).get(0).urls;
        check(fallbacks.get(0).equals(mp4)&&fallbacks.get(fallbacks.size()-1).equals(hls));
        check(!XMedia.playlist("https://video.twimg.com.localhost/test.m3u8"));
        check(!XMedia.playlist("http://video.twimg.com/test.m3u8"));
        check(!XMedia.playlist("https://video.twimg.com@localhost/test.m3u8"));
        File tmp=File.createTempFile("sample",".bin");
        try{
            String[][] signatures={{"\u00ff\u00d8\u00ff",".jpg"},{"\u0089PNG\r\n\032\n",".png"},
                {"GIF89a",".gif"},{"RIFF....WEBP",".webp"},{"....ftypavif",".avif"},{"....ftypiso5",".mp4"}};
            for(String[] x:signatures){
                Files.write(tmp.toPath(),Arrays.copyOf(x[0].getBytes("ISO-8859-1"),16));
                check(XMedia.extension(tmp).equals(x[1]));
            }
            Files.write(tmp.toPath(),"<html>not a media file</html>".getBytes("UTF-8"));
            try{XMedia.extension(tmp);throw new AssertionError();}
            catch(IOException expected){check(true);}
        }finally{tmp.delete();}
        if(args.length>0){
            JSONObject sample=new JSONObject(new String(Files.readAllBytes(Paths.get(args[0])),"UTF-8"));
            String link="https://x.com/i/status/"+sample.getJSONObject("tweet").getString("id")+"/photo/1";
            XMedia.Item item=XMedia.parse(post(link),sample).get(0);
            check(item.animated&&item.urls.get(0).equals(sample.getJSONObject("tweet").getJSONObject("media").getJSONArray("all").getJSONObject(0).getString("url")));
        }
        System.out.println(tests+" X media checks passed");
    }
}
