package io.github.spinor001.xiugou;

import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

/** X's /photo/N denotes an attachment position, not the format on the CDN. */
final class XMedia {
    static final Pattern POST=Pattern.compile(
        "https?://(?:(?:www|mobile|m)\\.)?(?:x|twitter)\\.com/([a-zA-Z0-9_]+|i/web)/status(?:es)?/(\\d{1,22})"+
        "(?:/(?:photo|video)/(\\d{1,4}))?/?(?:[?#].*)?",Pattern.CASE_INSENSITIVE);

    static final class Item {
        final String stem;
        final boolean animated;
        final List<String> urls=new ArrayList<>();
        Item(String stem,boolean animated){this.stem=stem;this.animated=animated;}
        void add(String url){if(!urls.contains(url))urls.add(url);}
    }

    static boolean cdn(String raw,boolean photo){
        try{
            URI u=new URI(raw);
            return "https".equalsIgnoreCase(u.getScheme()) && u.getPort()==-1 && u.getUserInfo()==null
                && (photo?"pbs.twimg.com":"video.twimg.com").equalsIgnoreCase(u.getHost())
                && (photo ? u.getPath().startsWith("/media/") : u.getPath().toLowerCase(Locale.ROOT).endsWith(".mp4"));
        }catch(Exception invalid){return false;}
    }

    static boolean playlist(String raw){
        if(!AdaptiveMedia.supports(raw))return false;
        URI uri=URI.create(raw);
        return "https".equalsIgnoreCase(uri.getScheme())&&"video.twimg.com".equalsIgnoreCase(uri.getHost())
            &&uri.getPort()==-1&&uri.getUserInfo()==null;
    }

    static String original(String raw){
        int q=raw.indexOf('?');
        String path=q<0?raw:raw.substring(0,q);
        Matcher ext=Pattern.compile("(?i)\\.(jpg|jpeg|png|webp|gif|avif)(?::[a-z0-9]+)?$").matcher(path);
        if(ext.find())return path.substring(0,ext.start())+"?format="+ext.group(1)+"&name=orig";
        Matcher fmt=Pattern.compile("(?i)[?&]format=(jpg|jpeg|png|webp|gif|avif)(?:&|$)").matcher(raw);
        if(fmt.find())return path+"?format="+fmt.group(1)+"&name=orig";
        return raw;
    }

    static Item direct(String raw){
        if(!cdn(raw,true)&&!cdn(raw,false))return null;
        String path=URI.create(raw).getPath();
        String base=path.substring(path.lastIndexOf('/')+1).split("[.:]",2)[0].replaceAll("[^A-Za-z0-9_-]","_");
        Item item=new Item("X-"+base.substring(0,Math.min(base.length(),64)),path.startsWith("/tweet_video/"));
        item.add(raw);
        return item;
    }

    static List<Item> resolve(Matcher m)throws IOException{
        String user=m.group(1).equalsIgnoreCase("i/web")?"i":m.group(1);
        URL endpoint=new URL("https://api.fxtwitter.com/"+user+"/status/"+m.group(2));
        HttpURLConnection c=(HttpURLConnection)endpoint.openConnection();
        c.setConnectTimeout(12000);c.setReadTimeout(18000);c.setInstanceFollowRedirects(false);
        c.setRequestProperty("Accept","application/json");
        try{
            int code=c.getResponseCode();
            if(code==404||code==403)throw new IOException("帖子不可用、已删除或访问受限");
            if(code==429)throw new IOException("X 解析服务请求过多，请稍后再试");
            if(code!=200)throw new IOException("X 解析服务 HTTP "+code);
            try(InputStream in=c.getInputStream(); ByteArrayOutputStream data=new ByteArrayOutputStream()){
                byte[] buf=new byte[16384];
                for(int n;(n=in.read(buf))!=-1;){
                    if(data.size()+n>4000000)throw new IOException("X 响应过大");
                    data.write(buf,0,n);
                }
                try{return parse(m,new JSONObject(data.toString("UTF-8")));}
                catch(JSONException invalid){throw new IOException("X 解析服务返回异常");}
            }
        }finally{c.disconnect();}
    }

    static List<Item> parse(Matcher m,JSONObject json)throws IOException,JSONException{
        JSONObject tweet=json.optJSONObject("tweet");
        JSONObject media=tweet==null?null:tweet.optJSONObject("media");
        if(tweet!=null&&!m.group(2).equals(tweet.optString("id")))
            throw new IOException("返回的帖子编号与链接不符");
        if(media==null)throw new IOException("没有公开媒体，或帖子访问受限");
        JSONArray all=media.optJSONArray("all");
        if(all==null||all.length()==0){
            JSONArray photos=media.optJSONArray("photos"),videos=media.optJSONArray("videos");
            boolean hasPhotos=photos!=null&&photos.length()>0;
            if(hasPhotos&&videos!=null&&videos.length()>0)throw new IOException("无法确认混合帖媒体顺序");
            all=hasPhotos?photos:videos;
        }
        if(all==null||all.length()==0)throw new IOException("没有可下载的公开媒体");
        if(all.length()>100)throw new IOException("一次最多处理 100 项媒体");
        int at=m.group(3)==null?-1:Integer.parseInt(m.group(3));
        if(at==0||at>all.length())throw new IOException("该帖只有 "+all.length()+" 项媒体，请检查编号");
        List<Item> items=new ArrayList<>();
        for(int i=0;i<all.length();i++){
            if(at!=-1&&i+1!=at)continue;
            JSONObject entry=all.getJSONObject(i);
            String raw=entry.optString("url","");
            String type=entry.optString("type","");
            boolean gif="gif".equals(type)||"animated_gif".equals(type)||raw.startsWith("https://video.twimg.com/tweet_video/");
            Item item=new Item("X-"+m.group(2)+"-"+(i+1),gif);
            if(cdn(raw,true)&&(!("video".equals(type)||gif)||raw.matches("(?i).*\\.gif(?:[?].*)?"))){
                item.add(original(raw));item.add(raw);
            }else{
                List<String> playlists=new ArrayList<>();
                TreeMap<Long,String> ordered=new TreeMap<>(Collections.reverseOrder());
                for(String field:new String[]{"variants","formats"}){
                    JSONArray options=entry.optJSONArray(field);
                    if(options==null)continue;
                    for(int j=0;j<options.length();j++){
                        JSONObject opt=options.optJSONObject(j);
                        if(opt!=null&&cdn(opt.optString("url"),false))
                            ordered.put(opt.optLong("bitrate",0),opt.optString("url"));
                        else if(opt!=null&&playlist(opt.optString("url")))playlists.add(opt.optString("url"));
                    }
                }
                for(String link:ordered.values())item.add(link);
                if(cdn(raw,false))item.add(raw);
                if(playlist(raw))item.add(raw);
                for(String url:playlists)item.add(url);
            }
            items.add(item);
        }
        return items;
    }

    static String extension(File file)throws IOException{
        byte[] bytes=new byte[16];
        try(DataInputStream in=new DataInputStream(new FileInputStream(file))){in.readFully(bytes);}
        String head=new String(bytes,StandardCharsets.ISO_8859_1);
        if(head.startsWith("\u00ff\u00d8\u00ff"))return ".jpg";
        if(head.startsWith("\u0089PNG\r\n\032\n"))return ".png";
        if(head.startsWith("GIF87a")||head.startsWith("GIF89a"))return ".gif";
        if(head.startsWith("RIFF")&&head.startsWith("WEBP",8))return ".webp";
        if(head.startsWith("ftypavif",4)||head.startsWith("ftypavis",4))return ".avif";
        if(head.startsWith("ftyp",4))return ".mp4";
        throw new IOException("未收到有效图片或视频，可能遇到网页或访问限制");
    }
}
